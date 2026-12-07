package com.oneul.shareroom.meeting;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@EnabledIfEnvironmentVariable(named="SHAREROOM_TEAM_CONTENTION", matches="1")
class TeamContentionTest {
    @Container static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17.12");
    private static final int CLIENTS = 8;
    private static final int ROUNDS = 12;

    @Test
    void comparesTeamWritesAndEventDelivery() throws Exception {
        var report = new StringBuilder();
        try (var setup=open(); var sql=setup.createStatement()) {
            sql.execute("CREATE TABLE bench_team(id int PRIMARY KEY)");
            sql.execute("INSERT INTO bench_team SELECT generate_series(0,7)");
            sql.execute("CREATE TABLE bench_member(id int PRIMARY KEY, active boolean NOT NULL DEFAULT true)");
            sql.execute("INSERT INTO bench_member(id) SELECT generate_series(0,7)");
            sql.execute("CREATE TABLE bench_item(id int PRIMARY KEY, version int NOT NULL DEFAULT 0)");
            sql.execute("INSERT INTO bench_item(id) SELECT generate_series(0,7)");
            sql.execute("CREATE TABLE bench_event(room int, id int, PRIMARY KEY(room,id))");
            for (String layout : List.of("hot","spread")) {
                for (String policy : List.of("team","member","version","shared")) {
                    sql.executeUpdate("UPDATE bench_item SET version=0");
                    writeTrial(report,layout,policy);
                }
            }
            for (boolean active : List.of(false,true)) {
                for (String policy : List.of("serial","room","notify","parallel")) {
                    sql.executeUpdate("DELETE FROM bench_event");
                    streamTrial(report,setup,policy,active);
                }
            }
        }
        Path dest=Path.of("build/reports/team-contention/samples.txt");
        Files.createDirectories(dest.getParent());
        Files.writeString(dest,report);
    }

    private void writeTrial(StringBuilder report, String layout, String policy) throws Exception {
        var waits=Collections.synchronizedList(new ArrayList<Double>());
        var conflicts=new AtomicInteger();
        var gate=new CountDownLatch(CLIENTS);
        var tasks=new ArrayList<Callable<Void>>();
        for(int i=0;i<CLIENTS;i++) {
            int actor=i;
            // Four child resources per hot team, one per actor in the distributed workload.
            int team=layout.equals("hot")?0:actor, item=layout.equals("hot")?actor%4:actor;
            tasks.add(()->{
                try(var connection=open();var sql=connection.createStatement()){
                    connection.setAutoCommit(false);
                    gate.countDown();assertThat(gate.await(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    for(int round=0;round<ROUNDS;round++){
                        long start=System.nanoTime();
                        if(policy.equals("team") || policy.equals("shared")) {
                            String lock=policy.equals("team")?"FOR UPDATE":"FOR SHARE";
                            sql.executeQuery("SELECT id FROM bench_team WHERE id="+team+" "+lock).close();
                        }
                        if(policy.equals("member")) sql.executeQuery("SELECT id FROM bench_member WHERE active AND id="+actor+" FOR UPDATE").close();
                        int version;
                        String lock=policy.equals("version")?"":" FOR UPDATE";
                        try(var row=sql.executeQuery("SELECT version FROM bench_item WHERE id="+item+lock)){row.next();version=row.getInt(1);}
                        waits.add(elapsed(start));
                        Thread.sleep(6);
                        int changed=sql.executeUpdate("UPDATE bench_item SET version=version+1 WHERE id="+item+" AND version="+version);
                        if(changed==0) conflicts.incrementAndGet();
                        connection.commit();
                    }
                }
                return null;
            });
        }
        try(var pool=Executors.newFixedThreadPool(CLIENTS)){for(var f:pool.invokeAll(tasks))f.get();}
        try(var connection=open();var sql=connection.createStatement();var row=sql.executeQuery("SELECT sum(version) FROM bench_item")){
            row.next();assertThat(row.getInt(1)+conflicts.get()).isEqualTo(CLIENTS*ROUNDS);
        }
        report.append("%s %s lock_read_p95_ms %.3f conflicts %d/%d%n".formatted(layout,policy,p95(waits),conflicts.get(),CLIENTS*ROUNDS));
    }

    private void streamTrial(StringBuilder report,Connection publisher,String policy,boolean active) throws Exception {
        var elapsed=new ArrayList<Double>();
        int queries=0,delivered=0;
        try(var pool=Executors.newFixedThreadPool(4);var listener=open();var listen=listener.createStatement()) {
            if(policy.equals("notify"))listen.execute("LISTEN bench_room");
            var readers=new ArrayList<Connection>();
            try {
                for(int i=0;i<CLIENTS;i++)readers.add(open());
                for(int round=1;round<=ROUNDS;round++){
                    if(active) {
                        try(var stmt=publisher.createStatement()){
                            stmt.executeUpdate("INSERT INTO bench_event VALUES (1,"+round+")");
                            if(policy.equals("notify"))stmt.execute("NOTIFY bench_room");
                        }
                    }
                    long start=System.nanoTime();
                    int cursor=round-1;
                    boolean wake=true;
                    if(policy.equals("notify")){
                        var pg=listener.unwrap(org.postgresql.PGConnection.class);
                        var messages=active ? pg.getNotifications(2_000) : pg.getNotifications();
                        wake=messages!=null && messages.length>0;
                        assertThat(wake).isEqualTo(active);
                    }
                    var jobs=new ArrayList<Callable<Double>>();
                    Integer shared=policy.equals("room")?readRoom(publisher,cursor):null;
                    if(shared!=null)queries++;
                    for(int i=0;i<CLIENTS;i++) {
                        int actor=i;boolean queryEvents=wake;
                        if(!queryEvents)continue;
                        queries++;
                        jobs.add(()->{
                            Connection db=readers.get(actor);
                            int hits;
                            try(var stmt=db.createStatement();var row=stmt.executeQuery(
                                    shared==null?"SELECT count(e.id) FROM bench_member m LEFT JOIN bench_event e ON e.room=1 AND e.id>"+cursor+" WHERE m.id="+actor+" AND m.active":
                                    "SELECT CASE WHEN active THEN "+shared+" ELSE 0 END FROM bench_member WHERE id="+actor)){
                                row.next();hits=row.getInt(1);
                            }
                            assertThat(hits).isEqualTo(active?1:0);
                            if(active && actor==0)Thread.sleep(35);
                            return elapsed(start);
                        });
                    }
                    if(policy.equals("parallel")) {
                        for(var f:pool.invokeAll(jobs))elapsed.add(f.get());
                    } else for(var job:jobs)elapsed.add(job.call());
                    if(active)delivered+=jobs.size();
                }
            } finally {for(var db:readers)db.close();}
        }
        assertThat(delivered).isEqualTo(active?CLIENTS*ROUNDS:0);
        report.append("%s %s subscriber_sql %d deliveries %d %s_p95_ms %s%n".formatted(
                active?"slow":"quiet",policy,queries,delivered,active?"event":"poll",
                elapsed.isEmpty()?"n/a":"%.3f".formatted(p95(elapsed))));
    }

    private static int readRoom(Connection db,int cursor) throws SQLException {
        try(var sql=db.createStatement();var row=sql.executeQuery("SELECT count(*) FROM bench_event WHERE room=1 AND id>"+cursor)){
            row.next();return row.getInt(1);
        }
    }
    private static Connection open() throws SQLException {return DriverManager.getConnection(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());}
    private static double elapsed(long start){return (System.nanoTime()-start)/1e6;}
    private static double p95(List<Double> values){var sorted=new ArrayList<>(values);Collections.sort(sorted);return sorted.get((int)Math.ceil(.95*sorted.size())-1);}
}

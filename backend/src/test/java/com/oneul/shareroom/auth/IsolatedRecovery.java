package com.oneul.shareroom.auth;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** E19. Separate PostgreSQL clusters and a transient, host-local backup. */
final class IsolatedRecovery {
    private static final String SOURCE = "oneul_synthetic";
    private static final String TARGET = "restored_synthetic";
    private static final String DUMP = "/tmp/service.dump";
    private static final String LEDGER = "/tmp/after.sql";
    private static final String REQUESTS = "/api/me/data-requests";
    private static final String TASKS = "/api/planner/tasks";
    private static final String BODY = "{\"title\":\"recovery\",\"memo\":null,\"dueAt\":null,\"plannedDate\":null}";

    static void run(PostgreSQLContainer pg, JdbcTemplate db, FixtureApi api, int blocks) throws Exception {
        assertThat(pg.getHost()).isIn("localhost","127.0.0.1");
        assertThat(pg.getDatabaseName()).isEqualTo(SOURCE);
        assertThat(db.queryForObject("SELECT current_database()",String.class)).isEqualTo(SOURCE);
        assertThat(blocks).isIn(1,10);
        var leaving = api.login(501);
        var kept = api.login(502);
        var sender = api.login(5);
        var deletion = leaving.exchange("delete","POST",REQUESTS,UUID.randomUUID(),"{\"kind\":\"DELETE\"}",202);
        var archive = kept.exchange("export","POST",REQUESTS,UUID.randomUUID(),"{\"kind\":\"EXPORT\"}",202);
        String revoked = REQUESTS+"/"+archive.path("id").asString()+"/download";
        String chat = "/api/teams/"+db.queryForObject("SELECT synthetic.key('team',3)",UUID.class)+"/chat";
        sender.send("message","POST",chat,UUID.randomUUID(),"{\"body\":\"receipt\"}","application/json",204);
        // Keep an independent synthetic provider receipt keyed by the event AND device.
        var delivery = db.queryForMap("""
                SELECT p.notice_id,p.event_id,p.subscription_id,p.registered_at FROM interaction_push p
                JOIN interaction_inbox i ON i.id=p.notice_id
                WHERE p.pending AND i.account_id=synthetic.key('user',6)
                    AND i.scope_id=synthetic.key('team',3) AND i.kind='TEAM'
                """);
        var timeline = new RecoveryTimeline();
        Path folder = Files.createTempDirectory("synthetic-recovery-");
        Path dump = folder.resolve("backup.dump");
        Path ledger = folder.resolve("ledger.sql");
        try {
            var before = write(db,kept,timeline,"kept");
            timeline.mark("dumpStart");
            execute(pg,"pg_dump","-U",pg.getUsername(),"-Fc","-f",DUMP,SOURCE);
            pg.copyFileFromContainer(DUMP,dump.toString());
            assertThat(Files.size(dump)).isPositive();
            timeline.mark("dumpReady");
            var after = write(db,kept,timeline,"lost");
            assertThat(after.id()).isNotEqualTo(before.id());
            int confirmed = countTasks(db,kept.owner,before,after);
            timeline.check("confirmed",confirmed);
            kept.send("revoke","DELETE",revoked,null,null,"application/json",204);
            var completed = leaving.exchange("confirm","POST",REQUESTS+"/"+deletion.path("id").asString()+"/confirm",null,null,200);
            assertThat(completed.path("status").asString()).isEqualTo("COMPLETED");
            // A synthetic provider accepted after the backup but the DB never recorded its acknowledgement.
            assertThat(db.queryForObject("SELECT pending FROM interaction_push WHERE notice_id=?",Boolean.class,
                    delivery.get("notice_id"))).isTrue();
            execute(pg,"pg_dump","-U",pg.getUsername(),"--data-only","--inserts","--on-conflict-do-nothing",
                    "--table=account_deletion_ledger","--table=data_export_revocations","-f",LEDGER,SOURCE);
            pg.copyFileFromContainer(LEDGER,ledger.toString());
            assertThat(Files.size(ledger)).isPositive();
            probeSource(pg);
            // Deny NEW connections only. Existing app pool connections are not a failure detector.
            try {
                allowSourceConnections(pg,false);
                timeline.mark("outage");
                try {
                    probeSource(pg);
                    throw new AssertionError("Source still accepts new connections");
                } catch (SQLException failure) {
                    assertThat(failure.getSQLState()).isEqualTo("55000");
                    timeline.mark("detected");
                }
                try (var target = new PostgreSQLContainer("postgres:17.12").withDatabaseName(TARGET).withReuse(false)) {
                    target.start();
                    assertThat(target.getHost()).isIn("localhost","127.0.0.1");
                    assertThat(target.getContainerId()).isNotEqualTo(pg.getContainerId());
                    target.copyFileToContainer(MountableFile.forHostPath(dump),DUMP);
                    target.copyFileToContainer(MountableFile.forHostPath(ledger),LEDGER);
                    var copy = restore(target,blocks,timeline,delivery,kept.owner,leaving.owner,before,after);
                    int retained = countTasks(copy,kept.owner,before,after);
                    timeline.check("retained",retained);
                    timeline.check("missing",confirmed-retained);
                    checkApplication(target,copy,timeline,api,kept,leaving,revoked,before,after);
                }
            } finally {
                allowSourceConnections(pg,true);
            }
            probeSource(pg);
            after.requireCommitted(db,kept.owner);
        } finally {
            Files.deleteIfExists(ledger);
            Files.deleteIfExists(dump);
            Files.deleteIfExists(folder);
        }
        System.out.printf("RESTORE blocks=%d dumpMs=%d dbRestoreMs=%d outageToWriteMs=%d snapshotToOutageMs=%d " +
                        "afterBackupWritesMissing=1 session=401 revoked=404 replay=200 newWrite=201 acceptedStillPending=0%n",
                blocks,timeline.milliseconds("dumpStart","dumpReady"),timeline.milliseconds("detected","dbReady"),
                timeline.milliseconds("outage","newAck"),timeline.milliseconds("dumpStart","outage"));
        System.out.println("RECOVERY_BOUNDARY " + api.json.writeValueAsString(timeline.evidence(blocks)));
    }

    private static void allowSourceConnections(PostgreSQLContainer source, boolean allow) throws Exception {
        // Only the ephemeral Testcontainer's local admin socket and the fixture's literal database name.
        execute(source,"psql","-U",source.getUsername(),"-d","postgres","-v","ON_ERROR_STOP=1","-c",
                "ALTER DATABASE oneul_synthetic WITH ALLOW_CONNECTIONS " + allow);
    }

    private static void probeSource(PostgreSQLContainer source) throws SQLException {
        try (var connection = DriverManager.getConnection(source.getJdbcUrl(),source.getUsername(),source.getPassword())) {
            assertThat(connection.getCatalog()).isEqualTo(SOURCE);
        }
    }

    private record Task(UUID key, UUID id, JsonNode response) {
        int requireCommitted(JdbcTemplate db, UUID owner) {
            int rows = db.queryForObject("""
                    SELECT count(*) FROM personal_tasks t JOIN write_requests w ON w.actor_id=t.owner_id
                    WHERE t.id=? AND t.owner_id=? AND w.operation='createManualTask'
                      AND w.request_key=? AND w.result_resource_ids=jsonb_build_array(t.id)
                    """,Integer.class,id,owner,key);
            assertThat(rows).isOne();
            return rows;
        }

        void requireAbsent(JdbcTemplate db) {
            assertThat(db.queryForObject("SELECT count(*) FROM personal_tasks WHERE id=?",Integer.class,id)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM write_requests WHERE request_key=?",Integer.class,key)).isZero();
        }
    }

    private static int countTasks(JdbcTemplate db, UUID owner, Task before, Task after) {
        return db.queryForObject("SELECT count(*) FROM personal_tasks WHERE owner_id=? AND id IN (?,?)",
                Integer.class,owner,before.id(),after.id());
    }

    private static Task write(JdbcTemplate db, FixtureApi.Session owner, RecoveryTimeline timeline, String name) throws Exception {
        UUID key = UUID.randomUUID();
        timeline.mark(name+"Start");
        var body = owner.exchange(name,"POST",TASKS,key,BODY,201);
        timeline.mark(name+"Ack");
        var task = new Task(key,UUID.fromString(body.path("id").asString()),body);
        task.requireCommitted(db,owner.owner);
        return task;
    }

    private static JdbcTemplate restore(PostgreSQLContainer pg, int blocks, RecoveryTimeline timeline,
                                        Map<String,Object> delivery, UUID owner, UUID leaving,
                                        Task before, Task after) throws Exception {
        String user = pg.getUsername();
        execute(pg,"pg_restore","-U",user,"--exit-on-error","-d",TARGET,DUMP);
        var copy = new JdbcTemplate(new DriverManagerDataSource(pg.getJdbcUrl(),user,pg.getPassword()));
        assertThat(copy.queryForObject("SELECT current_database()",String.class)).isEqualTo(TARGET);
        timeline.mark("dbReady");
        assertThat(copy.queryForObject("SELECT count(*) FROM personal_tasks",Long.class)).isEqualTo(165800L*blocks+1);
        before.requireCommitted(copy,owner);
        after.requireAbsent(copy);
        execute(pg,"psql","-U",user,"-d",TARGET,"-v","ON_ERROR_STOP=1","-f",LEDGER);
        for(int i=0;i<2;i++) {
            copy.queryForList("SELECT * FROM replay_account_deletions()");
            int quarantined=copy.update("""
                    UPDATE interaction_push SET pending=false
                    WHERE notice_id=? AND event_id=? AND subscription_id=? AND registered_at=? AND pending
                    """,delivery.get("notice_id"),delivery.get("event_id"),delivery.get("subscription_id"),delivery.get("registered_at"));
            assertThat(quarantined).isEqualTo(i==0 ? 1:0);
        }
        timeline.check("acceptedStillPending",copy.queryForObject(
                "SELECT count(*) FROM interaction_push WHERE pending AND event_id=?",Integer.class,delivery.get("event_id")));
        assertThat(copy.queryForObject("SELECT deleted_at IS NOT NULL FROM accounts WHERE id=?",Boolean.class,leaving)).isTrue();
        timeline.mark("ledgerReady");
        return copy;
    }

    private static void checkApplication(PostgreSQLContainer pg, JdbcTemplate copy, RecoveryTimeline timeline,
                                         FixtureApi api, FixtureApi.Session kept, FixtureApi.Session leaving,
                                         String revoked, Task before, Task after) throws Exception {
        String url = pg.getJdbcUrl();
        String user = pg.getUsername();
        try (var server = new SpringApplicationBuilder(com.oneul.shareroom.ShareroomApplication.class,
                OidcSessionIntegrationTest.ProviderConfiguration.class)
                .run("--server.address=127.0.0.1","--server.port=0","--google.client.id=false",
                        "--spring.datasource.url="+url,"--spring.datasource.username="+user,
                        "--spring.datasource.password="+pg.getPassword(),"--spring.datasource.hikari.maximum-pool-size=4",
                        "--spring.flyway.url="+url,"--spring.flyway.user="+user,"--spring.flyway.password="+pg.getPassword(),
                        "--spring.session.jdbc.cleanup-cron=-","--shareroom.incident.environment=LOCAL",
                        "--shareroom.push.worker.enabled=false","--shareroom.notices.scheduler.enabled=false",
                        "--shareroom.ai.worker.enabled=false","--shareroom.ai.base-url=http://127.0.0.1:1")) {
            assertThat(server.getBean(JdbcTemplate.class).queryForObject("SELECT current_database()",String.class))
                    .isEqualTo(TARGET);
            int port=((WebServerApplicationContext) server).getWebServer().getPort();
            URI base=URI.create("http://127.0.0.1:"+port);
            var string=HttpResponse.BodyHandlers.ofString();
            timeline.check("session",api.client.send(leaving.authenticated("/api/me").uri(base.resolve("/api/me")).build(),string).statusCode());
            timeline.check("revoked",api.client.send(kept.authenticated(revoked).uri(base.resolve(revoked)).build(),string).statusCode());
            var me = api.client.send(kept.authenticated("/api/me").uri(base.resolve("/api/me")).build(),string);
            timeline.check("authenticated",me.statusCode());
            assertThat(api.json.readTree(me.body()).path("id").asString()).isEqualTo(kept.owner.toString());
            timeline.mark("authenticated");
            timeline.check("retainedRead",readTask(api,kept,base,before));
            var token=api.client.send(kept.authenticated("/api/csrf").uri(base.resolve("/api/csrf")).build(),string);
            assertThat(token.statusCode()).isEqualTo(200);
            String csrf=api.json.readTree(token.body()).path("token").asString();
            assertThat(csrf).isNotBlank();
            for(UUID key : new UUID[]{before.key(),UUID.randomUUID()}) {
                var request=kept.authenticated(TASKS).uri(base.resolve(TASKS)).header("X-CSRF-TOKEN",csrf)
                        .header("Idempotency-Key",key.toString()).header("Content-Type","application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(BODY)).build();
                var response=api.client.send(request,string);
                var body = api.json.readTree(response.body());
                if (key.equals(before.key())) {
                    timeline.check("replay",response.statusCode());
                    assertThat(body).isEqualTo(before.response());
                } else {
                    timeline.check("newWrite",response.statusCode());
                    timeline.mark("newAck");
                    var fresh = new Task(key,UUID.fromString(body.path("id").asString()),body);
                    assertThat(fresh.id()).isNotIn(before.id(),after.id());
                    timeline.check("readBack",readTask(api,kept,base,fresh));
                    timeline.mark("readBack");
                    timeline.check("freshRows",fresh.requireCommitted(copy,kept.owner));
                    before.requireCommitted(copy,kept.owner);
                    after.requireAbsent(copy);
                }
            }
        }
    }

    private static int readTask(FixtureApi api, FixtureApi.Session owner, URI base, Task task) throws Exception {
        String path = TASKS+"/"+task.id();
        var read = api.client.send(owner.authenticated(path).uri(base.resolve(path)).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(api.json.readTree(read.body())).isEqualTo(task.response());
        return read.statusCode();
    }

    private static void execute(PostgreSQLContainer pg,String... command) throws Exception {
        var result=pg.execInContainer(command);
        assertThat(result.getExitCode()).as("Synthetic %s",command[0]).isZero();
    }
}

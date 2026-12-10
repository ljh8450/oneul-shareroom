package com.oneul.shareroom.auth;

import java.nio.file.Files;
import java.nio.file.Path;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import com.oneul.shareroom.meeting.application.TeamHistory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in fixture against the application's migrated disposable PostgreSQL. */
final class QueryPlanComparison {
    interface Get { void run(String path) throws Exception; }
    private static final String COLUMNS = "kind,id,title,meeting_id,body,source,template_id,version";
    private final JdbcTemplate db;
    private final StringBuilder summary = new StringBuilder();
    private final StringBuilder plans = new StringBuilder();
    QueryPlanComparison(JdbcTemplate db) { this.db = db; }

    void seed(UUID team, UUID actor, int size) {
        db.update("INSERT INTO operator_roles(account_id,team_id) VALUES (?,?)",actor,team);
        db.update("INSERT INTO meetings(id,team_id,title,status) SELECT gen_random_uuid(),?, 'needle '||i,'CANCELED' FROM generate_series(1,?) i",team,size);
        UUID sub = UUID.randomUUID();
        db.update("""
                INSERT INTO push_subscriptions(id,account_id,endpoint,endpoint_digest,p256dh,auth,registered_session_id)
                VALUES (?,?,'https://example.invalid',sha256(?::bytea),'fixture','fixture',gen_random_uuid())
                """,sub,actor,sub.toString().getBytes(StandardCharsets.UTF_8));
        db.update("""
                WITH dispatch AS (
                    INSERT INTO notice_dispatches(id,team_id,kind,title,body,deliver_at,status)
                    SELECT gen_random_uuid(),?,'TEAM','fixture','fixture',now(),'PUBLISHED' FROM generate_series(1,?) RETURNING id,team_id
                ), recipient AS (
                    INSERT INTO notice_recipients(dispatch_id,team_id,membership_id,created_at)
                    SELECT d.id,d.team_id,m.id,now() FROM dispatch d JOIN memberships m ON m.team_id=d.team_id AND m.account_id=?
                    RETURNING id
                ) INSERT INTO notice_delivery_attempts(recipient_id,subscription_id,subscription_updated_at,queued_at,status)
                SELECT r.id,s.id,s.updated_at,now(),'ACCEPTED' FROM recipient r JOIN push_subscriptions s ON s.id=?
                """,team,size,actor,sub);
    }

    void compare(String name, UUID team, UUID actor, String teamPath, int size, Get http) throws Exception {
        String search = (String) ReflectionTestUtils.getField(TeamHistory.class, "SEARCH");
        String hits = search.substring(search.indexOf("WITH hits AS (")+14,search.lastIndexOf(")\nSELECT")).trim()
                .replace(":teamId", quoted(team));
        String exposed = "kind,id,title,meeting_id,left(body,160) AS snippet,source,template_id,version";
        String ops = field("support.AutomationRuns","WORK") + " JOIN operator_roles access ON access.team_id=d.team_id AND access.account_id="
                + quoted(actor) + " AND access.revoked_at IS NULL";
        String cursorId = db.queryForObject("SELECT id::text FROM meetings WHERE team_id=? ORDER BY id OFFSET ? LIMIT 1",String.class,team,size*3/4);
        var cursor = db.queryForMap("SELECT updated_at,id FROM ("+ops+") w ORDER BY updated_at DESC,id DESC OFFSET "+size*3/4+" LIMIT 1");
        String instant = ((Timestamp)cursor.get("updated_at")).toInstant().toString();
        for (String mode : List.of("baseline","index","pushdown","snapshot")) {
            if (mode.equals("index")) {
                long start=System.nanoTime();
                db.execute("CREATE INDEX qp_team_meeting ON meetings(team_id,id)");
                db.execute("CREATE INDEX qp_latest_event ON delivery_status_events(delivery_id,id DESC) INCLUDE(occurred_at)");
                summary.append(name+" index build ms "+ms(start)+"\n");
            }
            if (mode.equals("snapshot")) {
                long start=System.nanoTime();
                db.execute("CREATE TABLE qp_hits AS SELECT * FROM ("+hits+") h("+COLUMNS+")");
                db.execute("CREATE INDEX ON qp_hits(kind,id)");
                db.execute("CREATE TABLE qp_ops AS "+ops);
                db.execute("CREATE INDEX ON qp_ops(updated_at DESC,id DESC)");
                db.execute("ANALYZE qp_hits"); db.execute("ANALYZE qp_ops");
                summary.append(name+" snapshot rebuild ms "+ms(start)+"\n");
            }
            for (String scenario : List.of("first","deep","empty")) {
                boolean deep=scenario.equals("deep"), empty=scenario.equals("empty");
                String match = " WHERE (strpos(lower(title),'TERM')>0 OR strpos(lower(body),'TERM')>0)"
                        .replace("TERM",empty?"absent":"needle") + (deep?" AND (kind,id)>('MEETING','"+cursorId+"'::uuid)":"");
                String top = " ORDER BY kind,id LIMIT 21";
                String currentSearch = "SELECT "+exposed+" FROM ("+hits+") h("+COLUMNS+")"+match+top;
                String ordered = " ORDER BY updated_at DESC,id DESC LIMIT 21";
                String filter = " WHERE true"+(deep?" AND (updated_at,id)<('"+instant+"'::timestamptz,'"+cursor.get("id")+"'::uuid)":"")
                        +(empty?" AND run_status='WAITING_LEADER'":"");
                String currentOps = "SELECT w.* FROM ("+ops+") w"+filter+ordered;
                String proposedSearch=currentSearch, proposedOps=currentOps;
                if (mode.equals("pushdown")) {
                    String branches=Arrays.stream(hits.split("(?i)\\s+UNION ALL\\s+"))
                            .map(b->"(SELECT kind,id,title,meeting_id::uuid,left(body,160) AS snippet,source,template_id::uuid,version::int FROM ("+b+") h("+COLUMNS+")"+match+top+")").collect(Collectors.joining(" UNION ALL "));
                    proposedSearch="SELECT * FROM ("+branches+") b"+top;
                    var parts=new ArrayList<String>();
                    for (String op : List.of("=","<>")) {
                        parts.add("(SELECT * FROM ("+ops+" WHERE d.kind "+op+" 'MEETING_REMINDER') w"+filter+ordered+")");
                    }
                    proposedOps="SELECT * FROM ("+String.join(" UNION ALL ",parts)+") b"+ordered;
                } else if (mode.equals("snapshot")) {
                    proposedSearch="SELECT "+exposed+" FROM qp_hits"+match+top;
                    proposedOps="SELECT * FROM qp_ops"+filter+ordered;
                }
                String label=name+" "+mode+" "+scenario;
                measure(label+" history",currentSearch,proposedSearch);
                measure(label+" operations",currentOps,proposedOps);
                if (mode.equals("baseline") || mode.equals("index")) {
                    timeHttp(label+" history",teamPath+"/history?limit=20&q="+(empty?"absent":"needle")
                            +(deep?"&cursor=MEETING%2F"+cursorId:""),http);
                    timeHttp(label+" operations","/api/operator/runs?limit=20"+(empty?"&status=WAITING_LEADER":"")
                            +(deep?"&cursor="+URLEncoder.encode(instant+"/"+cursor.get("id"),StandardCharsets.UTF_8):""),http);
                }
            }
        }
        long start=System.nanoTime();
        db.update("UPDATE meetings SET title='fresh fixture' WHERE id=?::uuid",cursorId);
        summary.append(name+" indexed source update ms "+ms(start)+"\n");
        assertThat(db.queryForObject("SELECT count(*) FROM qp_hits WHERE title='fresh fixture'",Integer.class)).isZero();
        db.execute("DROP TABLE qp_hits,qp_ops");
        db.execute("DROP INDEX qp_team_meeting,qp_latest_event");
    }

    private void measure(String label,String baseline,String query) {
        List<Map<String,Object>> expected=db.queryForList(baseline);
        assertThat(db.queryForList(query)).as(label).isEqualTo(expected);
        double[] times=new double[12];
        for(int i=0;i<times.length;i++) {long start=System.nanoTime();db.queryForList(query);times[i]=ms(start);}
        Arrays.sort(times);
        summary.append("%s jdbc p95 %.3f ms rows %d%n".formatted(label,times[11],expected.size()));
        plans.append("\n"+label+"\n"+String.join("\n",db.queryForList("EXPLAIN (ANALYZE,BUFFERS) "+query,String.class))+"\n");
    }

    private void timeHttp(String label,String path,Get http) throws Exception {
        http.run(path);
        double[] times=new double[20];
        for(int i=0;i<times.length;i++){long start=System.nanoTime();http.run(path);times[i]=ms(start);}
        Arrays.sort(times);
        summary.append("%s HTTP p95 %.3f ms%n".formatted(label,times[18]));
    }

    void save() throws Exception {
        Path dir=Path.of("build/reports/query-plans");Files.createDirectories(dir);
        Files.writeString(dir.resolve("samples.txt"),summary);
        Files.writeString(dir.resolve("plans.txt"),plans);
    }
    private static String field(String type,String field) throws Exception {
        return (String)ReflectionTestUtils.getField(Class.forName("com.oneul.shareroom."+type),field);
    }
    private static String quoted(UUID value){return "'"+value+"'::uuid";}
    private static double ms(long start){return (System.nanoTime()-start)/1e6;}
}

package com.oneul.shareroom.auth;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** E19. Keep the original and restored databases in the same disposable container. */
final class IsolatedRecovery {
    private static final String TARGET = "restored_synthetic";
    private static final String REQUESTS = "/api/me/data-requests";
    private static final String TASKS = "/api/planner/tasks";
    private static final String BODY = "{\"title\":\"recovery\",\"memo\":null,\"dueAt\":null,\"plannedDate\":null}";

    static void run(PostgreSQLContainer pg, JdbcTemplate db, FixtureApi api, int blocks) throws Exception {
        String source = pg.getDatabaseName();
        String user = pg.getUsername();
        assertThat(source).isEqualTo("oneul_synthetic");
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
        UUID beforeKey = UUID.randomUUID(), afterKey = UUID.randomUUID();
        var before = kept.exchange("before","POST",TASKS,beforeKey,BODY,201);
        long snapshot = System.nanoTime();
        execute(pg,"pg_dump","-U",user,"-Fc","-f","/tmp/service.dump",source);
        long dumpDone = System.nanoTime();
        kept.exchange("after","POST",TASKS,afterKey,BODY,201);
        kept.send("revoke","DELETE",revoked,null,null,"application/json",204);
        var completed=leaving.exchange("confirm","POST",REQUESTS+"/"+deletion.path("id").asString()+"/confirm",null,null,200);
        assertThat(completed.path("status").asString()).isEqualTo("COMPLETED");
        // The simulated provider accepted after the backup. The DB never recorded its acknowledgement.
        assertThat(db.queryForObject("SELECT pending FROM interaction_push WHERE notice_id=?",Boolean.class,
                delivery.get("notice_id"))).isTrue();
        execute(pg,"pg_dump","-U",user,"--data-only","--inserts","--on-conflict-do-nothing",
                "--table=account_deletion_ledger","--table=data_export_revocations","-f","/tmp/after.sql",source);
        long outage = System.nanoTime();
        execute(pg,"createdb","-U",user,TARGET);
        execute(pg,"pg_restore","-U",user,"--exit-on-error","-d",TARGET,"/tmp/service.dump");
        long restored = System.nanoTime();
        String url=pg.getJdbcUrl().replace("/"+source,"/"+TARGET);
        var copy = new JdbcTemplate(new DriverManagerDataSource(url,user,pg.getPassword()));
        assertThat(copy.queryForObject("SELECT current_database()",String.class)).isEqualTo(TARGET);
        assertThat(copy.queryForObject("SELECT count(*) FROM personal_tasks",Long.class)).isEqualTo(165800L*blocks+1);
        assertThat(copy.queryForObject("SELECT count(*) FROM write_requests WHERE request_key=?",Integer.class,afterKey)).isZero();
        execute(pg,"psql","-U",user,"-d",TARGET,"-v","ON_ERROR_STOP=1","-f","/tmp/after.sql");
        for(int i=0;i<2;i++) {
            copy.queryForList("SELECT * FROM replay_account_deletions()");
            int quarantined=copy.update("""
                    UPDATE interaction_push SET pending=false
                    WHERE notice_id=? AND event_id=? AND subscription_id=? AND registered_at=? AND pending
                    """,delivery.get("notice_id"),delivery.get("event_id"),delivery.get("subscription_id"),delivery.get("registered_at"));
            assertThat(quarantined).isEqualTo(i==0 ? 1:0);
        }
        assertThat(copy.queryForObject("SELECT count(*) FROM interaction_push WHERE pending AND event_id=?",
                Integer.class,delivery.get("event_id"))).isZero();

        try (var server = new SpringApplicationBuilder(com.oneul.shareroom.ShareroomApplication.class,
                OidcSessionIntegrationTest.ProviderConfiguration.class)
                .run("--server.address=127.0.0.1","--server.port=0","--google.client.id=false",
                        "--spring.datasource.url="+url,"--spring.datasource.username="+user,
                        "--spring.datasource.password="+pg.getPassword(),"--spring.datasource.hikari.maximum-pool-size=4",
                        "--shareroom.push.worker.enabled=false","--shareroom.notices.scheduler.enabled=false",
                        "--shareroom.ai.worker.enabled=false","--shareroom.ai.base-url=http://127.0.0.1:1")) {
            int port=((WebServerApplicationContext) server).getWebServer().getPort();
            URI base=URI.create("http://127.0.0.1:"+port);
            var string=HttpResponse.BodyHandlers.ofString();
            assertThat(api.client.send(leaving.authenticated("/api/me").uri(base.resolve("/api/me")).build(),string).statusCode()).isEqualTo(401);
            assertThat(api.client.send(kept.authenticated(revoked).uri(base.resolve(revoked)).build(),string).statusCode()).isEqualTo(404);
            var token=api.client.send(kept.authenticated("/api/csrf").uri(base.resolve("/api/csrf")).build(),string);
            String csrf=api.json.readTree(token.body()).path("token").asString();
            for(UUID key : new UUID[]{beforeKey,UUID.randomUUID()}) {
                var request=kept.authenticated(TASKS).uri(base.resolve(TASKS)).header("X-CSRF-TOKEN",csrf)
                        .header("Idempotency-Key",key.toString()).header("Content-Type","application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(BODY)).build();
                var response=api.client.send(request,string);
                assertThat(response.statusCode()).isEqualTo(key.equals(beforeKey)?200:201);
                if(key.equals(beforeKey)) assertThat(api.json.readTree(response.body()).path("id")).isEqualTo(before.path("id"));
            }
            System.out.printf("RESTORE blocks=%d dumpMs=%d dbRestoreMs=%d outageToWriteMs=%d snapshotToOutageMs=%d " +
                    "afterBackupWritesMissing=1 session=401 revoked=404 replay=200 newWrite=201 acceptedStillPending=0%n",
                    blocks,(dumpDone-snapshot)/1_000_000,(restored-outage)/1_000_000,
                    (System.nanoTime()-outage)/1_000_000,(outage-snapshot)/1_000_000);
        }
    }

    private static void execute(PostgreSQLContainer pg,String... command) throws Exception {
        var result=pg.execInContainer(command);
        assertThat(result.getExitCode()).as("%s: %s",command[0],result.getStderr()).isZero();
    }
}

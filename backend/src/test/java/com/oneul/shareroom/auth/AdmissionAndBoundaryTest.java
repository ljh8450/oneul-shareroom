package com.oneul.shareroom.auth;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "google.client.id=false", "spring.session.jdbc.cleanup-cron=-",
        "shareroom.push.worker.enabled=false", "shareroom.notices.scheduler.enabled=false",
        "shareroom.ai.worker.enabled=false", "shareroom.ai.base-url=http://127.0.0.1:1",
        "SHAREROOM_PUBLIC_ORIGIN=http://localhost:5174", "spring.datasource.hikari.maximum-pool-size=4",
        "shareroom.budgets.ai=enforce", "shareroom.budgets.chat=enforce",
        "shareroom.budgets.calls=enforce", "shareroom.budgets.files=enforce",
        "shareroom.budgets.messages-per-minute=2", "shareroom.budgets.pending-jobs=1",
        "shareroom.budgets.jobs-per-day=2",
        "shareroom.budgets.active-calls=1", "shareroom.budgets.bytes-per-minute=4"})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class AdmissionAndBoundaryTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12").withReuse(false);
    @LocalServerPort int port;
    @Autowired OidcSessionIntegrationTest.MockOidcProvider provider;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    private String team(FixtureApi.Session user, String name, int expected) throws Exception {
        var before=state();
        var result = user.exchange("team", "POST", "/api/teams", UUID.randomUUID(),
                json.createObjectNode().put("name", name).toString(), expected);
        if(expected>=400) assertThat(state()).isEqualTo(before);
        else assertThat(db.queryForObject("SELECT name FROM teams WHERE id=?",String.class,
                UUID.fromString(result.get("id").asString()))).isEqualTo(name);
        return "/api/teams/" + result.path("id").asString("");
    }

    private java.util.Map<String,Object> state() {
        return db.queryForMap("""
                SELECT (SELECT count(*) FROM personal_tasks) AS tasks,
                       (SELECT count(*) FROM personal_events) AS events,
                       (SELECT count(*) FROM teams) AS teams,
                       (SELECT count(*) FROM memberships) AS memberships,
                       (SELECT jsonb_agg(t ORDER BY id)::text FROM routine_templates t) AS templates,
                       (SELECT count(*) FROM team_chat_messages) AS messages,
                       (SELECT count(*) FROM interaction_inbox) AS inbox,
                       (SELECT count(*) FROM interaction_push) AS pushes,
                       (SELECT count(*) FROM personal_reminders) AS reminders,
                       (SELECT count(*) FROM ai_jobs) AS jobs,
                       (SELECT count(*) FROM ai_call_attempts) AS calls,
                       (SELECT count(*) FROM write_requests) AS keys
                """);
    }

    private void checkEntry(FixtureApi.Session user,String id,String path,String body,int status) throws Exception {
        var before=state();
        var result=user.exchange(id,"POST",path,UUID.randomUUID(),body,status);
        if(status>=400) {
            assertThat(state()).as(id).isEqualTo(before);
            return;
        }
        var saved=user.get(id,path+"/"+result.get("id").asString());
        assertThat(saved).as(id).isEqualTo(result);
        var input=json.readTree(body);
        assertThat(saved.get("title").asString()).isEqualTo(input.get("title").asString().strip());
        assertThat(saved.get("memo")).isEqualTo(input.get("memo"));
        if(input.hasNonNull("endsAt"))
            assertThat(java.time.Instant.parse(saved.get("endsAt").asString()))
                    .isEqualTo(java.time.Instant.parse(input.get("endsAt").asString()));
    }

    private String task(String title, String memo) {
        var request = json.createObjectNode().put("title", title).putNull("dueAt").putNull("plannedDate");
        if (memo == null) request.putNull("memo");
        else request.put("memo", memo);
        return request.toString();
    }

    @Test
    void b07TiedTimestampsAtPageBoundaries() throws Exception {
        try (var api = new FixtureApi(port,json,provider)) {
            for (int count : new int[]{0,19,20,21,41}) {
                var user = api.login(400+count);
                db.update("""
                        INSERT INTO personal_tasks(id,owner_id,title,created_at)
                        SELECT gen_random_uuid(),?, 't'||n,timestamptz '2026-01-01 00:00Z'
                        FROM generate_series(1,?) n
                        """, user.owner, count);
                var legacy=user.get("original","/api/today").path("unplannedTasks");
                var page=user.get("B07","/api/today?pagedUnplanned=true");
                var all=json.createArrayNode();
                page.path("unplannedTasks").forEach(all::add);
                assertThat(all.size()).isEqualTo(Math.min(20,count));
                var next=page.path("unplannedNextCursor");
                assertThat(next.isString()).isEqualTo(count>20);
                while (next.isString()) {
                    var more=user.get("next","/api/today/unplanned?cursor="+
                            java.net.URLEncoder.encode(next.asString(),java.nio.charset.StandardCharsets.UTF_8));
                    assertThat(more.path("items").size()).isBetween(1,20);
                    more.path("items").forEach(all::add);
                    assertThat(all.size()).isLessThanOrEqualTo(count);
                    next=more.path("nextCursor");
                }
                assertThat(all.size()).isEqualTo(count);
                assertThat(all).isEqualTo(legacy);
            }
        }
    }

    @Test
    void plannerAndCalendarLimitsAndReplays() throws Exception {
        try (var api = new FixtureApi(port, json, provider)) {
            var a = api.login(301);
            for (int n : new int[]{0,1,39,40,41}) {
                var input = json.createObjectNode().put("title","루틴 "+n);
                var items = input.putArray("items");
                for (int i=0;i<n;i++) items.addObject().putNull("id").put("title","할 일 "+i)
                        .put("repeat","DAILY").putNull("startsLocalTime").putNull("quantity");
                var before=state();
                var created=a.exchange("B08","POST","/api/planner/routine-templates",UUID.randomUUID(),
                        input.toString(),n>0 && n<=40 ? 201:400);
                if(n==0 || n>40) assertThat(state()).isEqualTo(before);
                else assertThat(db.queryForObject("SELECT jsonb_array_length(items) FROM routine_templates WHERE id=?",
                        Integer.class,UUID.fromString(created.get("id").asString()))).isEqualTo(n);
            }
            String tasks = "/api/planner/tasks";
            for (int n : new int[]{0,1,119,120,121}) {
                String title = "  " + "😀".repeat(n) + "  ";
                int expected = n == 0 || n > 120 ? 400 : 201;
                checkEntry(a,"B01/"+n,tasks,task(title,null),expected);
            }
            for (int n : new int[]{0,999,1000,1001})
                checkEntry(a,"B02/"+n,tasks,task("경계","가".repeat(n)),n>1000 ? 400:201);
            checkEntry(a,"B02/absent",tasks,
                    "{\"title\":\"미입력\",\"dueAt\":null,\"plannedDate\":null}",400);
            for (String end : new String[]{"", "00:00:00", "00:00:00.000000999", "00:00:00.000001"}) {
                var input = json.createObjectNode().put("title","약속").putNull("memo")
                        .put("startsAt","2028-02-29T00:00:00+09:00").putNull("endsAt");
                if (!end.isEmpty()) input.put("endsAt", "2028-02-29T"+end+"+09:00");
                checkEntry(a,"B03/"+end,"/api/planner/events",input.toString(),
                        end.isEmpty() || end.endsWith("1") ? 201 : 400);
            }
            for (String day : new String[]{"0000-01-01","2027-02-29","2028-02-29","2028-03-01"})
                a.exchange("B04","GET","/api/planner/days/"+day,null,null,day.startsWith("2028") ? 200 : 400);
            var reader=api.login(399);
            db.update("""
                    INSERT INTO personal_tasks(id,owner_id,title,created_at)
                    SELECT gen_random_uuid(),?, 'limit'||n,now() FROM generate_series(1,101) n
                    """,reader.owner);
            var unchanged=state();
            for (String limit : new String[]{"","0","1","99","100","101"}) {
                boolean invalid=limit.equals("0") || limit.equals("101");
                var page=reader.exchange("B06","GET", tasks+(limit.isEmpty()?"":"?limit="+limit),null,null,invalid?400:200);
                if(!invalid) assertThat(page.path("items").size()).isEqualTo(limit.isEmpty()?20:Integer.parseInt(limit));
                assertThat(state()).isEqualTo(unchanged);
            }
            UUID key=UUID.randomUUID();
            String first=task("동일한 제목",null).replace("\"dueAt\":null", "\"dueAt\":\"2098-05-05T12:00:00Z\"");
            var saved=a.exchange("E05","POST",tasks,key,first,201);
            assertThat(a.exchange("E05","POST",tasks,key,first,200).path("id")).isEqualTo(saved.path("id"));
            a.exchange("E05","POST",tasks,key,task("다른 내용",null),409);
            String reminder="/api/planner/reminders/TASK/"+saved.path("id").asString();
            a.exchange("past","PUT",reminder,null,"{\"enabled\":true,\"remindAt\":\"2000-01-01T00:00:00Z\"}",400);
            for (int i=0;i<2;i++) a.exchange("only reminder","PUT",reminder,null,
                    "{\"enabled\":true,\"remindAt\":\"2098-05-05T11:50:00Z\"}",200);
            assertThat(a.exchange("E05","POST",tasks,UUID.randomUUID(),first,201).path("id")).isNotEqualTo(saved.path("id"));
            assertThat(db.queryForObject("SELECT count(*) FROM personal_tasks WHERE owner_id=? AND title=?",
                    Integer.class,a.owner,"동일한 제목")).isEqualTo(2);
            assertThat(db.queryForObject("SELECT count(*) FROM personal_reminders WHERE owner_id=? AND enabled",
                    Integer.class,a.owner)).isOne();
            // Three valid titles, three valid memos, and two distinct submissions.
            assertThat(db.queryForObject("SELECT count(*) FROM personal_tasks WHERE owner_id=?",Integer.class,a.owner)).isEqualTo(8);
        }
    }

    @Test
    void limitsNewWorkButKeepsReplaysOtherAccountsAndMediaAvailable() throws Exception {
        try (var api = new FixtureApi(port, json, provider)) {
            var a = api.login(302);
            var b = api.login(303);
            team(a, " ", 400);
            team(a, "가".repeat(81), 400);
            String team = team(a, "가".repeat(80), 201);
            String other = team(a, "나".repeat(79), 201);
            String theirs = team(b, "나", 201);
            String path = team+"/chat";
            for (int n : new int[]{0,2001,1,1999}) {
                var body=json.createObjectNode().put("body","가".repeat(n)).toString();
                UUID key=UUID.randomUUID();
                int expected = n==0 || n>2000 ? 400 : 204;
                var before=state();
                a.send("B14","POST",path,key,body,"application/json",expected);
                if (expected==204) a.send("replay","POST",path,key,body,"application/json",204);
                else assertThat(state()).isEqualTo(before);
            }
            String body=json.createObjectNode().put("body","가".repeat(2000)).toString();
            String csrf=a.get("csrf", "/api/csrf").get("token").asString();
            UUID key = UUID.randomUUID();
            var limited=api.client.send(a.authenticated(other+"/chat")
                    .header("Idempotency-Key",key.toString()).header("X-CSRF-TOKEN",csrf)
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(limited.statusCode()).isEqualTo(429);
            assertThat(limited.headers().firstValue("Retry-After")).contains("60");
            assertThat(json.readTree(limited.body()).path("code").asString()).isEqualTo("RATE_LIMITED");
            assertThat(db.queryForObject("SELECT count(*) FROM write_requests WHERE request_key=?",Integer.class,key)).isZero();
            b.send("other","POST",theirs+"/chat",UUID.randomUUID(),body,"application/json",204);
            UUID join=UUID.randomUUID();
            a.exchange("media","POST",team+"/media-session",join,null,200);
            a.exchange("media","POST",team+"/media-session",join,null,200);
            a.exchange("limited","POST",other+"/media-session",UUID.randomUUID(),null,429);
            a.exchange("replace","POST",team+"/media-session",UUID.randomUUID(),null,200);
            db.update("UPDATE write_requests SET created_at=now()-interval '1 minute' WHERE actor_id=?",a.owner);
            a.send("retry","POST",other+"/chat",key,body,"application/json",204);
        }
    }

    @Test
    void independentInstancesShareCommittedUsageAndRejectConflictingAdmission() throws Exception {
        try (var api = new FixtureApi(port, json, provider);
             var second = new org.springframework.boot.builder.SpringApplicationBuilder(
                     com.oneul.shareroom.ShareroomApplication.class, OidcSessionIntegrationTest.ProviderConfiguration.class)
                     .run("--server.address=127.0.0.1","--server.port=0","--google.client.id=false",
                             "--spring.datasource.url="+POSTGRES.getJdbcUrl(),
                             "--spring.datasource.username="+POSTGRES.getUsername(),
                             "--spring.datasource.password="+POSTGRES.getPassword(),
                             "--spring.datasource.hikari.maximum-pool-size=4",
                             "--shareroom.push.worker.enabled=false","--shareroom.notices.scheduler.enabled=false",
                             "--shareroom.ai.worker.enabled=false","--shareroom.ai.base-url=http://127.0.0.1:1",
                             "--shareroom.budgets.chat=enforce","--shareroom.budgets.messages-per-minute=2")) {
            var a=api.login(305);
            String room=team(a,"두 인스턴스",201)+"/chat";
            String message="{\"body\":\"안녕하세요\"}";
            var first=UUID.randomUUID();
            a.send("A","POST",room,first,message,"application/json",204);
            int other=((org.springframework.boot.web.server.context.WebServerApplicationContext) second)
                    .getWebServer().getPort();
            var remote=java.net.URI.create("http://127.0.0.1:"+other);
            String csrf=a.get("token","/api/csrf").path("token").asString();
            java.util.function.Function<UUID,HttpRequest> request = key -> a.authenticated(room)
                    .uri(remote.resolve(room)).header("X-CSRF-TOKEN",csrf)
                    .header("Content-Type","application/json").header("Idempotency-Key",key.toString())
                    .POST(HttpRequest.BodyPublishers.ofString(message)).build();
            var handler=HttpResponse.BodyHandlers.discarding();
            var retry=UUID.randomUUID();
            try (var connection=db.getDataSource().getConnection()) {
                connection.setAutoCommit(false);
                try (var lock=connection.prepareStatement("SELECT pg_advisory_xact_lock(7102,hashtext(?))")) {
                    lock.setString(1,a.owner.toString());
                    lock.execute();
                    var denied=api.client.send(request.apply(retry),handler);
                    assertThat(denied.statusCode()).isEqualTo(429);
                    assertThat(denied.headers().firstValue("Retry-After")).contains("1");
                    assertThat(api.client.send(request.apply(first),handler).statusCode()).isEqualTo(204);
                } finally {
                    connection.rollback();
                }
            }
            assertThat(api.client.send(request.apply(retry),handler).statusCode()).isEqualTo(204);
            a.send("A over","POST",room,UUID.randomUUID(),message,"application/json",429);
            assertThat(api.client.send(request.apply(UUID.randomUUID()),handler).statusCode()).isEqualTo(429);
            assertThat(db.queryForObject("SELECT count(*) FROM write_requests WHERE actor_id=? AND operation='postTeamChat'",
                    Integer.class,a.owner)).isEqualTo(2);
        }
    }

    @Test
    void aRetryUsesTheSameDailyAllowanceAndRejectionsDoNotConsumeIt() throws Exception {
        try (var api = new FixtureApi(port,json,provider)) {
            var a=api.login(306);
            String jobs="/api/ai/jobs";
            String body="{\"kind\":\"PERSONAL_PLAN\",\"externalConsent\":true,\"text\":\"업무 확인\"}";
            var first=a.exchange("start","POST",jobs,UUID.randomUUID(),body,202);
            var id=UUID.fromString(first.path("id").asString());
            String path=jobs+"/"+id+"/retry";
            UUID retry=UUID.randomUUID();
            String fail="UPDATE ai_jobs SET status='FAILED',error_code='PROVIDER' WHERE id=?";
            db.update(fail,id);
            a.exchange("retry","POST",path,retry,"{}",202);
            assertThat(a.exchange("lost pending","POST",path,retry,"{}",202).path("status").asString()).isEqualTo("PENDING");
            db.update(fail,id);
            assertThat(a.exchange("lost completed","POST",path,retry,"{}",202).path("status").asString()).isEqualTo("FAILED");
            a.exchange("conflict","POST",path,retry,"{\"refreshTarget\":true}",409);
            a.exchange("new attempt","POST",path,UUID.randomUUID(),"{}",429);
            a.exchange("new","POST",jobs,UUID.randomUUID(),body,429);
            assertThat(db.queryForObject("SELECT status FROM ai_jobs WHERE id=?",String.class,id)).isEqualTo("FAILED");
            assertThat(db.queryForObject("SELECT count(*) FROM write_requests WHERE actor_id=?",Integer.class,a.owner)).isEqualTo(2);
            assertThat(db.queryForObject("SELECT count(*) FROM ai_call_attempts",Integer.class)).isZero();
            db.update("UPDATE write_requests SET created_at=now()-interval '1 day' WHERE actor_id=?",a.owner);
            a.exchange("next day","POST",path,null,"{}",202);
        }
    }

    @Test
    void sharedFileAndAiBudgetsDoNotStoreRejectedPayloads() throws Exception {
        try (var api = new FixtureApi(port, json, provider)) {
            var a=api.login(304);
            var path=team(a,"자료",201);
            String type="multipart/form-data; boundary=case";
            String file="--case\r\nContent-Disposition: form-data; name=\"file\"; filename=\"file.txt\"\r\n"
                    +"Content-Type: text/plain\r\n\r\n1234\r\n--case--\r\n";
            var key=UUID.randomUUID();
            for(int i=0;i<2;i++) a.send("file","POST",path+"/chat/files",key,file,type,204);
            a.send("file","POST","/api/files?scope=PRIVATE&kind=ATTACHMENT",UUID.randomUUID(),file,type,429);
            assertThat(db.queryForObject("SELECT count(*) FROM file_assets WHERE owner_id=?",Integer.class,a.owner)).isZero();
            String budget="/api/ai/jobs";
            var aiKey=UUID.randomUUID();
            String memo="{\"kind\":\"PERSONAL_PLAN\",\"externalConsent\":true,\"text\":\"업무 확인\"}";
            a.exchange("AI","POST",budget,aiKey,memo,202);
            a.exchange("AI","POST",budget,aiKey,memo,202);
            a.exchange("AI","POST",budget,UUID.randomUUID(),memo,429);
            assertThat(db.queryForObject("SELECT count(*) FROM ai_jobs WHERE owner_id=?",Integer.class,a.owner)).isOne();
            a.exchange("manual","POST","/api/planner/tasks",UUID.randomUUID(),task("수동 저장",null),201);
        }
    }
}

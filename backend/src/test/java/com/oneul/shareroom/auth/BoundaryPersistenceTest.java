package com.oneul.shareroom.auth;

import java.util.List;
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
        "SHAREROOM_PUBLIC_ORIGIN=http://localhost:5174", "spring.datasource.hikari.maximum-pool-size=4"})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class BoundaryPersistenceTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12").withReuse(false);
    @LocalServerPort int port;
    @Autowired OidcSessionIntegrationTest.MockOidcProvider provider;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;

    // The only DB writer is the loopback server. Include the request ledger,
    // downstream effects and original meeting state in every rejection check.
    private List<?> state() {
        return db.queryForList("""
                SELECT (SELECT count(*) FROM meetings) AS meetings,
                       (SELECT count(*) FROM preparations) AS preparations,
                       (SELECT count(*) FROM meeting_materials) AS links,
                       (SELECT count(*) FROM notice_dispatches) AS dispatches,
                       (SELECT count(*) FROM notice_recipients) AS recipients,
                       (SELECT count(*) FROM notice_delivery_attempts) AS queued,
                       (SELECT count(*) FROM file_assets) AS files,
                       (SELECT count(*) FROM ai_jobs) AS jobs,
                       (SELECT count(*) FROM ai_call_attempts) AS calls,
                       (SELECT count(*) FROM write_requests) AS keys
                """);
    }

    private String meeting(FixtureApi.Session user, String id, int count) throws Exception {
        String meetings="/api/teams/"+id+"/meetings";
        var input=json.createObjectNode().put("title","회의").putNull("startsAt").putNull("callUrl");
        var items=input.putArray("preparations");
        for(int i=0;i<count;i++) items.addObject().put("title","준비 "+i).putNull("assigneeMembershipId")
                .put("dueKind","MEETING_START").putNull("fixedDueAt");
        var before=state();
        var response=user.exchange("B11/"+count,"POST",meetings,null,input.toString(),count<=30?201:400);
        if(count>30) {
            assertThat(state()).isEqualTo(before);
            return null;
        }
        var result=meetings+"/"+response.get("id").asString();
        assertThat(user.get("read",result).path("preparations").size()).isEqualTo(count);
        return result;
    }

    private String team(FixtureApi.Session owner) throws Exception {
        return owner.exchange("team","POST","/api/teams",UUID.randomUUID(),
                "{\"name\":\"경계\"}",201).get("id").asString();
    }

    @Test
    void b05b11b12b13RejectWithoutChangingTheRound() throws Exception {
        try (var api = new FixtureApi(port,json,provider)) {
            var a=api.login(601);
            for(int count:new int[]{0,1,29,30,31}) {
                var path=meeting(a, team(a), count);
                if(path==null) continue;
                // Only the two cases with links need materials. Use real links owned by this team.
                var items=json.createArrayNode();
                if(count>=29) for(int i=0;i<30;i++) {
                    var material=json.createObjectNode().put("kind","TEMPLATE").put("title","자료 "+i)
                            .put("url","https://example.org/item/"+i);
                    items.add(a.exchange("material","POST",path+"/materials",UUID.randomUUID(),
                            material.toString(),201).get("id"));
                }
                var prior=a.get("before",path).get("meeting");
                var body=json.createObjectNode().put("summary","정리");
                var next=body.putObject("nextMeeting").put("title","후속").putNull("startsAt").putNull("callUrl");
                next.putArray("preparations");
                var ids=next.putArray("materialIds");
                var before=state();
                if(count==0) {
                    for(String raw:new String[]{"0","2147483647","2147483648","1.5","\"1\""}) {
                        body.set("expectedVersion",json.readTree(raw));
                        a.exchange("B05/"+raw,"POST",path+"/finalize",UUID.randomUUID(),body.toString(),
                                raw.equals("2147483647")?409:400);
                        assertThat(state()).isEqualTo(before);
                    }
                }
                body.put("expectedVersion",1);
                if(count==1) {
                    for(String invalid:new String[]{" ","😀".repeat(4001)}) {
                        body.put("summary",invalid);
                        a.exchange("B12","POST",path+"/finalize",UUID.randomUUID(),body.toString(),400);
                        assertThat(state()).isEqualTo(before);
                    }
                }
                if(count==30) {
                    ids.add(items.get(0)).add(items.get(0));
                    a.exchange("B13/duplicate","POST",path+"/finalize",UUID.randomUUID(),body.toString(),400);
                    assertThat(state()).isEqualTo(before);
                    ids.removeAll().addAll(items).add(UUID.randomUUID().toString());
                    a.exchange("B13/31","POST",path+"/finalize",UUID.randomUUID(),body.toString(),400);
                    assertThat(state()).isEqualTo(before);
                    ids.removeAll();
                }
                assertThat(a.get("unchanged",path).get("meeting")).isEqualTo(prior);
                int size=count>=29 ? count : 0;
                for(int i=0;i<size;i++) ids.add(items.get(i));
                String summary="😀".repeat(switch(count) { case 29 -> 3999; case 30 -> 4000; default -> 1; });
                body.put("summary",summary);
                var completed=a.exchange("B12+B13/"+size,"POST",path+"/finalize",UUID.randomUUID(),body.toString(),201);
                assertThat(a.get("read-back",path).get("meeting").get("summary").asString()).isEqualTo(summary);
                UUID nextId=UUID.fromString(completed.get("nextMeeting").get("id").asString());
                assertThat(db.queryForList("SELECT material_id::text FROM meeting_materials WHERE meeting_id=? ORDER BY position",
                        String.class,nextId)).containsExactlyElementsOf(ids.values().stream().map(j->j.asString()).toList());
                System.out.println("BOUNDARY B05 B11 B12 B13 preparations="+count+" linked="+size+" persisted=true");
            }
        }
    }

    @Test
    void b16SelectedRecipientsMatchTheStoredDispatch() throws Exception {
        try (var api = new FixtureApi(port,json,provider)) {
            var a=api.login(602);
            String team=team(a);
            String path=meeting(a,team,0)+"/notices";
            var members=db.queryForList("""
                    WITH created AS (
                        INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name)
                        SELECT gen_random_uuid(),'synthetic','B16-'||i,'구성원 '||i FROM generate_series(1,101) i
                        RETURNING id)
                    INSERT INTO memberships(id,team_id,account_id,role,joined_at)
                    SELECT gen_random_uuid(),?,id,'MEMBER',now() FROM created RETURNING id::text
                    """,String.class,UUID.fromString(team));
            for(String audience:new String[]{"SELECTED","TEAM"}) {
                boolean teamWide=audience.equals("TEAM");
                for(int n:teamWide?new int[]{0,1}:new int[]{0,1,99,100,101,2}) {
                    boolean valid=teamWide ? n==0 : n>=1 && n<=100 && n!=2;
                    var body=json.createObjectNode().put("title","공지").put("body","확인").put("audience",audience)
                            .putNull("sourceMessageId").putNull("deliverAt");
                    var ids=body.putArray("membershipIds");
                    for(int i=0;i<n;i++) ids.add(members.get(n==2 ? 0 : i));
                    var before=state();
                    var result=a.exchange("B16/"+audience+"/"+n,"POST",path,UUID.randomUUID(),body.toString(),valid?202:400);
                    if(!valid) {
                        assertThat(state()).isEqualTo(before);
                        continue;
                    }
                    var saved=db.queryForList("SELECT membership_id::text FROM notice_recipients WHERE dispatch_id=?",
                            String.class,UUID.fromString(result.get("id").asString()));
                    int recipients=saved.size();
                    assertThat(recipients).isEqualTo(result.get("recipientCount").asInt());
                    // A team publication also includes the author, unlike a selected subset.
                    var expected=teamWide ? db.queryForList(
                            "SELECT id::text FROM memberships WHERE team_id=? AND revoked_at IS NULL",
                            String.class,UUID.fromString(team)) : members.subList(0,n);
                    assertThat(saved).containsExactlyInAnyOrderElementsOf(expected);
                    System.out.println("BOUNDARY B16 audience="+audience+" requested="+n+" persisted="+recipients);
                }
            }
        }
    }

    @Test
    void b24MultipartLimitPersistsOnlyAcceptedBytes() throws Exception {
        try (var api = new FixtureApi(port,json,provider)) {
            var a=api.login(603);
            int max=10*1024*1024;
            for(int n:new int[]{0,1,max-1,max,max+1}) {
                String file="--case\r\nContent-Disposition: form-data; name=\"file\"; filename=\"file.txt\"\r\n"
                        +"Content-Type: text/plain\r\n\r\n"+"x".repeat(n)+"\r\n--case--\r\n";
                int status=n==0 ? 400 : n>max ? 413 : 201;
                var before=state();
                var response=a.send("B24/"+n,"POST","/api/files?scope=PRIVATE&kind=ATTACHMENT",
                        UUID.randomUUID(),file,"multipart/form-data; boundary=case",status);
                if(status==201) {
                    String id=json.readTree(response).get("id").asString();
                    byte[] bytes=a.send("read","GET","/api/files/"+id+"/content",null,null,null,200);
                    assertThat(bytes).hasSize(n);
                    assertThat(java.util.Arrays.mismatch(bytes,"x".repeat(n).getBytes(java.nio.charset.StandardCharsets.US_ASCII))).isNegative();
                } else assertThat(state()).isEqualTo(before);
                System.out.println("BOUNDARY B24 bytes="+n+" status="+status);
            }
        }
    }
}

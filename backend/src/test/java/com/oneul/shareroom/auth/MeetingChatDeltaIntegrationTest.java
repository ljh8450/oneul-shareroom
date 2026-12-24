package com.oneul.shareroom.auth;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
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
class MeetingChatDeltaIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    @LocalServerPort int port;
    @Autowired OidcSessionIntegrationTest.MockOidcProvider provider;
    @Autowired ObjectMapper json;

    @Test
    @Timeout(60)
    void pagesOnlyAuthorizedNewerMessagesAndPreservesExclusiveBounds() throws Exception {
        try (var api = new FixtureApi(port, json, provider)) {
            var leader = api.login(1);
            var outsider = api.login(2);
            var team = leader.exchange("team", "POST", "/api/teams", UUID.randomUUID(),
                    "{\"name\":\"대화 시험\"}", 201);
            String meetings = "/api/teams/" + team.get("id").asString() + "/meetings";
            var room = leader.exchange("meeting", "POST", meetings, null,
                    "{\"title\":\"첫 회차\",\"startsAt\":null,\"callUrl\":null,\"preparations\":[]}", 201);
            String chat = meetings + "/" + room.get("id").asString() + "/chat";
            long head = 0;
            for (int i = 0; i < 21; i++) {
                var result = leader.exchange("post", "POST", chat, UUID.randomUUID(),
                        "{\"body\":\"" + "a".repeat(128) + "\"}", 201);
                if (i == 19) head = result.get("sequence").asLong();
            }
            var full = leader.send("full", "GET", chat, null, null, null, 200);
            var delta = leader.send("delta", "GET", chat + "?after=" + head, null, null, null, 200);
            var page = json.readTree(full);
            var change = json.readTree(delta);
            assertThat(page.get("viewer").asString()).isEqualTo(leader.owner.toString());
            assertThat(change.get("viewer")).isEqualTo(page.get("viewer"));
            assertThat(page.get("items")).hasSize(20);
            assertThat(change.get("items")).hasSize(1);
            assertThat(change.get("items").get(0)).isEqualTo(page.get("items").get(0));
            assertThat(change.get("nextCursor").isNull()).isTrue();
            assertThat(delta.length).isLessThan(full.length / 10);
            long last = page.get("items").get(0).get("sequence").asLong();
            var quiet = leader.send("quiet", "GET", chat + "?after=" + last, null, null, null, 200);
            assertThat(json.readTree(quiet).get("items")).isEmpty();
            System.out.printf("MEETING_CHAT_HTTP_BODY full=%d delta=%d quiet=%d%n", full.length, delta.length, quiet.length);

            String after = chat + "?after=" + page.get("nextCursor").asString();
            var burst = leader.get("burst", after + "&limit=2");
            var older = leader.get("older", after + "&cursor=" + burst.get("nextCursor").asString());
            assertThat(burst.get("items")).hasSize(2);
            assertThat(older.get("items")).hasSize(17);
            assertThat(older.get("items").get(0)).isEqualTo(page.get("items").get(2));
            assertThat(older.get("items").get(16)).isEqualTo(page.get("items").get(18));
            outsider.exchange("unauthorized", "GET", after, null, null, 404);
            for (String invalid : new String[]{"0", "-1", "9223372036854775808", "a"}) {
                leader.exchange("invalid", "GET", chat + "?after=" + invalid, null, null, 400);
            }
        }
    }
}

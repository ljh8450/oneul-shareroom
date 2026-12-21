package com.oneul.shareroom.support;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.support.application.SupportTickets;
import com.oneul.shareroom.support.domain.Ticket;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(properties="SHAREROOM_MASTER_EMAIL=master@example.org")
class OperatorOverviewTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    @Autowired OperatorOverview overview;
    @Autowired SupportTickets tickets;
    @Autowired JdbcTemplate db;

    @Test
    void verifiedMasterReceivesGeneralTicketsWithoutMembershipAndReportsTraffic() {
        UUID id = UUID.randomUUID();
        String issuer = "https://accounts.google.com";
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES (?,?,?,?)",
                id,issuer,id.toString(),"테스트");
        var user = mock(AccountOidcUser.class);
        when(user.getAccountId()).thenReturn(id);
        var token = OidcIdToken.withTokenValue("fixture")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).issuer(issuer)
                .subject(id.toString()).claim("email","master@example.org");
        when(user.getIdToken()).thenReturn(token.claim("email_verified",false).build());
        assertThatThrownBy(() -> overview.read(user)).isInstanceOf(ApiFailure.class);
        when(user.getIdToken()).thenReturn(token.claim("email_verified",true).build());
        var ticket = tickets.create(id, UUID.randomUUID(),new Ticket.TicketWrite(null,null,
                Ticket.Category.OTHER,"일반 문의","접수 확인")).ticket();
        var result = overview.read(user);
        assertThat(result.traffic().minutes()).isNotEmpty();
        assertThat(result.automation().serviceWide()).isTrue();
        assertThat(result.failedDeliveries()).isNull();
        assertThat(result.unanswered().oldestId()).isEqualTo(ticket.id());
        var page = OpsPage.parse(null,"10");
        assertThat(tickets.list(id,true,null,Ticket.Category.OTHER,Ticket.Scope.GENERAL,page).items()).hasSize(1);
        assertThat(tickets.list(id,true,null,Ticket.Category.ACCESS,null,page).items()).isEmpty();
        assertThat(tickets.list(id,true,null,null,Ticket.Scope.TEAM,page).items()).isEmpty();
        tickets.reply(id,true,ticket.id(),UUID.randomUUID(),new Ticket.ReplyWrite("답변", true));
        assertThat(overview.read(user).unanswered().count()).isZero();
    }
}

package com.oneul.shareroom.support.web;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.ai.web.AiUsageController;
import com.oneul.shareroom.api.ApiFailure;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
@SpringBootTest(properties="SHAREROOM_MASTER_EMAIL=master@example.org")
class ServiceRolesIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    @Autowired ServiceOperationsController operations;
    @Autowired AiUsageController usage;
    @Autowired JdbcTemplate db;

    private AccountOidcUser principal(UUID id, String email, boolean verified, String issuer) {
        var user = mock(AccountOidcUser.class);
        when(user.getAccountId()).thenReturn(id);
        when(user.getIdToken()).thenReturn(OidcIdToken.withTokenValue("fixture")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).issuer(issuer)
                .subject(id.toString()).claim("email",email).claim("email_verified",verified).build());
        return user;
    }

    @Test
    void verifiedMasterCanDelegateAndRevokeScopedRoles() {
        var masterId = UUID.randomUUID(); var target = UUID.randomUUID(); var team = UUID.randomUUID();
        String email = "master@example.org", issuer = "https://accounts.google.com";
        for (var id : List.of(masterId,target))
            db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES (?,?,?,?)",
                    id,issuer,id.toString(),"테스트");
        db.update("INSERT INTO teams(id,name) VALUES (?,?)",team,"테스트 팀");
        var master = principal(masterId,email,true,issuer);
        var member = principal(target,"member@example.org",true,issuer);
        var grant = new ServiceOperationsController.Change("AI_USAGE",null,true);
        for (var denied : List.of(member,principal(masterId,email,false,issuer),principal(masterId,email,true,"https://example.org")))
            assertThatThrownBy(() -> operations.set(denied,target,grant)).isInstanceOf(ApiFailure.class);
        assertThat(operations.set(master,target,grant).getBody().aiUsage()).isTrue();
        operations.set(master,target,grant);
        assertThat(usage.usage(member,null).getBody()).isNotNull();
        assertThatThrownBy(() -> operations.roles(member,target)).isInstanceOf(ApiFailure.class);
        assertThat(operations.set(master,target,new ServiceOperationsController.Change("TEAM_OPERATOR",team,true))
                .getBody().teams()).hasSize(1);
        assertThat(operations.set(master,target,new ServiceOperationsController.Change("TEAM_OPERATOR",team,false))
                .getBody().teams()).isEmpty();
        operations.set(master,target,new ServiceOperationsController.Change("AI_USAGE",null,false));
        assertThatThrownBy(() -> usage.usage(member,null)).isInstanceOf(ApiFailure.class);
        assertThat(db.queryForObject("SELECT count(*) FROM service_role_changes",Integer.class)).isEqualTo(4);
    }
}

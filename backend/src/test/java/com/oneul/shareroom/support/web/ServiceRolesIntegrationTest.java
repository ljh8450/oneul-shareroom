package com.oneul.shareroom.support.web;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.ai.web.AiUsageController;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.support.ServicePerformance.Channel;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(properties="SHAREROOM_MASTER_EMAIL=master@example.org")
class ServiceRolesIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    @Autowired ServiceOperationsController operations;
    @Autowired AiUsageController usage;
    @Autowired JdbcTemplate db;
    @Autowired PerformanceController performance;
    @Autowired com.oneul.shareroom.support.ServicePerformance metrics;

    @Test
    @org.springframework.transaction.annotation.Transactional
    void discordCountsConsentingBrowsersSeparatelyFromSocial(
            @Autowired @Qualifier("performanceTracking") Filter tracking) throws Exception {
        var master = principal(UUID.randomUUID(), "master@example.org", true, "https://accounts.google.com");
        var request = new MockHttpServletRequest("GET", "/");
        request.addHeader("Sec-Fetch-Dest", "document");
        request.addHeader("User-Agent", "Chrome");
        request.addHeader("Referer", "https://oneul-shareroom-guide.dev-miniberry.workers.dev/");
        request.setParameter("utm_source", "discord");
        var initial = new MockHttpServletResponse();
        tracking.doFilter(request, initial, (req, res) -> {});
        assertThat(initial.getCookie("sr_visitor")).isNull();

        var consent = new Cookie("sr_analytics_v1", "yes");
        request.setCookies(consent);
        var accepted = new MockHttpServletResponse();
        tracking.doFilter(request, accepted, (req, res) -> {});
        var visitor = accepted.getCookie("sr_visitor");
        assertThat(visitor).isNotNull();
        request.setCookies(consent, visitor);
        tracking.doFilter(request, new MockHttpServletResponse(), (req, res) -> {});
        request.setParameter("utm_source", "social");
        tracking.doFilter(request, new MockHttpServletResponse(), (req, res) -> {});

        var data = performance.report(master, 7).getBody();
        assertThat(data.sources()).anyMatch(row -> row.channel() == Channel.DISCORD && row.entries() == 2);
        assertThat(data.acquisitions()).anyMatch(row -> row.channel() == Channel.DISCORD
                && row.visitors() == 1 && row.sessions() == 1);
        assertThat(data.acquisitions()).anyMatch(row -> row.channel() == Channel.SOCIAL
                && row.visitors() == 1 && row.sessions() == 0);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void lifetimeUsesCountsAfterPruningAndDoesNotExtendPersonalRetention() {
        var master = principal(UUID.randomUUID(),"master@example.org",true,"https://accounts.google.com");
        var member = principal(UUID.randomUUID(),"member@example.org",true,"https://accounts.google.com");
        assertThatThrownBy(() -> performance.report(member,0)).isInstanceOf(ApiFailure.class);
        var old = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).minusDays(30);
        db.update("UPDATE service_measurement SET started_at=now()-interval '60 days',signup_started_at=now()-interval '60 days'");
        db.update("INSERT INTO service_signup_days VALUES (?,30,10)",old);
        db.update("INSERT INTO service_entries VALUES (?, 'GUIDE', 29)",old);
        var id = UUID.randomUUID();
        db.update("""
                INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name,created_at)
                VALUES (?,?,?,?::text,(?::date - 1)::timestamp AT TIME ZONE 'Asia/Seoul')
                """,id,"fixture",id.toString(),"member",old);
        db.update("INSERT INTO service_active_days VALUES (?,?)",old,id);
        db.update("INSERT INTO service_channel_visitors VALUES (?, 'GOOGLE', 'pruned')",old);
        metrics.prune();
        metrics.prune();
        var all = performance.report(master,0).getBody();
        assertThat(all.accountSignups()).isPositive();
        assertThat(all.days()).anyMatch(d -> d.date().equals(old) && d.active() >= 1 && d.entries()==29);
        assertThat(all.conversion().signups()).isGreaterThanOrEqualTo(10);
        assertThat(all.retention().getFirst().retained()).isPositive();
        assertThat(performance.report(master,30).getBody().days()).noneMatch(d -> d.date().equals(old));
        assertThat(db.queryForObject("SELECT count(*) FROM service_channel_visitors WHERE visitor_hash='pruned'", Long.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM service_active_days WHERE account_id=?", Long.class,id)).isZero();
    }

    @Test
    void performanceIsMasterOnlyAndCountsUniqueAccountsAcrossSeoulDays() {
        String issuer = "https://accounts.google.com";
        var master = principal(UUID.randomUUID(), "master@example.org", true, issuer);
        var member = principal(UUID.randomUUID(), "member@example.org", true, issuer);
        assertThatThrownBy(() -> performance.report(member,7)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> performance.report(master,8)).isInstanceOf(ApiFailure.class);
        var today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul"));
        db.update("UPDATE service_measurement SET started_at = now() - interval '35 days'");
        for (int offset : List.of(0, 6, 7, 29, 30)) {
            var id = UUID.randomUUID();
            db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES (?,?,?,?)",
                    id,issuer,id.toString(),"sample");
            db.update("INSERT INTO service_active_days VALUES (?,?)",today.minusDays(offset),id);
            if (offset == 0) db.update("INSERT INTO service_active_days VALUES (?,?)",today.minusDays(1),id);
        }
        db.update("INSERT INTO service_entries VALUES (?, 'NAVER', 2), (?, 'GOOGLE', 3)",today,today.minusDays(7));
        var response = performance.report(master,7);
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
        var data = response.getBody();
        assertThat(data.dau()).isEqualTo(1);
        assertThat(data.wau()).isEqualTo(2);
        assertThat(data.mau()).isEqualTo(4);
        assertThat(data.repeatWeekly()).isEqualTo(1);
        assertThat(data.sources()).hasSize(1);
        assertThat(data.acquisitions()).isEmpty();
        assertThat(data.sources().getFirst().entries()).isEqualTo(2);
        assertThat(data.days()).hasSize(7);
        assertThat(data.days().getFirst().active()).isOne();
        assertThat(performance.report(master,30).getBody().sources()).hasSize(2);
        db.update("UPDATE accounts SET deleted_at=now() WHERE id IN (SELECT account_id FROM service_active_days WHERE activity_day=?)",today);
        assertThat(performance.report(master,1).getBody().dau()).isZero();
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void exactReturnDaysExcludeImmatureAndDeletedAccountsAndRespectTrackingStart() {
        var master = principal(UUID.randomUUID(), "master@example.org", true, "https://accounts.google.com");
        var zone = java.time.ZoneId.of("Asia/Seoul");
        var today = java.time.LocalDate.now(zone);
        db.update("UPDATE service_measurement SET started_at = now() - interval '40 days', channel_started_at = now() - interval '40 days'");
        // Every group has a return yesterday, a late return today and a deleted account.
        for (int days : List.of(1,7,30)) {
            for (int i=0; i<3; i++) {
                var id = UUID.randomUUID();
                var created = today.minusDays(days+1).atStartOfDay(zone).toInstant();
                db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name,created_at) VALUES (?,?,?,?,?)",
                        id,"fixture",id.toString(),"member",java.sql.Timestamp.from(created));
                db.update("INSERT INTO service_active_days VALUES (?,?)", i == 1 ? today : today.minusDays(1),id);
                db.update("INSERT INTO service_signup_channels VALUES (?,?,?)",id,
                        i == 1 ? "NAVER" : "GOOGLE",today.minusDays(days+1));
                if (i == 2) db.update("UPDATE accounts SET deleted_at=now() WHERE id=?",id);
            }
        }
        db.update("INSERT INTO service_channel_visitors VALUES (?, 'GOOGLE', 'a'), (?, 'GOOGLE', 'a'), (?, 'NAVER', 'a'), (?, 'GOOGLE', 'b')",
                today,today.minusDays(1),today,today.minusDays(7));
        db.update("INSERT INTO service_channel_days VALUES (?, 'GOOGLE', 4,1),(?, 'NAVER', 10,3)",today,today.minusDays(7));
        db.update("INSERT INTO service_signup_days VALUES (?,4,1),(?,10,3)",today,today.minusDays(7));
        var data = performance.report(master,7).getBody();
        var google = data.acquisitions().getFirst();
        assertThat(google.channel().name()).isEqualTo("GOOGLE");
        assertThat(google.visitors()).isOne();
        assertThat(google.sessions()).isEqualTo(4);
        assertThat(google.signups()).isOne();
        assertThat(google.retention().stream().map(r -> r.eligible()).toList()).containsExactly(2L,2L,1L);
        assertThat(google.retention()).allSatisfy(r -> assertThat(r.retained()).isOne());
        assertThat(data.acquisitions().getLast().retention()).allSatisfy(r -> assertThat(r.retained()).isZero());
        assertThat(performance.report(master,30).getBody().acquisitions().getFirst().visitors()).isEqualTo(2);
        assertThat(data.conversion().sessions()).isEqualTo(4);
        assertThat(data.conversion().signups()).isEqualTo(1);
        assertThat(performance.report(master,30).getBody().conversion().signups()).isEqualTo(4);
        assertThat(data.retention().stream().map(r -> r.eligible()).toList()).containsExactly(4L,4L,2L);
        assertThat(data.retention()).allSatisfy(r -> assertThat(r.retained()).isOne());
        db.update("UPDATE service_measurement SET started_at = now()");
        assertThat(performance.report(master,1).getBody().retention()).allSatisfy(r -> assertThat(r.eligible()).isZero());
    }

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

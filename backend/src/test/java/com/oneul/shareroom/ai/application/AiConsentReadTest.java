package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.api.ApiFailure;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.*;

@Testcontainers
@DirtiesContext
@Transactional
@SpringBootTest(properties = {"shareroom.ai.worker.enabled=false", "spring.session.jdbc.cleanup-cron=-"})
class AiConsentReadTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");

    @Autowired JdbcTemplate db;
    @Autowired AiSources sources;
    @Autowired ObjectMapper json;

    final UUID team = UUID.randomUUID(), meeting = UUID.randomUUID(),
            leader = UUID.randomUUID(), member = UUID.randomUUID();

    @BeforeEach
    void setup() {
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        db.update("INSERT INTO teams(id,name) VALUES(?,'team')", team);
        for (var account : new UUID[] {leader, member}) {
            db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'test')",
                    account, account.toString());
            db.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES(?,?,?,?,now())",
                    UUID.randomUUID(), team, account, account.equals(leader) ? "LEADER" : "MEMBER");
        }
        db.update("INSERT INTO meetings(id,team_id,title,status) VALUES(?,?,'test','UNSCHEDULED')", meeting, team);
    }

    private AiSources.Consent write(UUID actor, boolean allowed) {
        return sources.consent(team, meeting, actor,
                json.createObjectNode().put("allowed",allowed).put("policyVersion", AiSources.POLICY));
    }

    private AiSources.Consent verify(UUID actor) {
        var snapshot = sources.consentStatus(team, meeting, actor);
        assertThat(snapshot).isEqualTo(sources.consent(team, meeting, actor, null));
        return snapshot;
    }

    @Test
    void displaysOnlyMyDecisionAndInvalidatesEarlierRecordingEpoch() {
        assertThat(verify(member).updatedAt()).isNull();
        assertThat(write(leader,true)).isEqualTo(verify(leader));
        assertThat(verify(leader).ready()).isFalse();
        assertThat(verify(member).allowed()).isFalse();
        assertThat(write(member,true)).isEqualTo(verify(member));
        var ready = verify(leader);
        assertThat(ready.ready()).isTrue();
        var input = json.createObjectNode().put("recordingEpoch", ready.epoch());
        sources.checkRecording(leader,team,meeting,input);
        write(member,false);
        var revoked = verify(leader);
        assertThat(revoked.allowed()).isTrue();
        assertThat(revoked.ready()).isFalse();
        assertThat(revoked.epoch()).isNotEqualTo(ready.epoch());
        assertThatThrownBy(() -> sources.checkRecording(leader,team,meeting,input)).isInstanceOf(ApiFailure.class);
    }

    @Test
    void missingOrRevokedMembershipAndHiddenMeetingStayInaccessible() {
        denied(team,meeting,UUID.randomUUID());
        denied(UUID.randomUUID(),meeting,member);
        denied(team,UUID.randomUUID(),member);
        write(member,true);
        var first = verify(leader).epoch();
        db.update("UPDATE memberships SET revoked_at=now() WHERE account_id=?",member);
        denied(team,meeting,member);
        assertThat(verify(leader).epoch()).isNotEqualTo(first);
        db.update("UPDATE memberships SET revoked_at=NULL,joined_at=now() WHERE account_id=?",member);
        assertThat(verify(member).allowed()).isFalse();
        db.update("UPDATE meetings SET status='CANCELED' WHERE id=?",meeting);
        db.update("""
                INSERT INTO team_entitlements(team_id,plan,history_depth,search_enabled,
                    version_history_enabled,audit_history_enabled,metrics_enabled)
                VALUES(?,'FREE',0,false,false,false,false)
                """, team);
        denied(team,meeting,leader);
    }

    private void denied(UUID scope, UUID room, UUID actor) {
        assertThatThrownBy(() -> sources.consentStatus(scope, room, actor))
                .isInstanceOf(ApiFailure.class).hasMessage(new ApiFailure(ApiFailure.Reason.NOT_FOUND).getMessage());
    }

    @Test
    void onlyTheDisplayReadAvoidsTheTeamLock() {
        db.execute("SELECT pg_stat_statements_reset()");
        var previous = sources.consent(team,meeting,member,null);
        var before = reads();
        assertThat(before).isEqualTo(new Reads(4, 1));
        db.execute("SELECT pg_stat_statements_reset()");
        assertThat(sources.consentStatus(team,meeting,member)).isEqualTo(previous);
        var after = reads();
        assertThat(after).isEqualTo(new Reads(1, 0));
        System.out.printf("AI_CONSENT before=%d after=%d lockBefore=%d lockAfter=%d%n",
                before.calls,after.calls,before.locks,after.locks);
    }

    record Reads(int calls, int locks) {}

    @Test
    void recordingTickReadsFreshAccountAndSessionWithExactlyOneStatement() {
        write(leader, true);
        var revision = write(member, true).epoch();
        var viewer = sources.recorder(team, meeting, leader);
        String session = UUID.randomUUID().toString(), primary = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO spring_session(primary_id, session_id, creation_time, last_access_time,
                    max_inactive_interval, expiry_time, principal_name)
                VALUES (?,?,0,0,120,?,?)
                """, primary, session, System.currentTimeMillis()+120_000, leader.toString());
        assertThat(sources.stillRecording(viewer, session, revision)).isFalse();
        db.update("INSERT INTO spring_session_attributes VALUES (?,'SPRING_SECURITY_CONTEXT',?)",
                primary, new byte[] {1});
        db.execute("SELECT pg_stat_statements_reset()");
        assertThat(sources.stillRecording(viewer, session, revision)).isTrue();
        assertThat(reads()).isEqualTo(new Reads(1,0));
        assertThat(sources.stillRecording(viewer, UUID.randomUUID().toString(), revision)).isFalse();
        db.update("UPDATE spring_session SET expiry_time=0 WHERE primary_id=?", primary);
        assertThat(sources.stillRecording(viewer, session, revision)).isFalse();
        db.update("UPDATE spring_session SET expiry_time=?,push_logout_started=true WHERE primary_id=?",
                System.currentTimeMillis()+120_000, primary);
        assertThat(sources.stillRecording(viewer, session, revision)).isFalse();
        db.update("UPDATE spring_session SET push_logout_started=false WHERE primary_id=?", primary);
        assertThat(sources.stillRecording(viewer, session, revision)).isTrue();
        db.update("""
                INSERT INTO account_deletion_ledger(account_id,identity_hash,request_id,deleted_at)
                VALUES(?,?,?,now())
                """, leader, new byte[32], UUID.randomUUID());
        assertThat(sources.stillRecording(viewer, session, revision)).isFalse();
    }

    private Reads reads() {
        return db.queryForObject("""
                SELECT sum(calls), sum(calls) FILTER (WHERE query ILIKE '%FOR UPDATE%')
                FROM pg_stat_statements
                WHERE (query ILIKE 'SELECT %' OR query ILIKE 'WITH viewer %')
                  AND query NOT ILIKE '%pg_stat_statements%'
                """, (row,n) -> new Reads(row.getInt(1),row.getInt(2)));
    }
}

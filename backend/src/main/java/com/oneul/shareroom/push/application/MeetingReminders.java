package com.oneul.shareroom.push.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MeetingReminders {
    private static final String SCHEDULE = """
            INSERT INTO reminder_jobs (id, preference_id, meeting_id, account_id, schedule_revision, subscription_id,
                                       due_at)
            SELECT gen_random_uuid(), p.id, m.id, ms.account_id, m.schedule_revision, s.id,
                   m.starts_at - INTERVAL '10 minutes'
            FROM reminder_preferences p
            JOIN meetings m ON m.id = p.meeting_id
            JOIN memberships ms ON ms.id = p.membership_id
            JOIN push_subscriptions s ON s.account_id = ms.account_id
            WHERE p.enabled AND ms.revoked_at IS NULL AND s.revoked_at IS NULL
                AND m.status = 'SCHEDULED' AND m.starts_at > ?
            """;
    private static final String REVIVE_CANCELED = """
            ON CONFLICT (meeting_id, schedule_revision, subscription_id) DO UPDATE
            SET status = 'PENDING', retry_after = NULL
            WHERE reminder_jobs.status = 'CANCELED'
            """;
    private static final String CANCEL = """
            UPDATE reminder_jobs
            SET status = 'CANCELED', lease_until = NULL, claim_token = NULL
            WHERE status IN ('PENDING', 'SENDING')
            """;

    private final JdbcTemplate jdbc;
    private final JdbcClient queries;
    private final Clock clock;

    MeetingReminders(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.queries = JdbcClient.create(jdbc);
        this.clock = clock;
    }

    public boolean enabled(UUID meetingId, UUID membershipId) {
        return jdbc.queryForList("""
                SELECT enabled FROM reminder_preferences WHERE meeting_id = ? AND membership_id = ?
                """, Boolean.class, meetingId, membershipId).stream().findFirst().orElse(false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void setPreference(UUID teamId, UUID meetingId, UUID membershipId, UUID accountId,
            boolean enabled, Instant now) {
        UUID preferenceId = jdbc.queryForObject("""
                INSERT INTO reminder_preferences (id, team_id, meeting_id, membership_id, account_id, enabled, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (meeting_id, membership_id) DO UPDATE
                SET enabled = EXCLUDED.enabled, updated_at = EXCLUDED.updated_at
                RETURNING id
                """, UUID.class, UUID.randomUUID(), teamId, meetingId, membershipId, accountId,
                enabled, Timestamp.from(now));
        if (enabled) {
            jdbc.update(SCHEDULE + " AND p.id = ?\n" + REVIVE_CANCELED, Timestamp.from(now), preferenceId);
        } else {
            jdbc.update(CANCEL + " AND preference_id = ?", preferenceId);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void replaceForMeeting(UUID meetingId) {
        // Team writes already hold the team lock. Lock all affected accounts in the same order
        // across teams before touching jobs, so a concurrent device registration sees one schedule.
        jdbc.queryForList("""
                SELECT a.id FROM accounts a
                WHERE EXISTS (
                    SELECT 1 FROM reminder_preferences p WHERE p.meeting_id = ? AND p.account_id = a.id
                )
                ORDER BY a.id FOR NO KEY UPDATE
                """, UUID.class, meetingId);
        jdbc.update(CANCEL + " AND meeting_id = ?", meetingId);
        jdbc.update(SCHEDULE + " AND m.id = ?\n" + REVIVE_CANCELED, Timestamp.from(clock.instant()), meetingId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void revokeForMembership(UUID membershipId, UUID accountId, Instant now) {
        lockAccount(accountId);
        jdbc.update("""
                UPDATE reminder_preferences SET enabled = FALSE, updated_at = ? WHERE membership_id = ? AND enabled
                """, Timestamp.from(now), membershipId);
        jdbc.update(CANCEL + """
                 AND preference_id IN (SELECT id FROM reminder_preferences WHERE membership_id = ?)
                """, membershipId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void lockAccount(UUID accountId) {
        jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE", UUID.class, accountId);
    }

    void scheduleForSubscription(UUID subscriptionId) {
        jdbc.update(SCHEDULE + " AND s.id = ?\n" + REVIVE_CANCELED, Timestamp.from(clock.instant()), subscriptionId);
    }

    public void cancelForSubscriptions(List<UUID> subscriptionIds) {
        if (!subscriptionIds.isEmpty()) {
            queries.sql(CANCEL + " AND subscription_id IN (:ids)").param("ids", subscriptionIds).update();
        }
    }
}

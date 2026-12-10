package com.oneul.shareroom.notice.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TeamNoticeAutomation {
    private static final String DUE =
            """
            FROM team_notice_reservations r WHERE r.due_at<=? AND r.expires_at>?
            AND NOT EXISTS(SELECT 1 FROM team_notice_publications n WHERE
                (n.kind,n.source_id,n.generation,n.membership_id)=(r.kind,r.source_id,r.generation,r.membership_id))
            """;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    TeamNoticeAutomation(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    // Re-read under the same team lock used by scheduling, assignments, membership and consent
    // writes.
    @Transactional
    public boolean publishNext() {
        var now = Timestamp.from(clock.instant());
        var teams =
                jdbc.queryForList(
                        "SELECT r.team_id " + DUE + " ORDER BY r.due_at LIMIT 1",
                        UUID.class,
                        now,
                        now);
        if (teams.isEmpty()) return false;
        UUID team = teams.getFirst();
        jdbc.queryForObject("SELECT id FROM teams WHERE id=? FOR UPDATE", UUID.class, team);
        var rows =
                jdbc.query(
                        "SELECT r.* "
                                + DUE
                                + " AND r.team_id=? ORDER BY"
                                + " r.due_at,r.kind,r.source_id,r.membership_id LIMIT 1",
                        (r, n) ->
                                new Due(
                                        r.getString("kind"),
                                        r.getObject("source_id", UUID.class),
                                        r.getLong("generation"),
                                        r.getObject("meeting_id", UUID.class),
                                        r.getObject("membership_id", UUID.class),
                                        r.getLong("activation"),
                                        r.getString("title"),
                                        r.getString("body"),
                                        r.getTimestamp("due_at")),
                        now,
                        now,
                        team);
        if (rows.isEmpty()) return true;
        Due due = rows.getFirst();
        UUID dispatch = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO notice_dispatches(id,team_id,meeting_id,kind,title,body,deliver_at,created_at,status)
                VALUES(?,?,?,'DIRECT',?,?,?,?,'PUBLISHED')
                """,
                dispatch,
                team,
                due.meeting(),
                due.title(),
                due.body(),
                due.at(),
                now);
        jdbc.update(
                "INSERT INTO team_notice_publications VALUES(?,?,?,?,?,?)",
                dispatch,
                due.kind(),
                due.source(),
                due.generation(),
                due.member(),
                due.activation());
        UUID recipient =
                jdbc.queryForObject(
                        """
                        INSERT INTO notice_recipients(team_id,dispatch_id,membership_id,created_at) VALUES(?,?,?,?) RETURNING id
                        """,
                        UUID.class,
                        team,
                        dispatch,
                        due.member(),
                        now);
        // Keep a fallback attempt while a basic reminder is pending; the device worker arbitrates.
        jdbc.update(
                """
                INSERT INTO notice_delivery_attempts(recipient_id,subscription_id,subscription_updated_at,queued_at)
                SELECT ?,s.id,s.updated_at,? FROM push_subscriptions s JOIN memberships m ON m.account_id=s.account_id
                WHERE m.id=? AND s.revoked_at IS NULL AND NOT (?='ROLE' AND EXISTS (
                    SELECT 1 FROM reminder_jobs j WHERE j.meeting_id=? AND j.schedule_revision=? AND j.subscription_id=s.id
                    AND j.status='ACCEPTED'))
                """,
                recipient,
                now,
                due.member(),
                due.kind(),
                due.meeting(),
                due.generation());
        return true;
    }

    private record Due(
            String kind,
            UUID source,
            long generation,
            UUID meeting,
            UUID member,
            long activation,
            String title,
            String body,
            Timestamp at) {}
}

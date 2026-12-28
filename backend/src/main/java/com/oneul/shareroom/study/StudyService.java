package com.oneul.shareroom.study;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.today.infrastructure.PlannerRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

@Service
class StudyService {
    enum Action { START, PAUSE, RESUME, STOP }
    record Command(Action action, Integer minutes, UUID sessionId) {}
    private record Timer(UUID id, int minutes, int remainingMs, Instant deadline, UUID taskId) {
        boolean paused() { return deadline == null; }
    }

    private final Clock clock;
    private final JdbcTemplate db;
    private final WriteRequests requests;
    private final StudyRead reads;
    private final PlannerRepository planner;
    private final ObjectMapper json;

    StudyService(Clock clock, JdbcTemplate db, WriteRequests requests, StudyRead reads, PlannerRepository planner,
            ObjectMapper json) {
        this.clock = clock;
        this.db = db;
        this.requests = requests;
        this.reads = reads;
        this.planner = planner;
        this.json = json;
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.MILLIS); }
    StudyRead.Me me(UUID actor) { return reads.me(actor, now()); }
    StudyRead.Board friends(UUID actor) { return reads.friends(actor, now()); }

    // Serialise even the first start (there is no timer row to lock yet). Take the
    // timestamp only after acquiring the lock to keep concurrent intervals disjoint.
    private void lockOwner(UUID actor) {
        if (db.queryForList("""
                SELECT id FROM accounts WHERE id = ? AND deleted_at IS NULL FOR NO KEY UPDATE
                """, UUID.class, actor).isEmpty()) throw new ApiFailure(AUTH_REQUIRED);
    }

    @Transactional
    public StudyRead.Me goal(UUID actor, UUID key, LocalDate date, StudyRead.Goal change) {
        lockOwner(actor);
        if (requests.claimSingle(actor, "changeStudyGoal", key, date + ":" + change, actor).isPresent()) {
            return me(actor);
        }
        Instant at = now();
        if (!date.equals(at.atZone(ZoneId.of("Asia/Seoul")).toLocalDate())
                || !planner.lockDayTasks(actor, change.minutes().keySet(), date)) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        String minutes = json.writeValueAsString(change.minutes());
        // Version zero is a create-only import, even when two devices open for the first time.
        int saved = change.version() == 0
                ? db.update("""
                        INSERT INTO study_goals(account_id, version, daily, plan_date, minutes)
                        VALUES (?, 1, ?, ?, ?::jsonb) ON CONFLICT (account_id) DO NOTHING
                        """, actor, change.daily(), date, minutes)
                : db.update("""
                        UPDATE study_goals SET version = version + 1, daily = ?, plan_date = ?, minutes = ?::jsonb
                        WHERE account_id = ? AND version = ?
                        """, change.daily(), date, minutes, actor, change.version());
        if (saved != 1) throw new ApiFailure(VERSION_CONFLICT);
        return reads.me(actor, at);
    }

    @Transactional
    public StudyRead.Me timer(UUID actor, UUID key, Command command, UUID taskId) {
        lockOwner(actor);
        // Preserve fingerprints for retries of existing, unlinked commands across the upgrade.
        String request = taskId == null ? command.toString() : command + ":task:" + taskId;
        if (requests.claimSingle(actor, "changeStudyTimer", key, request, actor).isPresent()) {
            return me(actor); // A lost response may arrive after another device changed the timer.
        }
        Instant at = now();
        if (taskId != null && !planner.lockDayTask(actor, taskId, at.atZone(ZoneId.of("Asia/Seoul")).toLocalDate())) {
            throw new ApiFailure(NOT_FOUND);
        }
        var timer = db.query("""
                SELECT t.id, t.minutes, t.remaining_ms, t.deadline, task.id FROM study_timers t
                LEFT JOIN personal_tasks task ON task.id = t.task_id AND task.owner_id = t.account_id
                    AND task.deleted_at IS NULL
                WHERE t.account_id = ? AND (t.deadline IS NULL OR t.deadline > ?)
                """, (r, i) -> new Timer(r.getObject(1, UUID.class), r.getInt(2), r.getInt(3),
                    r.getTimestamp(4) == null ? null : r.getTimestamp(4).toInstant(), r.getObject(5, UUID.class)),
                actor, Timestamp.from(at))
                .stream().findFirst().orElse(null);
        if (command.action() == Action.START) {
            if (timer != null) throw new ApiFailure(VERSION_CONFLICT);
            run(actor, new Timer(UUID.randomUUID(), command.minutes(), command.minutes() * 60_000, null, taskId), at);
        } else {
            if (timer == null || !timer.id().equals(command.sessionId())) throw new ApiFailure(VERSION_CONFLICT);
            switch (command.action()) {
                case RESUME -> {
                    if (!timer.paused()) throw new ApiFailure(VERSION_CONFLICT);
                    run(actor, timer, at);
                }
                case PAUSE, STOP -> {
                    if (!timer.paused()) {
                        int changed = db.update("""
                                UPDATE study_intervals SET ends_at = ?
                                WHERE account_id = ? AND timer_id = ? AND ends_at = ? AND started_at <= ?
                                """, Timestamp.from(at), actor, timer.id(), Timestamp.from(timer.deadline()), Timestamp.from(at));
                        if (changed != 1) throw new ApiFailure(VERSION_CONFLICT);
                    }
                    if (command.action() == Action.STOP) {
                        db.update("DELETE FROM study_timers WHERE account_id = ?", actor);
                    } else {
                        if (timer.paused()) throw new ApiFailure(VERSION_CONFLICT);
                        db.update("UPDATE study_timers SET deadline = NULL, remaining_ms = ? WHERE account_id = ?",
                                Duration.between(at, timer.deadline()).toMillis(), actor);
                    }
                }
                default -> throw new ApiFailure(VALIDATION_FAILED);
            }
        }
        return reads.me(actor, at);
    }

    private void run(UUID actor, Timer timer, Instant at) {
        Timestamp end = Timestamp.from(at.plusMillis(timer.remainingMs()));
        db.update("""
                INSERT INTO study_timers (account_id, id, minutes, remaining_ms, deadline, task_id) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (account_id) DO UPDATE SET id = excluded.id, minutes = excluded.minutes,
                    remaining_ms = excluded.remaining_ms, deadline = excluded.deadline, task_id = excluded.task_id
                """, actor, timer.id(), timer.minutes(), timer.remainingMs(), end, timer.taskId());
        db.update("""
                INSERT INTO study_intervals (id, account_id, timer_id, started_at, ends_at, task_id) VALUES (?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), actor, timer.id(), Timestamp.from(at), end, timer.taskId());
    }

    @Transactional
    public StudyRead.Board share(UUID actor, UUID key, StudyRead.Sharing change, StudyRead.Sharing expected) {
        lockOwner(actor);
        if (requests.claimSingle(actor, "shareStudy", key, change + ":" + expected, actor).isPresent()) {
            return friends(actor);
        }
        // A stale dialog must not add back a recipient another device has just removed.
        // Incoming friendship grants do not affect the sender's own settings.
        List<UUID> current = db.query("""
                SELECT friendship_id, mode FROM study_shares WHERE account_id = ?
                """, (r, i) -> {
            if (!expected.mode().name().equals(r.getString("mode"))) throw new ApiFailure(VERSION_CONFLICT);
            return r.getObject("friendship_id", UUID.class);
        }, actor);
        if (!expected.friendIds().equals(current.stream().sorted().toList())) throw new ApiFailure(VERSION_CONFLICT);
        UUID[] ids = change.friendIds().toArray(UUID[]::new);
        if (ids.length > 0) {
            // Lock first, so a simultaneous unfriend either wins or revokes the newly saved grant.
            var accepted = db.queryForList("""
                    SELECT id FROM friendships
                    WHERE id = ANY (?) AND ? IN (sender, recipient) AND accepted_at IS NOT NULL AND ended_at IS NULL
                    ORDER BY id FOR SHARE
                    """, UUID.class, ids, actor);
            if (accepted.size() != ids.length) throw new ApiFailure(NOT_FOUND);
        }
        db.update("DELETE FROM study_shares WHERE account_id = ? AND NOT (friendship_id = ANY (?))", actor, ids);
        Instant at = now();
        if (ids.length > 0) {
            db.update("""
                    INSERT INTO study_shares (friendship_id, account_id, mode, granted_at)
                    SELECT unnest(?::uuid[]), ?, ?, ?
                    ON CONFLICT (friendship_id, account_id) DO UPDATE SET mode = excluded.mode,
                        granted_at = CASE WHEN study_shares.mode IN ('TIME', 'BOTH') AND excluded.mode IN ('TIME', 'BOTH')
                            THEN study_shares.granted_at ELSE excluded.granted_at END
                    WHERE study_shares.mode <> excluded.mode
                    """, ids, actor, change.mode().name(), Timestamp.from(at));
        }
        return reads.friends(actor, at);
    }
}

package com.oneul.shareroom.study;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Component
class StudyRead {
    enum Mode { PRIVATE, STATUS, TIME, BOTH }
    record Session(UUID id, int minutes, int remainingSeconds, boolean paused, UUID taskId) {}
    record Goal(int version, int daily, Map<UUID, Integer> minutes) {}
    record Me(LocalDate date, Instant now, Integer[] week, Session session, long focusSeconds,
              Map<UUID, Integer> taskSeconds, Goal goal) {}
    record Sharing(Mode mode, List<UUID> friendIds) {}
    record Friend(UUID id, String displayName, String note, Mode mode, String status,
                  Integer elapsedSeconds, Integer[] week, Integer[] overlapWeek) {}
    record Board(LocalDate date, Instant now, Integer[] week, Session session, long focusSeconds,
                 Map<UUID, Integer> taskSeconds, Goal goal, Sharing sharing, List<Friend> friends) {}

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final TypeReference<Map<UUID, Integer>> ALLOCATIONS = new TypeReference<>() {};
    private final JdbcTemplate db;
    private final ObjectMapper json;

    StudyRead(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    // The outgoing grant and the viewer's note are intentionally independent of the
    // other person's incoming grant. Only the relationship ID ever reaches the client.
    private static final String PEOPLE = """
            WITH input AS (
                SELECT ?::uuid AS actor, ?::timestamptz AS as_of, ?::date AS today
            ), people AS (
                SELECT actor AS owner, NULL::uuid AS friendship, NULL::text AS name, NULL::text AS note,
                       NULL::text AS outgoing, 'BOTH'::text AS mode, '-infinity'::timestamptz AS since,
                       NULL::timestamptz AS added, NULL::timestamptz AS mutual_since
                FROM input
            """;
    private static final String FRIENDS = """
                UNION ALL
                SELECT peer.id, f.id, peer.display_name,
                       CASE WHEN f.sender = v.actor THEN f.sender_note ELSE f.recipient_note END,
                       sent.mode, coalesce(received.mode, 'PRIVATE'), received.granted_at, f.created_at,
                       CASE WHEN sent.mode IN ('TIME','BOTH') AND received.mode IN ('TIME','BOTH')
                            THEN greatest(sent.granted_at, received.granted_at) END
                FROM input v JOIN friendships f ON (f.sender = v.actor OR f.recipient = v.actor)
                JOIN accounts peer ON peer.id = CASE WHEN f.sender = v.actor THEN f.recipient ELSE f.sender END
                LEFT JOIN study_shares sent ON sent.friendship_id = f.id AND sent.account_id = v.actor
                LEFT JOIN study_shares received ON received.friendship_id = f.id AND received.account_id = peer.id
                WHERE f.accepted_at IS NOT NULL AND f.ended_at IS NULL AND peer.deleted_at IS NULL
            """;

    // One snapshot for permissions, current timer and totals. Intersect the uninterrupted
    // intervals with each Seoul day, the current grant and server time before summing.
    // TIME omits the entire unfinished timer, including all its previous paused legs.
    private static final String DAYS = """
            ), days AS (
                SELECT (today + n)::timestamp AT TIME ZONE 'Asia/Seoul' AS lo,
                       (today + n + 1)::timestamp AT TIME ZONE 'Asia/Seoul' AS hi
                FROM input, generate_series(-6, 0) n
            ), mine AS MATERIALIZED (
                -- Merge once for all friends. An outgoing TIME grant excludes every unfinished leg.
                SELECT range_agg(tstzrange(i.started_at, i.ends_at)) AS live,
                       range_agg(tstzrange(i.started_at, i.ends_at))
                           FILTER (WHERE i.timer_id IS DISTINCT FROM t.id) AS finished
                FROM input v
                JOIN study_intervals i ON i.account_id = v.actor AND i.started_at < v.as_of
                    AND i.ends_at > (SELECT min(lo) FROM days)
                LEFT JOIN study_timers t ON t.account_id = v.actor AND (t.deadline IS NULL OR t.deadline > v.as_of)
                WHERE EXISTS (SELECT FROM people WHERE mutual_since IS NOT NULL)
            ), tasks AS (
                -- Only the viewer's visible task ids and seconds at this snapshot can leave the query.
                SELECT task.id, floor(sum(extract(epoch FROM least(i.ends_at, v.as_of)
                         - greatest(i.started_at, v.today::timestamp AT TIME ZONE 'Asia/Seoul'))))::integer AS seconds
                FROM input v
                JOIN study_intervals i ON i.account_id = v.actor AND i.started_at < v.as_of
                    AND i.ends_at > v.today::timestamp AT TIME ZONE 'Asia/Seoul'
                JOIN personal_tasks task ON task.id = i.task_id AND task.owner_id = v.actor AND task.deleted_at IS NULL
                GROUP BY task.id
            )
            """;
    private static final String TOTALS = """
            SELECT p.friendship, p.name, p.note, p.outgoing, p.mode,
                   g.version AS goal_version, g.daily AS goal_daily,
                   CASE WHEN g.plan_date = v.today THEN g.minutes END AS goal_minutes,
                   CASE WHEN p.friendship IS NULL THEN t.id END AS timer,
                   task.id AS task_id,
                   CASE WHEN p.friendship IS NULL THEN (SELECT array_agg(id ORDER BY id) FROM tasks) END AS task_ids,
                   CASE WHEN p.friendship IS NULL THEN (SELECT array_agg(seconds ORDER BY id) FROM tasks) END AS task_seconds,
                   CASE WHEN p.friendship IS NULL THEN t.minutes END AS minutes,
                   -- A start or grant can commit after the app sampled as_of, before this snapshot.
                   CASE WHEN p.friendship IS NULL THEN least(
                       ceil(extract(epoch FROM t.deadline - v.as_of)), ceil(t.remaining_ms / 1000.0)
                   )::integer END AS remaining,
                   CASE WHEN p.mode IN ('STATUS', 'BOTH') THEN
                       CASE WHEN t.id IS NULL THEN 'IDLE' WHEN t.deadline IS NULL THEN 'BREAK' ELSE 'FOCUS' END
                   END AS status,
                   totals.week, totals.overlap_week,
                   -- One uncorrelated aggregate for the viewer only. No peer lifetime total is read.
                   CASE WHEN p.friendship IS NULL THEN (
                       SELECT coalesce(floor(sum(extract(epoch FROM least(i.ends_at, own.as_of) - i.started_at))), 0)::bigint
                       FROM input own JOIN study_intervals i ON i.account_id = own.actor AND i.started_at < own.as_of
                   ) END AS focus_seconds,
                   CASE WHEN p.mode = 'BOTH' AND t.deadline IS NOT NULL
                       THEN floor(totals.elapsed / 60)::integer * 60 END AS elapsed
            FROM input v CROSS JOIN people p
            LEFT JOIN study_goals g ON p.friendship IS NULL AND g.account_id = v.actor
            LEFT JOIN study_timers t ON t.account_id = p.owner AND p.mode <> 'PRIVATE'
                AND (t.deadline IS NULL OR t.deadline > v.as_of)
            LEFT JOIN personal_tasks task ON p.friendship IS NULL AND task.id = t.task_id
                AND task.owner_id = v.actor AND task.deleted_at IS NULL
            LEFT JOIN LATERAL (
                SELECT array_agg(
                    CASE WHEN hi <= p.since THEN NULL
                         WHEN p.friendship IS NULL THEN floor(seconds)::integer
                         ELSE floor(seconds / 60)::integer * 60 END ORDER BY lo
                ) AS week, sum(running) AS elapsed,
                CASE WHEN p.mutual_since IS NOT NULL THEN array_agg(
                    CASE WHEN hi > p.mutual_since THEN (
                        -- Multirange intersection counts each instant once. Round only after summing the day.
                        SELECT floor(coalesce(sum(extract(epoch FROM upper(r) - lower(r))), 0) / 60)::integer * 60
                        FROM unnest(shared * CASE WHEN p.outgoing = 'TIME' THEN mine.finished ELSE mine.live END) r
                    ) END ORDER BY lo
                ) END AS overlap_week
                FROM (
                    SELECT d.lo, d.hi, coalesce(sum(slice.sec), 0) AS seconds,
                           coalesce(sum(slice.sec) FILTER (WHERE i.timer_id = t.id), 0) AS running,
                           range_agg(tstzrange(greatest(i.started_at, d.lo, p.mutual_since),
                                               least(i.ends_at, d.hi, v.as_of)))
                               FILTER (WHERE i.id IS NOT NULL AND p.mutual_since < least(i.ends_at,d.hi,v.as_of))
                               AS shared
                    FROM days d
                    LEFT JOIN study_intervals i ON i.account_id = p.owner AND p.since <= v.as_of
                        AND i.ends_at > greatest(d.lo, p.since) AND i.started_at < least(d.hi, v.as_of)
                        AND (p.mode <> 'TIME' OR i.timer_id IS DISTINCT FROM t.id)
                    CROSS JOIN LATERAL (SELECT CASE WHEN i.id IS NOT NULL AND d.hi > p.since
                        THEN extract(epoch FROM least(i.ends_at, d.hi, v.as_of)
                            - greatest(i.started_at, d.lo, p.since)) END AS sec) slice
                    WHERE p.mode IN ('TIME','BOTH')
                    GROUP BY d.lo, d.hi
                ) daily CROSS JOIN mine
            ) totals ON true
            ORDER BY p.added DESC NULLS FIRST, p.friendship
            """;

    Me me(UUID actor, Instant now) {
        var date = now.atZone(SEOUL).toLocalDate();
        return db.queryForObject(PEOPLE + DAYS + TOTALS, (r, n) -> readMe(r, date, now),
                actor, Timestamp.from(now), date);
    }

    Board friends(UUID actor, Instant now) {
        var date = now.atZone(SEOUL).toLocalDate();
        return db.query(PEOPLE + FRIENDS + DAYS + TOTALS, rows -> {
            if (!rows.next()) throw new IllegalStateException("Missing owner");
            Me me = readMe(rows, date, now);
            var ids = new ArrayList<UUID>();
            var mode = Mode.PRIVATE;
            var friends = new ArrayList<Friend>();
            while (rows.next()) {
                UUID id = rows.getObject("friendship", UUID.class);
                if (rows.getString("outgoing") != null) {
                    ids.add(id);
                    mode = Mode.valueOf(rows.getString("outgoing"));
                }
                friends.add(new Friend(id, rows.getString("name"), rows.getString("note"),
                        Mode.valueOf(rows.getString("mode")), rows.getString("status"),
                        rows.getObject("elapsed", Integer.class), seconds(rows, "week"), seconds(rows, "overlap_week")));
            }
            return new Board(date, now, me.week(), me.session(), me.focusSeconds(), me.taskSeconds(), me.goal(),
                    new Sharing(mode, ids), friends);
        }, actor, Timestamp.from(now), date);
    }

    private Me readMe(ResultSet row, LocalDate date, Instant now) throws SQLException {
        UUID id = row.getObject("timer", UUID.class);
        var session = id == null ? null : new Session(id, row.getInt("minutes"), row.getInt("remaining"),
                "BREAK".equals(row.getString("status")), row.getObject("task_id", UUID.class));
        var tasks = new LinkedHashMap<UUID,Integer>();
        var ids = row.getArray("task_ids");
        if (ids != null) {
            var keys = (UUID[]) ids.getArray();
            var values = seconds(row, "task_seconds");
            for (int i = 0; i < keys.length; i++) tasks.put(keys[i], values[i]);
        }
        int version = row.getInt("goal_version");
        String minutes = row.getString("goal_minutes");
        var goal = new Goal(version, version == 0 ? 180 : row.getInt("goal_daily"),
                minutes == null ? Map.of() : json.readValue(minutes, ALLOCATIONS));
        return new Me(date, now, seconds(row, "week"), session, row.getLong("focus_seconds"), tasks, goal);
    }

    private Integer[] seconds(ResultSet row, String column) throws SQLException {
        var array = row.getArray(column);
        return array == null ? null : (Integer[]) array.getArray();
    }
}

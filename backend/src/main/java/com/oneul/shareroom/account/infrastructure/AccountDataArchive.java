package com.oneul.shareroom.account.infrastructure;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.oneul.shareroom.account.application.DataRequests;
import org.springframework.util.StreamUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountDataArchive {
    private static final String FILES = """
            FROM file_assets f WHERE f.owner_id = ? AND f.revoked_at IS NULL
                AND (f.team_id IS NULL OR (EXISTS (
                    SELECT 1 FROM memberships m WHERE m.team_id = f.team_id AND m.account_id = f.owner_id
                        AND m.revoked_at IS NULL
                ) AND EXISTS (SELECT 1 FROM visible_team_files public_file WHERE public_file.id = f.id)))
            ORDER BY f.id
            """;
    private static final List<Dataset> DATA = List.of(
            new Dataset("profile", "SELECT id, display_name, created_at FROM accounts WHERE id = ?"),
            new Dataset("study-intervals", """
                    SELECT i.timer_id, i.started_at, least(i.ends_at, CURRENT_TIMESTAMP) AS studied_until,
                           t.id AS task_id
                    FROM study_intervals i LEFT JOIN personal_tasks t
                      ON t.id=i.task_id AND t.owner_id=i.account_id AND t.deleted_at IS NULL
                    WHERE i.account_id = ? ORDER BY i.started_at, i.id
                    """),
            new Dataset("study-goals", """
                    SELECT daily, plan_date, minutes FROM study_goals WHERE account_id = ?
                    """),
            new Dataset("study-sharing", """
                    SELECT friendship_id, mode, granted_at FROM study_shares WHERE account_id = ? ORDER BY friendship_id
                    """),
            new Dataset("community-posts", """
                    SELECT id, kind, topic, slot, rhythm, style, created_at, expires_at, closed_at
                    FROM community_posts WHERE owner_id = ? ORDER BY created_at, id
                    """),
            new Dataset("community-applications", """
                    SELECT id, post_id, intent, status, created_at, updated_at
                    FROM community_applications WHERE applicant_id = ? ORDER BY created_at, id
                    """),
            new Dataset("community-flags", """
                    SELECT post_id, reason, created_at FROM community_flags WHERE reporter_id = ? ORDER BY created_at, post_id
                    """),
            new Dataset("community-blocks", """
                    SELECT id, created_at FROM community_blocks WHERE blocker_id = ? ORDER BY created_at, id
                    """),
            new Dataset("friend-notes", """
                    SELECT f.id, CASE WHEN f.sender = me.id THEN f.sender_note ELSE f.recipient_note END AS note
                    FROM friendships f CROSS JOIN (SELECT ?::uuid AS id) me
                    WHERE me.id IN (f.sender, f.recipient) AND f.accepted_at IS NOT NULL AND f.ended_at IS NULL
                    """),
            new Dataset("my-friend-messages", """
                    SELECT id, friendship_id, body, created_at FROM friend_chat_messages
                    WHERE author_id = ? ORDER BY sequence
                    """),
            new Dataset("my-team-messages", """
                    SELECT c.id, c.team_id, c.body, c.created_at FROM team_chat_messages c
                    JOIN memberships m ON m.id = c.author_membership_id
                    WHERE m.account_id = ? ORDER BY c.sequence
                    """),
            new Dataset("tasks", """
                    SELECT id, title, memo, planned_date, due_at, completed_at, created_at
                    FROM personal_tasks WHERE owner_id = ? AND deleted_at IS NULL ORDER BY id
                    """),
            new Dataset("events", "SELECT id, title, memo, starts_at, ends_at FROM personal_events WHERE owner_id = ? ORDER BY id"),
            new Dataset("external-calendar-items", """
                    SELECT i.id,i.title,i.starts_at,i.ends_at,i.all_day FROM calendar_items i
                    JOIN calendar_connections c ON c.id=i.connection_id WHERE c.owner_id=? ORDER BY i.id
                    """),
            new Dataset("personal-reminders", """
                    SELECT target_type,target_id,enabled,remind_at FROM personal_reminder_schedule WHERE owner_id=? ORDER BY id
                    """),
            new Dataset("routine-templates", "SELECT id, title, items FROM routine_templates WHERE owner_id = ? ORDER BY id"),
            new Dataset("routine-days", "SELECT routine_date, template_id FROM routine_days WHERE owner_id = ? ORDER BY routine_date"),
            new Dataset("routine-entries", """
                    SELECT id, routine_date, title, status, quantity, progress_memo
                    FROM routine_entries WHERE owner_id = ? ORDER BY routine_date, position, id
                    """),
            new Dataset("reflections", """
                    SELECT reflection_date, target_date, note, schedule_ids, updated_at FROM reflections WHERE owner_id = ? ORDER BY reflection_date
                    """),
            new Dataset("requests", """
                    SELECT id, kind, status, requested_at, updated_at, expires_at
                    FROM data_requests WHERE account_id = ? ORDER BY requested_at, id
                    """),
            new Dataset("support", """
                    SELECT id, category, title, body, status, created_at FROM support_tickets WHERE requester_id = ?
                    ORDER BY created_at, id
                    """),
            new Dataset("attachments", """
                    SELECT f.id, f.name, f.size, f.content_type, f.team_id, f.version, f.created_at,
                        'files/' || f.id || '.bin' AS archive_path
                    """ + FILES));

    private final JdbcTemplate jdbc;
    private final DataRequests requests;

    AccountDataArchive(JdbcTemplate jdbc, DataRequests requests) {
        this.jdbc = jdbc;
        this.requests = requests;
    }

    @Transactional
    public void verifyReady(UUID account, UUID requestId) {
        requests.requireReadyExport(account, requestId);
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public void writeSnapshot(UUID account, UUID requestId, OutputStream target) throws IOException {
        verifyReady(account, requestId);
        try (var archive = new ZipOutputStream(StreamUtils.nonClosing(target))) {
            for (var dataset : DATA) writeDataset(archive, account, dataset);
            query("SELECT f.id, f.content " + FILES, account, row -> writeFile(archive, row));
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    private void writeDataset(ZipOutputStream archive, UUID account, Dataset dataset) throws IOException {
        archive.putNextEntry(new ZipEntry(dataset.name() + ".json"));
        archive.write('[');
        boolean[] first = { true };
        query("SELECT to_jsonb(entry)::text FROM (" + dataset.sql() + ") entry", account, row -> {
            try {
                if (!first[0]) archive.write(',');
                archive.write(row.getString(1).getBytes(StandardCharsets.UTF_8));
                first[0] = false;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        });
        archive.write(']');
        archive.closeEntry();
    }

    private void writeFile(ZipOutputStream archive, ResultSet row) throws SQLException {
        try (var content = row.getBinaryStream("content")) {
            archive.putNextEntry(new ZipEntry("files/" + row.getObject("id", UUID.class) + ".bin"));
            content.transferTo(archive);
            archive.closeEntry();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private void query(String sql, UUID account, RowCallbackHandler reader) {
        jdbc.query(connection -> {
            var statement = connection.prepareStatement(sql);
            statement.setObject(1, account);
            statement.setFetchSize(1);
            return statement;
        }, reader);
    }

    private record Dataset(String name, String sql) {}
}

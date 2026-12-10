package com.oneul.shareroom.today.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.today.domain.PlannerChanges;
import com.oneul.shareroom.today.domain.PlannerDay.Event;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class PersonalEvents {
    private static final String SELECT = "SELECT id, title, starts_at, ends_at, memo, version FROM personal_events ";
    private final JdbcTemplate jdbc;
    private final WriteRequests writes;

    PersonalEvents(JdbcTemplate jdbc, WriteRequests writes) {
        this.jdbc = jdbc;
        this.writes = writes;
    }

    List<Event> list(UUID owner, Timestamp start, Timestamp end) {
        return jdbc.query(SELECT + "WHERE owner_id = ? AND starts_at < ? AND (starts_at >= ? OR ends_at > ?) ORDER BY starts_at, id",
                PersonalEvents::event, owner, end, start, start);
    }

    public Event get(UUID id, UUID owner) {
        return jdbc.query(SELECT + "WHERE id = ? AND owner_id = ?", PersonalEvents::event, id, owner)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreatedEvent create(UUID owner, UUID key, PlannerChanges.EventPlan plan) {
        UUID id = UUID.randomUUID();
        String request = plan.title().length() + ":" + plan.title() + "\n" + plan.startsAt() + "\n" + plan.endsAt()
                + "\n" + (plan.memo() == null ? "-" : ":" + plan.memo());
        var previous = writes.claimSingle(owner, "createPersonalEvent", key, request, id);
        if (previous.isPresent()) {
            return new CreatedEvent(get(previous.get(), owner), false);
        }
        jdbc.update("INSERT INTO personal_events (id, owner_id, title, starts_at, ends_at, memo) VALUES (?, ?, ?, ?, ?, ?)",
                id, owner, plan.title(), timestamp(plan.startsAt()), timestamp(plan.endsAt()), plan.memo());
        return new CreatedEvent(get(id, owner), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Event update(UUID id, UUID owner, PlannerChanges.EventUpdate request) {
        var plan = request.plan();
        int updated = jdbc.update("""
                UPDATE personal_events SET title = ?, starts_at = ?, ends_at = ?, memo = ?, version = version + 1
                WHERE id = ? AND owner_id = ? AND version = ?
                """, plan.title(), timestamp(plan.startsAt()), timestamp(plan.endsAt()), plan.memo(), id, owner, request.version());
        var event = get(id, owner);
        if (updated == 0) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        return event;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(UUID id, UUID owner, int version) {
        if (jdbc.update("DELETE FROM personal_events WHERE id = ? AND owner_id = ? AND version = ?", id, owner, version) == 0) {
            get(id, owner);
            throw new ApiFailure(VERSION_CONFLICT);
        }
    }

    static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Event event(ResultSet row, int index) throws SQLException {
        var end = row.getTimestamp("ends_at");
        return new Event(row.getObject("id", UUID.class), row.getString("title"), row.getTimestamp("starts_at").toInstant(),
                end == null ? null : end.toInstant(), row.getString("memo"), row.getInt("version"));
    }

    public record CreatedEvent(Event event, boolean created) {}
}

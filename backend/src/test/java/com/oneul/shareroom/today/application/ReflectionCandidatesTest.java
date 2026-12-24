package com.oneul.shareroom.today.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.entitlement.application.UsageMetrics;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.today.domain.PlannerDay.PersonalTask;
import com.oneul.shareroom.today.infrastructure.PlannerRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@Testcontainers
class ReflectionCandidatesTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    private static final LocalDate DAY = LocalDate.of(2028, 2, 29);
    private static final Clock MIDNIGHT = Clock.fixed(Instant.parse("2028-02-28T15:00:00Z"), ZoneOffset.UTC);
    private final UUID owner = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final SingleConnectionDataSource source = new SingleConnectionDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private TodayService today;
    private Reflections reflections;

    @BeforeEach
    void setup() {
        db.execute("""
                SET TIME ZONE 'UTC';
                CREATE TEMP TABLE accounts(id uuid PRIMARY KEY);
                CREATE TEMP TABLE personal_tasks(id uuid PRIMARY KEY, owner_id uuid, title text, planned_date date,
                    created_at timestamptz DEFAULT '2028-02-28 15:00Z', completed_at timestamptz, deleted_at timestamptz,
                    memo text DEFAULT 'memo', version integer DEFAULT 7, preparation_id uuid, due_at timestamptz);
                CREATE TEMP TABLE preparations(id uuid, team_id uuid, meeting_id uuid, due_kind text,
                    fixed_due_at timestamptz, revoked_at timestamptz);
                CREATE TEMP TABLE memberships(account_id uuid, team_id uuid, revoked_at timestamptz);
                CREATE TEMP TABLE visible_team_meetings(id uuid, team_id uuid, title text, starts_at timestamptz, status text);
                CREATE TEMP TABLE personal_events(id uuid, owner_id uuid, title text, starts_at timestamptz,
                    ends_at timestamptz, version integer, memo text);
                CREATE TEMP TABLE reflections(id uuid PRIMARY KEY, owner_id uuid, reflection_date date,
                    target_date date, note text, updated_at timestamptz, schedule_ids jsonb, UNIQUE(owner_id, reflection_date));
                CREATE TEMP TABLE reflection_moves(reflection_id uuid, task_id uuid, target_date date);
                """);
        db.update("INSERT INTO accounts VALUES (?), (?)", owner, other);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(JdbcTemplate.class, () -> db);
            context.register(PlannerRepository.class);
            context.refresh();
            var writes = mock(WriteRequests.class);
            today = new TodayService(context.getBean(PlannerRepository.class), mock(TeamService.class),
                    writes, MIDNIGHT, mock(UsageMetrics.class));
            reflections = new Reflections(db, MIDNIGHT, today, writes, new ObjectMapper());
        }
    }

    @AfterEach
    void close() {
        source.destroy();
    }

    @Test
    void sameOrderedOpenTasksAsDayAtSeoulBoundariesWithoutReadingTheAgenda() {
        task(5, owner, null, "2028-02-29 15:00Z"); // next midnight
        task(4, owner, null, "2028-02-29 14:59:59.999999Z");
        task(3, owner, null, "2028-02-28 14:59:59.999999Z");
        task(2, owner, null, "2028-02-28 15:00Z");
        task(1, owner, DAY, "2028-03-02 00:00Z");
        task(6, owner, DAY, null);
        task(7, owner, DAY, null);
        task(8, other, DAY, null);
        task(9, owner, null, null);
        db.update("UPDATE personal_tasks SET completed_at = now() WHERE id = ?", id(6));
        db.update("UPDATE personal_tasks SET deleted_at = now() WHERE id = ?", id(7));

        // A captured preparation inherits its visible meeting's time. Only a live membership exposes the source.
        task(10, owner, DAY.minusDays(1), null);
        db.update("UPDATE personal_tasks SET preparation_id = ?, created_at = '2028-02-28 14:00Z' WHERE id = ?", id(20), id(10));
        db.update("INSERT INTO memberships VALUES (?, ?, NULL)", owner, id(21));
        db.update("INSERT INTO visible_team_meetings VALUES (?, ?, 'meeting', '2028-02-28 15:00Z', 'SCHEDULED')", id(22), id(21));
        db.update("INSERT INTO preparations VALUES (?, ?, ?, 'MEETING', NULL, NULL)", id(20), id(21), id(22));

        var expected = today.day(owner, DAY).tasks().stream().filter(t -> t.completedAt() == null).toList();
        assertThat(expected).extracting(PersonalTask::id).containsExactly(id(10), id(1), id(2), id(4));
        db.execute("ALTER TABLE personal_events RENAME TO unused_events");
        var view = reflections.view(owner, DAY);
        assertThat(view.reflection()).isNull();
        assertThat(view.candidates()).isEqualTo(expected);
        assertThat(view.candidates().getFirst().capturedDate()).isEqualTo(DAY.minusDays(1));
        assertThat(view.candidates().getFirst().source().meetingId()).isEqualTo(id(22));
        assertThat(reflections.view(other, DAY).candidates()).extracting(PersonalTask::id).containsExactly(id(8));
        db.update("UPDATE memberships SET revoked_at = now() WHERE account_id = ?", owner);
        assertThat(reflections.view(owner, DAY).candidates()).extracting(PersonalTask::id)
                .containsExactly(id(1), id(2), id(4));
    }

    @Test
    void saveStillChecksScheduleOwnershipAndVersionAndHidesMovedTaskEvenWhenDueToday() {
        task(1, owner, DAY, "2028-02-28 15:00Z");
        task(2, other, DAY, null);
        db.update("INSERT INTO personal_events VALUES (?, ?, 'event', '2028-02-28 15:00Z', NULL, 1, NULL)", id(3), owner);
        db.update("INSERT INTO personal_events VALUES (?, ?, 'foreign', '2028-02-28 15:00Z', NULL, 1, NULL)", id(4), other);
        assertThatThrownBy(() -> save(1, 7, 4)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> save(2, 7, 3)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> save(1, 6, 3)).isInstanceOf(ApiFailure.class);
        assertThat(reflections.view(owner, DAY).reflection()).isNull();

        save(1, 7, 3);
        assertThat(today.day(owner, DAY).tasks()).extracting(PersonalTask::id).containsExactly(id(1));
        var view = reflections.view(owner, DAY);
        assertThat(view.candidates()).isEmpty();
        assertThat(view.reflection().movedTaskIds()).containsExactly(id(1));
        assertThat(view.reflection().scheduleIds()).containsExactly(id(3));
        assertThat(reflections.view(owner, DAY.plusDays(1)).candidates()).extracting(PersonalTask::id)
                .containsExactly(id(1));
    }

    private void task(int number, UUID account, LocalDate planned, String due) {
        db.update("""
                INSERT INTO personal_tasks(id, owner_id, title, planned_date, due_at)
                VALUES (?, ?, ?, ?, ?::timestamptz)
                """, id(number), account, "task-" + number, planned, due);
    }

    private void save(int task, int version, int event) {
        var plan = new Reflections.Plan("note", DAY.plusDays(1), List.of(new Reflections.Move(id(task), version)),
                List.of(id(event)));
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(status ->
                reflections.save(owner, DAY, UUID.randomUUID(), plan));
    }

    private static UUID id(int number) {
        return new UUID(0, number);
    }
}

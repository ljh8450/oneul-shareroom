package com.oneul.shareroom.today.application;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.account.application.AccountService.VerifiedToday;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.entitlement.application.UsageMetrics;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.today.domain.PlannerChanges;
import com.oneul.shareroom.today.domain.PlannerDay;
import com.oneul.shareroom.today.domain.PlannerDay.CalendarDay;
import com.oneul.shareroom.today.domain.PlannerDay.Dashboard;
import com.oneul.shareroom.today.domain.PlannerDay.PersonalTask;
import com.oneul.shareroom.today.domain.PlannerDay.Progress;
import com.oneul.shareroom.today.domain.PlannerDay.TaskList;
import com.oneul.shareroom.today.domain.PlannerDay.TaskState;
import com.oneul.shareroom.today.domain.PlannerDay.UnplannedPage;
import com.oneul.shareroom.today.infrastructure.PlannerRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class TodayService {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final PlannerRepository repository;
    private final TeamService teams;
    private final WriteRequests writes;
    private final Clock clock;
    private final UsageMetrics metrics;

    TodayService(PlannerRepository repository, TeamService teams, WriteRequests writes, Clock clock,
            UsageMetrics metrics) {
        this.repository = repository;
        this.teams = teams;
        this.writes = writes;
        this.clock = clock;
        this.metrics = metrics;
    }

    public PlannerDay get(UUID ownerId, boolean pagedUnplanned) {
        return readDay(ownerId, LocalDate.ofInstant(clock.instant(), SEOUL), true, pagedUnplanned);
    }

    public Optional<VerifiedToday> entry(UUID ownerId) {
        var date = LocalDate.ofInstant(clock.instant(), SEOUL);
        return repository.entry(ownerId, date)
                .map(row -> new VerifiedToday(ownerId, row.profile(), assemble(date, row.day())));
    }

    public PlannerDay day(UUID ownerId, LocalDate date) {
        return readDay(ownerId, date, false, true);
    }

    public PlannerDay day(UUID ownerId, LocalDate date, boolean pagedUnplanned) {
        return readDay(ownerId, date, false, pagedUnplanned);
    }

    PreparedRead<List<PersonalTask>> openRead(UUID owner, LocalDate date) {
        return repository.openRead(owner, date);
    }

    List<PersonalTask> openPlannedTasks(UUID ownerId, LocalDate date) {
        return repository.openPlannedTasks(ownerId, date);
    }

    @Transactional(readOnly = true)
    public List<CalendarDay> month(UUID ownerId, LocalDate firstDay) {
        return repository.month(ownerId, firstDay);
    }

    public Dashboard dashboard(UUID ownerId, String period, LocalDate date) {
        LocalDate start = switch (period) {
            case "week" -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            case "month" -> date.withDayOfMonth(1);
            default -> throw new ApiFailure(VALIDATION_FAILED);
        };
        LocalDate end = period.equals("week") ? start.plusDays(6) : start.with(TemporalAdjusters.lastDayOfMonth());
        if (start.getYear() < 1 || end.getYear() > 9999) throw new ApiFailure(VALIDATION_FAILED);
        return new Dashboard(ownerId, period, start, end, repository.dashboard(ownerId, start, end, clock.instant()));
    }

    private PlannerDay readDay(UUID ownerId, LocalDate date, boolean includeOpenPreparations, boolean pagedUnplanned) {
        return assemble(date, repository.dayRows(ownerId, date, includeOpenPreparations, pagedUnplanned));
    }

    private static PlannerDay assemble(LocalDate date, PlannerRepository.DayRows day) {
        var planned = day.tasks().stream().filter(task -> date.equals(task.plannedDate())
                || (task.dueAt() != null && date.equals(LocalDate.ofInstant(task.dueAt(), SEOUL)))).toList();
        return new PlannerDay(date, SEOUL.getId(), day.meetings(), day.tasks(), day.events(), day.unplanned().items(),
                new Progress(planned.size(), planned.stream().filter(task -> task.completedAt() != null).count()),
                day.unplanned().nextCursor());
    }

    @Transactional(readOnly = true)
    public UnplannedPage unplannedPage(UUID owner, String cursor) {
        return repository.unplannedPage(owner, cursor);
    }

    // The cursor and all rows come from the same statement, including the extra row.
    public TaskList listTasks(UUID ownerId, UUID cursor, int limit, TaskState state) {
        return repository.listTasks(ownerId, cursor, limit, state);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CapturedTask createTask(UUID ownerId, UUID key, PlannerChanges.TaskPlan plan) {
        UUID id = UUID.randomUUID();
        // Length-prefix the free-text fields so distinct writes cannot share a fingerprint.
        String request = plan.title().length() + ":" + plan.title() + "\n" + plan.plannedDate() + "\n" + plan.dueAt()
                + "\n" + (plan.memo() == null ? "-" : ":" + plan.memo());
        var previous = writes.claimSingle(ownerId, "createManualTask", key, request, id);
        if (previous.isPresent()) {
            return new CapturedTask(getTask(previous.get(), ownerId), false);
        }
        repository.insertTask(id, ownerId, plan, clock.instant());
        return new CapturedTask(getTask(id, ownerId), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID createFeedbackTask(UUID ownerId, UUID key, String title, String memo) {
        var plan = new PlannerChanges.TaskPlan(title, LocalDate.ofInstant(clock.instant(), SEOUL), null, memo);
        return createTask(ownerId, key, plan).task().id();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PersonalTask updateManualTask(UUID id, UUID ownerId, PlannerChanges.TaskUpdate request) {
        int updated = repository.updateManualTask(id, ownerId, request, clock.instant());
        return checkedManualTask(id, ownerId, updated);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteManualTask(UUID id, UUID ownerId, int version) {
        int updated = repository.deleteManualTask(id, ownerId, version, clock.instant());
        if (updated == 0) {
            checkedManualTask(id, ownerId, updated);
        }
    }

    private PersonalTask checkedManualTask(UUID id, UUID ownerId, int updated) {
        var task = getTask(id, ownerId);
        if (task.capturedDate() != null) {
            throw new ApiFailure(NOT_FOUND);
        }
        if (updated == 0) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        return task;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CapturedTask capture(UUID teamId, UUID meetingId, UUID preparationId, UUID ownerId) {
        UUID membershipId = teams.lockForMember(teamId, ownerId);
        var preparation = repository.preparation(teamId, meetingId, preparationId);
        if (preparation.assigneeMembershipId() != null && !membershipId.equals(preparation.assigneeMembershipId())) {
            throw new ApiFailure(FORBIDDEN);
        }

        boolean created = false;
        if (preparation.meetingOpen()) {
            created = repository.insertCapturedTask(ownerId, preparationId, preparation.title(), clock.instant());
        }
        var task = repository.capturedTask(ownerId, preparationId).orElseThrow(
                () -> new ApiFailure(INVALID_MEETING_STATE, "마무리되거나 취소된 회차의 준비는 새로 담을 수 없어요."));
        if (created) metrics.captured(teamId, task.id());
        return new CapturedTask(task, created);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PersonalTask update(UUID taskId, UUID ownerId, PlannerChanges.TaskPatch request) {
        int updated = repository.updateTask(taskId, ownerId, request, clock.instant().truncatedTo(ChronoUnit.MICROS));

        var task = getTask(taskId, ownerId);
        if (updated == 0) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        return task;
    }

    public PersonalTask getTask(UUID taskId, UUID ownerId) {
        return repository.getTask(taskId, ownerId);
    }

    public record CapturedTask(PersonalTask task, boolean created) {
    }
}

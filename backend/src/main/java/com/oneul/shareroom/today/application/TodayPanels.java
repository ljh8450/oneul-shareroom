package com.oneul.shareroom.today.application;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.ai.application.AiJobs;
import com.oneul.shareroom.meeting.application.FileAssets;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.live.application.PresentationStages;
import com.oneul.shareroom.notice.application.Notices;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class TodayPanels {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final TodayService today;
    private final Notices notices;
    private final PresentationStages stages;
    private final Routines routines;
    private final Reflections reflections;
    private final AiPlannerEdits planner;
    private final AiJobs jobs;
    private final FileAssets files;

    public TodayPanels(Notices notices, PresentationStages stages, Routines routines, Reflections reflections,
            AiPlannerEdits planner, AiJobs jobs, FileAssets files, TodayService today, JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.snapshot = new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
        this.today = today;
        this.notices = notices;
        this.stages = stages;
        this.routines = routines;
        this.reflections = reflections;
        this.planner = planner;
        this.jobs = jobs;
        this.files = files;
    }

    // One connection and one snapshot per opening. Each feature still owns its visibility and paging rules.
    public Snapshot load(UUID viewer, LocalDate date) {
        // SET TRANSACTION must be the first statement of a fresh transaction.
        // Never change an enclosing caller's isolation or borrow a second pool slot.
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("Panel read requires its own transaction");
        }
        var badge = notices.unreadRead(viewer);
        var live = stages.todayRead(viewer);
        var routine = routines.dayRead(viewer, date);
        var saved = reflections.savedRead(viewer, date);
        var tasks = today.openRead(viewer, date);
        var week = reflections.weekRead(viewer, date);
        var targets = planner.candidateRead(viewer, date);
        var recent = jobs.personalRead(viewer);
        var first = files.firstPrivateRead(viewer, 20);
        snapshot.executeWithoutResult(status -> {
            if (!status.isNewTransaction()) throw new IllegalStateException("Joined another transaction");
            PreparedRead.snapshot(jdbc, badge, live, routine, saved, tasks, week, targets, recent, first);
        });
        return new Snapshot(viewer, date, badge.result(), live.result(), routine.result(),
                reflections.view(saved.result(), tasks.result()), week.result(), targets.result(),
                recent.result(), first.result());
    }

    public record Snapshot(UUID viewer, LocalDate date, Notices.UnreadCount badge, PresentationStages.LiveStages stages,
            Routines.DayWithTemplates routine, Reflections.View reflection, Reflections.Week week,
            List<Map<String, Object>> targets, List<Map<String, Object>> jobs, CatalogPage<AttachmentUpload.Info> files) {}
}

package com.oneul.shareroom.notice.application;

import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.team.application.TeamService;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

@Service
public class TeamNoticeSettings {
    public enum Scope {
        ALL,
        LEADER,
        MEMBER
    }

    public record Choices(
            boolean sendScheduleChanges,
            boolean includeRolePreparationInReminder,
            boolean notifyAssigneesAfterCloseout) {}

    public record Policy(
            boolean sendScheduleChanges,
            boolean includeRolePreparationInReminder,
            boolean notifyAssigneesAfterCloseout,
            Scope scope) {}

    public record MySettings(Policy policy, Choices preferences) {}

    private static final Choices OFF = new Choices(false, false, false);
    private static final Policy DEFAULT = new Policy(false, false, false, Scope.ALL);

    private final JdbcTemplate jdbc;
    private final TeamService teams;

    TeamNoticeSettings(JdbcTemplate jdbc, TeamService teams) {
        this.jdbc = jdbc;
        this.teams = teams;
    }

    private Policy policy(UUID team) {
        return jdbc
                .query(
                        """
                        SELECT schedule_since IS NOT NULL,role_since IS NOT NULL,assignment_since IS NOT NULL,scope
                        FROM team_notice_policies WHERE team_id=?
                        """,
                        (r, n) ->
                                new Policy(
                                        r.getBoolean(1),
                                        r.getBoolean(2),
                                        r.getBoolean(3),
                                        Scope.valueOf(r.getString(4))),
                        team)
                .stream()
                .findFirst()
                .orElse(DEFAULT);
    }

    public Policy forLeader(UUID team, UUID actor) {
        if (!teams.isLeader(team, actor)) throw new ApiFailure(FORBIDDEN);
        return policy(team);
    }

    @Transactional(
            readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public MySettings mine(UUID team, UUID actor) {
        UUID member = teams.requireMember(team, actor);
        var choices =
                jdbc
                        .query(
                                """
                                SELECT schedule_since IS NOT NULL,role_since IS NOT NULL,assignment_since IS NOT NULL
                                FROM team_notice_choices WHERE membership_id=?
                                """,
                                (r, n) ->
                                        new Choices(
                                                r.getBoolean(1), r.getBoolean(2), r.getBoolean(3)),
                                member)
                        .stream()
                        .findFirst()
                        .orElse(OFF);
        return new MySettings(policy(team), choices);
    }

    private static Choices choices(JsonNode body) {
        var schedule = body.path("sendScheduleChanges");
        var role = body.path("includeRolePreparationInReminder");
        var assignment = body.path("notifyAssigneesAfterCloseout");
        if (!schedule.isBoolean() || !role.isBoolean() || !assignment.isBoolean())
            throw new ApiFailure(VALIDATION_FAILED);
        return new Choices(schedule.asBoolean(), role.asBoolean(), assignment.asBoolean());
    }

    @Transactional
    public Policy setPolicy(UUID team, UUID actor, JsonNode body) {
        teams.lockForLeader(team, actor);
        Choices c = choices(body);
        Scope scope =
                body.has("scope")
                        ? com.oneul.shareroom.api.ApiRequest.enumValue(
                                Scope.class, body.path("scope").asString(""))
                        : policy(team).scope();
        if (body.size() != (body.has("scope") ? 4 : 3)) throw new ApiFailure(VALIDATION_FAILED);
        jdbc.update(
                """
                INSERT INTO team_notice_policies AS p (team_id,scope,schedule_since,role_since,assignment_since)
                VALUES(?,?,CASE WHEN ? THEN nextval('team_notice_generation') END,
                    CASE WHEN ? THEN nextval('team_notice_generation') END,CASE WHEN ? THEN nextval('team_notice_generation') END)
                ON CONFLICT(team_id) DO UPDATE SET scope=excluded.scope,
                    schedule_since=CASE WHEN excluded.schedule_since IS NOT NULL AND p.scope=excluded.scope
                        THEN coalesce(p.schedule_since,excluded.schedule_since) ELSE excluded.schedule_since END,
                    role_since=CASE WHEN excluded.role_since IS NOT NULL AND p.scope=excluded.scope
                        THEN coalesce(p.role_since,excluded.role_since) ELSE excluded.role_since END,
                    assignment_since=CASE WHEN excluded.assignment_since IS NOT NULL AND p.scope=excluded.scope
                        THEN coalesce(p.assignment_since,excluded.assignment_since) ELSE excluded.assignment_since END
                """,
                team,
                scope.name(),
                c.sendScheduleChanges(),
                c.includeRolePreparationInReminder(),
                c.notifyAssigneesAfterCloseout());
        return policy(team);
    }

    @Transactional
    public MySettings setMine(UUID team, UUID actor, JsonNode body) {
        UUID member = teams.lockForMember(team, actor);
        Choices c = choices(body);
        if (body.size() != 3) throw new ApiFailure(VALIDATION_FAILED);
        jdbc.update(
                """
                INSERT INTO team_notice_choices AS c (membership_id,schedule_since,role_since,assignment_since)
                VALUES(?,CASE WHEN ? THEN nextval('team_notice_generation') END,
                    CASE WHEN ? THEN nextval('team_notice_generation') END,CASE WHEN ? THEN nextval('team_notice_generation') END)
                ON CONFLICT(membership_id) DO UPDATE SET
                    schedule_since=CASE WHEN excluded.schedule_since IS NOT NULL THEN coalesce(c.schedule_since,excluded.schedule_since) END,
                    role_since=CASE WHEN excluded.role_since IS NOT NULL THEN coalesce(c.role_since,excluded.role_since) END,
                    assignment_since=CASE WHEN excluded.assignment_since IS NOT NULL THEN coalesce(c.assignment_since,excluded.assignment_since) END
                """,
                member,
                c.sendScheduleChanges(),
                c.includeRolePreparationInReminder(),
                c.notifyAssigneesAfterCloseout());
        return mine(team, actor);
    }
}

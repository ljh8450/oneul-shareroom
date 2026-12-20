package com.oneul.shareroom.team.web;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/teams/{teamId}/board")
class BoardController {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Duration CHEER_HISTORY = Duration.ofDays(30);
    private final JdbcTemplate db;
    private final TeamService teams;
    private final WriteRequests writes;
    private final Clock clock;

    BoardController(JdbcTemplate db, TeamService teams, WriteRequests writes, Clock clock) {
        this.db = db;
        this.teams = teams;
        this.writes = writes;
        this.clock = clock;
    }

    @GetMapping
    @Transactional
    public ResponseEntity<?> board(@PathVariable String teamId, @AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String cheerId) {
        UUID team = parseUuid(teamId);
        UUID me = teams.lockForMember(team, accountId(user));
        UUID linkedId = optionalUuid(cheerId);
        Instant now = clock.instant();
        LocalDate today = now.atZone(SEOUL).toLocalDate();
        Timestamp start = Timestamp.from(today.with(DayOfWeek.MONDAY).atStartOfDay(SEOUL).toInstant());
        var goals = db.queryForList("""
                SELECT id,title,notes,owner_id AS owner,due_date::text AS due,state,version,
                       state='DONE' AND updated_at>=? AS achieved
                FROM team_goals WHERE team_id=? ORDER BY state='DONE',due_date,updated_at DESC
                """, start, team);
        var links = db.queryForList("""
                SELECT t.id,t.name,l.accepted,l.recipient=? AS incoming FROM cheer_links l
                JOIN teams t ON t.id=CASE WHEN l.sender=? THEN l.recipient ELSE l.sender END
                WHERE (l.sender=? OR l.recipient=?) AND (l.accepted OR EXISTS
                  (SELECT 1 FROM memberships WHERE id=? AND role='LEADER'))
                ORDER BY t.name
                """, team,team,team,team,me);
        var cheers = receivedCheers(me, start, null);
        var linked = linkedId == null ? null :
                receivedCheers(me, Timestamp.from(now.minus(CHEER_HISTORY)), linkedId).stream().findFirst().orElse(null);
        return ResponseEntity.ok().header("Cache-Control",PRIVATE_NO_STORE).body(
                new Board(goals, links, cheers, sentCheers(me, start), linked, today));
    }

    private record Board(List<Map<String, Object>> goals, List<Map<String, Object>> links, List<Cheer> cheers,
                         List<Cheer> sentCheers, Cheer linkedCheer, LocalDate today) {}

    private record Cheer(UUID id, UUID author, String partner, UUID target, String phrase, LocalDate day,
                         Instant sentAt, long reactionCount, boolean reacted, boolean canReact) {}

    private List<Cheer> receivedCheers(UUID me, Timestamp since, UUID linkedId) {
        // The weekly board is team-wide. Older notification links are personal to this membership.
        return db.query("""
                SELECT c.id, CASE WHEN c.sender=c.recipient THEN c.author END AS author,
                       CASE WHEN c.sender<>c.recipient THEN t.name END AS partner,
                       c.target, c.phrase, c.sent_day, c.sent_at,
                       (SELECT count(*) FROM team_cheer_reactions r WHERE r.cheer_id=c.id) AS reaction_count,
                       EXISTS (SELECT 1 FROM team_cheer_reactions r
                               WHERE r.cheer_id=c.id AND r.membership_id=viewer.id) AS reacted,
                       sender.account_id<>viewer.account_id AS can_react
                FROM memberships viewer JOIN team_cheers c ON c.recipient=viewer.team_id
                JOIN memberships sender ON sender.id=c.author JOIN teams t ON t.id=c.sender
                WHERE viewer.id=? AND ((?::uuid IS NULL AND c.sent_at>=?) OR
                      (c.id=? AND c.sent_at>? AND c.sent_at>=viewer.joined_at
                       AND (c.target IS NULL OR c.target=viewer.id) AND sender.account_id<>viewer.account_id))
                ORDER BY c.sent_at DESC,c.id DESC
                """, BoardController::readCheer, me, linkedId, since, linkedId, since);
    }

    private List<Cheer> sentCheers(UUID me, Timestamp start) {
        return db.query("""
                SELECT c.id, NULL::uuid AS author, t.name AS partner, c.target, c.phrase, c.sent_day, c.sent_at,
                       (SELECT count(*) FROM team_cheer_reactions r WHERE r.cheer_id=c.id) AS reaction_count,
                       false AS reacted, false AS can_react
                FROM team_cheers c JOIN memberships sender ON sender.id=c.author
                JOIN teams t ON t.id=c.recipient
                JOIN cheer_links l ON l.accepted AND ((l.sender=c.sender AND l.recipient=c.recipient)
                                                  OR (l.sender=c.recipient AND l.recipient=c.sender))
                WHERE c.author=? AND sender.role='LEADER' AND c.sender<>c.recipient AND c.sent_at>=?
                ORDER BY c.sent_at DESC,c.id DESC
                """, BoardController::readCheer, me, start);
    }

    private static Cheer readCheer(ResultSet rs, int row) throws SQLException {
        return new Cheer(rs.getObject("id", UUID.class), rs.getObject("author", UUID.class), rs.getString("partner"),
                rs.getObject("target", UUID.class), rs.getString("phrase"), rs.getObject("sent_day", LocalDate.class),
                rs.getTimestamp("sent_at").toInstant(), rs.getLong("reaction_count"),
                rs.getBoolean("reacted"), rs.getBoolean("can_react"));
    }

    @PostMapping
    @Transactional
    public ResponseEntity<Void> change(@PathVariable String teamId, @AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        UUID team = parseUuid(teamId);
        UUID actor = accountId(user);
        UUID me = teams.lockForMember(team,actor);
        UUID id = UUID.randomUUID();
        if (writes.claimSingle(actor,"changeTeamBoard",parseUuid(key),team+"/"+body,id).isPresent())
            return ResponseEntity.noContent().build();
        String action = stringValue(body.path("action"));
        if (action.equals("goal")) {
            save(team,id,body);
        } else if (action.equals("cheer")) {
            UUID target = member(team,body,"target");
            if (me.equals(target)) throw new ApiFailure(VALIDATION_FAILED);
            cheer(id,team,me,team,target,body);
        } else if (action.equals("react")) {
            react(team, me, actor, body);
        } else {
            teams.lockForLeader(team,actor);
            UUID other = parseUuid(stringValue(body.path("partner")));
            if (team.equals(other)) throw new ApiFailure(VALIDATION_FAILED);
            switch (action) {
                case "request" -> changed(db.update("""
                        INSERT INTO cheer_links(sender,recipient) SELECT ?,id FROM teams WHERE id=?
                        ON CONFLICT DO NOTHING
                        """,team,other));
                case "accept" -> changed(db.update("""
                        UPDATE cheer_links SET accepted=true WHERE sender=? AND recipient=? AND NOT accepted
                        """,other,team));
                case "unlink" -> changed(db.update("""
                        DELETE FROM cheer_links WHERE (sender=? AND recipient=?) OR (sender=? AND recipient=?)
                        """,team,other,other,team));
                case "send" -> {
                    if (db.queryForList("""
                            SELECT sender FROM cheer_links WHERE accepted AND
                              ((sender=? AND recipient=?) OR (sender=? AND recipient=?)) FOR UPDATE
                            """,team,other,other,team).isEmpty()) throw new ApiFailure(FORBIDDEN);
                    cheer(id,team,me,other,null,body);
                }
                default -> throw new ApiFailure(VALIDATION_FAILED);
            }
        }
        return ResponseEntity.noContent().build();
    }

    private void react(UUID team, UUID me, UUID actor, JsonNode body) {
        requireObjectSize(body, 3);
        UUID cheerId = parseUuid(stringValue(body.path("cheerId")));
        var reacted = body.path("reacted");
        if (!reacted.isBoolean()) throw new ApiFailure(VALIDATION_FAILED);
        var authors = db.queryForList("""
                SELECT sender.account_id FROM team_cheers c JOIN memberships sender ON sender.id=c.author
                WHERE c.id=? AND c.recipient=? AND c.sent_at>?
                """, UUID.class, cheerId, team, Timestamp.from(clock.instant().minus(CHEER_HISTORY)));
        if (authors.isEmpty()) throw new ApiFailure(NOT_FOUND);
        if (authors.getFirst().equals(actor)) throw new ApiFailure(FORBIDDEN);
        if (reacted.asBoolean()) {
            db.update("""
                    INSERT INTO team_cheer_reactions(cheer_id, recipient, membership_id) VALUES(?,?,?)
                    ON CONFLICT DO NOTHING
                    """, cheerId, team, me);
        } else {
            db.update("DELETE FROM team_cheer_reactions WHERE cheer_id=? AND membership_id=?", cheerId, me);
        }
    }

    private void cheer(UUID id, UUID team, UUID me, UUID recipient, UUID target, JsonNode body) {
        String phrase = stringValue(body.path("phrase"));
        if (!Set.of("응원해요","달성을 축하해요").contains(phrase)) throw new ApiFailure(VALIDATION_FAILED);
        var now = clock.instant();
        // lockForMember already serializes board writes for the sending team.
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM team_cheers WHERE author=? AND recipient=?
                    AND target IS NOT DISTINCT FROM ? AND sent_at > ?)
                """, Boolean.class, me, recipient, target, Timestamp.from(now.minusSeconds(3))))) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        changed(db.update("""
                INSERT INTO team_cheers(id,sender,author,recipient,target,phrase,sent_at,sent_day)
                VALUES (?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """,id,team,me,recipient,target,phrase,Timestamp.from(now),now.atZone(SEOUL).toLocalDate()));
    }

    private void save(UUID team, UUID id, JsonNode body) {
        String title = requiredText(stringValue(body.path("title")),120);
        String notes = boundedText(stringValue(body.path("notes")),2000);
        String state = stringValue(body.path("state"));
        String date = stringValue(body.path("due"));
        if (!Set.of("TODO","DOING","DONE").contains(state)) throw new ApiFailure(VALIDATION_FAILED);
        LocalDate due;
        try {
            due = date.isEmpty() ? null : LocalDate.parse(date);
            if (due != null && (due.getYear()<1 || due.getYear()>9999)) throw new ApiFailure(VALIDATION_FAILED);
        } catch (DateTimeException e) { throw new ApiFailure(VALIDATION_FAILED); }
        UUID owner = member(team,body,"owner");
        Timestamp now = Timestamp.from(clock.instant());
        if (body.path("id").isNull()) {
            db.update("""
                    INSERT INTO team_goals(id,team_id,title,notes,state,due_date,owner_id,updated_at)
                    VALUES (?,?,?,?,?,?,?,?)
                    """,id,team,title,notes,state,due,owner,now);
        } else {
            if (!body.path("version").isIntegralNumber() || !body.path("version").canConvertToInt())
                throw new ApiFailure(VALIDATION_FAILED);
            changed(db.update("""
                    UPDATE team_goals SET title=?,notes=?,state=?,due_date=?,owner_id=?,version=version+1,
                        updated_at=CASE WHEN state='DONE' AND ?='DONE' THEN updated_at ELSE ? END
                    WHERE team_id=? AND id=? AND version=?
                    """,title,notes,state,due,owner,state,now,team,parseUuid(stringValue(body.path("id"))),
                    body.path("version").asInt(0)));
        }
    }

    private UUID member(UUID team,JsonNode body,String field) {
        UUID id = parseUuid(stringValue(body.path(field)));
        if (db.queryForList("SELECT id FROM memberships WHERE team_id=? AND id=? AND revoked_at IS NULL",
                team,id).isEmpty()) throw new ApiFailure(NOT_FOUND);
        return id;
    }

    private static void changed(int rows) {
        if (rows!=1) throw new ApiFailure(VERSION_CONFLICT);
    }
}

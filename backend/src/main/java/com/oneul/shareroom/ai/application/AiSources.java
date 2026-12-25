package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.domain.AiValues;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.entitlement.application.TeamEntitlements;
import com.oneul.shareroom.team.application.TeamService;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;

import java.util.*;

@Service
public class AiSources {
    static final String POLICY = "meeting-audio-v1";
    private final JdbcTemplate db;
    private final TeamService teams;
    private final TeamEntitlements access;

    AiSources(JdbcTemplate db, TeamService teams, TeamEntitlements access) {
        this.db = db;
        this.teams = teams;
        this.access = access;
    }

    UUID member(UUID team, UUID meeting, UUID actor) {
        UUID member = teams.lockForMember(team, actor);
        access.requireMeeting(team, meeting);
        return member;
    }

    public record Consent(
            boolean allowed,
            boolean ready,
            String policyVersion,
            String epoch,
            java.time.Instant updatedAt) {
        // Compare every field used by the display, even if the epoch alone still matches.
        public boolean sameView(String previous) {
            return previous != null && (policyVersion + ":" + epoch + ":" + allowed + ":" + ready).equals(previous);
        }
    }

    // Only SQL expressions from this class are interpolated, never request values.
    private static final String CONSENT_QUERY = """
            SELECT coalesce(bool_or(c.allowed) FILTER(WHERE m.id=%1$s),false),bool_and(coalesce(c.allowed,false)),
                md5(coalesce((SELECT epoch::text FROM ai_team_roster_epochs WHERE team_id=%2$s),'0') || ':' || string_agg(m.id::text || ':' || coalesce(c.updated_at::text,'-'),',' ORDER BY m.id)),
                max(c.updated_at) FILTER(WHERE m.id=%1$s)
            FROM memberships m LEFT JOIN recording_consents c ON c.membership_id=m.id AND c.meeting_id=%3$s AND c.policy_version=?
            WHERE m.team_id=%2$s AND m.revoked_at IS NULL
            """;
    private static final String LOCKED_CONSENT = CONSENT_QUERY.formatted("?", "?", "?");
    private static final String RECORDER_TICK = CONSENT_QUERY.formatted("(SELECT id FROM viewer)", "?", "?");
    private static final String DISPLAY = CONSENT_QUERY.formatted("(SELECT id FROM viewer)",
            "(SELECT team_id FROM viewer)", "(SELECT meeting_id FROM viewer)");
    private static final RowMapper<Consent> CONSENT_ROW = (r, n) -> new Consent(
            r.getBoolean(1), r.getBoolean(2), POLICY, r.getString(3),
            r.getTimestamp(4) == null ? null : r.getTimestamp(4).toInstant());

    // Status reads use one statement snapshot. Writes and submissions keep their locks.
    public Consent consentStatus(UUID team, UUID meeting, UUID actor) {
        return readStatus(team, meeting, actor, false);
    }

    public Consent recorderStatus(UUID team, UUID meeting, UUID actor) {
        return readStatus(team, meeting, actor, true);
    }

    private Consent readStatus(UUID team, UUID meeting, UUID actor, boolean leader) {
        return db.query("""
                WITH viewer AS (
                    SELECT m.id, m.team_id, v.id AS meeting_id FROM memberships m
                    JOIN visible_team_meetings v ON v.team_id=m.team_id AND v.id=?
                    WHERE m.team_id=? AND m.account_id=? AND m.revoked_at IS NULL %s
                )
                """.formatted(leader ? "AND m.role='LEADER'" : "")
                + DISPLAY + " HAVING EXISTS (SELECT 1 FROM viewer)",
                CONSENT_ROW, meeting, team, actor, POLICY)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public record Recorder(UUID actor, UUID team, UUID meeting, UUID membership, java.time.Instant joined) {}

    public Recorder recorder(UUID team, UUID meeting, UUID actor) {
        return db.query("""
                SELECT m.id, m.joined_at FROM memberships m
                JOIN visible_team_meetings v ON v.team_id=m.team_id AND v.id=?
                WHERE m.team_id=? AND m.account_id=? AND m.revoked_at IS NULL AND m.role='LEADER'
                """, (r,i) -> new Recorder(actor, team, meeting, r.getObject(1, UUID.class),
                        r.getTimestamp(2).toInstant()), meeting, team, actor)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    // Check the same consent epoch as the HTTP reads, including changes by other
    // processes. Only a boolean leaves the DB. An upgrade never authorizes a tick.
    public boolean stillRecording(Recorder viewer, String session, String epoch) {
        return Boolean.TRUE.equals(db.queryForObject("""
                WITH viewer AS (
                    SELECT m.id FROM memberships m
                    JOIN visible_team_meetings v ON v.team_id=m.team_id AND v.id=?
                    JOIN accounts a ON a.id=m.account_id AND a.deleted_at IS NULL
                    JOIN spring_session s ON s.session_id=? AND s.principal_name=a.id::text
                         AND s.expiry_time>? AND NOT s.push_logout_started
                    WHERE m.id=? AND m.team_id=? AND m.account_id=? AND m.joined_at=?
                      AND m.revoked_at IS NULL AND m.role='LEADER'
                      AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id=a.id)
                      AND EXISTS (SELECT 1 FROM spring_session_attributes auth
                          WHERE auth.session_primary_id=s.primary_id AND auth.attribute_name='SPRING_SECURITY_CONTEXT')
                ), state(allowed,ready,revision,updated) AS (
                """ + RECORDER_TICK + """
                )
                SELECT allowed AND ready AND revision=? FROM state
                """, Boolean.class, viewer.meeting(), session, System.currentTimeMillis(), viewer.membership(),
                viewer.team(), viewer.actor(), java.sql.Timestamp.from(viewer.joined()), viewer.team(),
                viewer.meeting(), POLICY, viewer.team(), epoch));
    }

    @Transactional
    public Consent consent(UUID team, UUID meeting, UUID actor, JsonNode write) {
        UUID member = member(team, meeting, actor);
        if (write != null) {
            if (!write.path("allowed").isBoolean()
                    || !POLICY.equals(write.path("policyVersion").asString("")))
                throw new ApiFailure(VALIDATION_FAILED);
            db.update(
                    """
                    INSERT INTO recording_consents(meeting_id,membership_id,allowed,policy_version) VALUES(?,?,?,?)
                    ON CONFLICT(meeting_id,membership_id) DO UPDATE SET allowed=excluded.allowed,updated_at=clock_timestamp(),policy_version=excluded.policy_version
                    WHERE recording_consents.allowed<>excluded.allowed OR recording_consents.policy_version<>excluded.policy_version
                    """,
                    meeting,
                    member,
                    write.path("allowed").asBoolean(),
                    POLICY);
        }
        return db.queryForObject(LOCKED_CONSENT, CONSENT_ROW, member, team, member, meeting, POLICY, team);
    }

    List<Map<String, Object>> resolve(
            UUID actor, UUID team, UUID meeting, JsonNode input, boolean includeContents) {
        return resolve(actor,team,meeting,input,includeContents,false);
    }

    List<Map<String, Object>> submitted(UUID actor, UUID team, UUID meeting, JsonNode input) {
        return resolve(actor,team,meeting,input,false,true);
    }

    private List<Map<String, Object>> resolve(UUID actor, UUID team, UUID meeting, JsonNode input,
            boolean includeContents, boolean validateText) {
        var sources = new ArrayList<Map<String, Object>>();
        var materials = AiValues.ids(input, "sourceMaterialIds", 30);
        if (!materials.isEmpty())
            appendSelected(sources, materials, db.queryForList(
                    "SELECT id,title,url FROM visible_team_materials WHERE id=ANY(?) AND team_id=?",
                    new SqlArrayValue("uuid", materials.toArray()), team));
        UUID publication = AiValues.id(input, "previousDecisionId");
        if (publication != null)
            sources.add(
                    one(
                            db.queryForList(
                                    """
                                    SELECT p.id,p.content->>'title' AS title,b->>'body' AS body
                                    FROM meetings current JOIN visible_team_meetings prior ON prior.id=current.previous_meeting_id
                                    JOIN minutes_publications p ON p.meeting_id=prior.id AND p.team_id=current.team_id
                                    CROSS JOIN LATERAL jsonb_array_elements(p.content->'blocks') b
                                    WHERE current.id=? AND current.team_id=? AND p.id=? AND b->>'title'='결정'
                                    """,
                                    meeting,
                                    team,
                                    publication)));
        var feedback = AiValues.ids(input, "feedbackIds", 100);
        if (!feedback.isEmpty())
            appendSelected(sources, feedback, db.queryForList(
                    "SELECT id,body,version FROM meeting_feedback WHERE id=ANY(?) AND team_id=? AND meeting_id=?",
                    new SqlArrayValue("uuid", feedback.toArray()), team, meeting));
        long totalBytes = 0;
        for (UUID id : AiValues.ids(input, "assetIds", 12)) {
            String scope =
                    team == null
                            ? " FROM file_assets WHERE revoked_at IS NULL AND team_id IS NULL AND owner_id=?"
                            : " FROM visible_team_files WHERE team_id=?";
            var row =
                    one(
                            db.queryForList(
                                    "SELECT id,name,content_type,size"
                                            + (includeContents ? ",content"
                                                : validateText ? ",CASE WHEN content_type='text/plain' AND size<=48000 THEN content END AS content" : "")
                                            + scope
                                            + " AND id=?",
                                    team == null ? actor : team,
                                    id));
            totalBytes += ((Number) row.get("size")).longValue();
            if (totalBytes > 10485760) throw new ApiFailure(FILE_TOO_LARGE);
            if (validateText && "text/plain".equals(row.get("content_type")) && row.get("content") == null)
                throw new ApiFailure(VALIDATION_FAILED);
            byte[] bytes = (byte[]) row.remove("content");
            if (includeContents || bytes != null) {
                switch (row.get("content_type").toString()) {
                    case "text/plain" -> {
                        String text = attachmentText(bytes);
                        if (includeContents) row.put("text", text);
                    }
                    case "image/png", "image/jpeg" ->
                            row.put(
                                    "image",
                                    "data:"
                                            + row.get("content_type")
                                            + ";base64,"
                                            + Base64.getEncoder().encodeToString(bytes));
                    default -> throw new ApiFailure(FILE_TYPE_UNSUPPORTED);
                }
            }
            sources.add(row);
        }
        return sources;
    }

    // PostgreSQL may return ANY matches in any order. The snapshot and the provider
    // both need exactly one visible row per ID, in the user's selection order.
    private static void appendSelected(List<Map<String, Object>> sources, List<UUID> ids,
            List<Map<String, Object>> rows) {
        if (rows.size() != ids.size()) throw new ApiFailure(DRAFT_SOURCE_UNAVAILABLE);
        var byId = new HashMap<UUID, Map<String, Object>>();
        for (var row : rows) byId.put((UUID) row.get("id"), row);
        for (UUID id : ids) {
            var row = byId.remove(id);
            if (row == null) throw new ApiFailure(DRAFT_SOURCE_UNAVAILABLE);
            sources.add(row);
        }
    }

    static String attachmentText(byte[] bytes) {
        // Each valid Unicode code point occupies at most four UTF-8 bytes.
        if (bytes.length > 4 * 12000) throw new ApiFailure(VALIDATION_FAILED);
        try {
            String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            return com.oneul.shareroom.api.ApiRequest.boundedText(text, 12000);
        } catch (java.nio.charset.CharacterCodingException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    private static Map<String, Object> one(List<Map<String, Object>> rows) {
        if (rows.size() != 1) throw new ApiFailure(DRAFT_SOURCE_UNAVAILABLE);
        return rows.getFirst();
    }

    void checkRecording(UUID actor, UUID team, UUID meeting, JsonNode input) {
        var current = consent(team, meeting, actor, null);
        if (!Boolean.TRUE.equals(
                db.queryForObject(
                        "SELECT status<>'CANCELED' FROM meetings WHERE id=?",
                        Boolean.class,
                        meeting))) throw new ApiFailure(INVALID_MEETING_STATE);
        if (!current.ready || !current.epoch.equals(input.path("recordingEpoch").asString("")))
            throw new ApiFailure(FORBIDDEN);
    }
}

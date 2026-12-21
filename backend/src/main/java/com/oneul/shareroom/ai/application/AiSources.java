package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.domain.AiValues;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.entitlement.application.TeamEntitlements;
import com.oneul.shareroom.team.application.TeamService;

import org.springframework.jdbc.core.JdbcTemplate;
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

    record Consent(
            boolean allowed,
            boolean ready,
            String policyVersion,
            String epoch,
            java.time.Instant updatedAt) {}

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
        return db.queryForObject(
                """
                SELECT coalesce(bool_or(c.allowed) FILTER(WHERE m.id=?),false),bool_and(coalesce(c.allowed,false)),
                    md5(coalesce((SELECT epoch::text FROM ai_team_roster_epochs WHERE team_id=?),'0') || ':' || string_agg(m.id::text || ':' || coalesce(c.updated_at::text,'-'),',' ORDER BY m.id)),
                    max(c.updated_at) FILTER(WHERE m.id=?)
                FROM memberships m LEFT JOIN recording_consents c ON c.membership_id=m.id AND c.meeting_id=? AND c.policy_version=?
                WHERE m.team_id=? AND m.revoked_at IS NULL
                """,
                (r, n) ->
                        new Consent(
                                r.getBoolean(1),
                                r.getBoolean(2),
                                POLICY,
                                r.getString(3),
                                r.getTimestamp(4) == null ? null : r.getTimestamp(4).toInstant()),
                member,
                team,
                member,
                meeting,
                POLICY,
                team);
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
        for (UUID id : AiValues.ids(input, "sourceMaterialIds", 30)) {
            var rows =
                    db.queryForList(
                            "SELECT id,title,url FROM visible_team_materials WHERE id=? AND team_id=?",
                            id,
                            team);
            sources.add(one(rows));
        }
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
        for (UUID id : AiValues.ids(input, "feedbackIds", 100)) {
            sources.add(
                    one(
                            db.queryForList(
                                    "SELECT id,body,version FROM meeting_feedback WHERE id=? AND team_id=? AND meeting_id=?",
                                    id,
                                    team,
                                    meeting)));
        }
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

package com.oneul.shareroom.meeting.application;

import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.entitlement.application.TeamEntitlements;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.enumValue;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;

@Service
public class TeamHistory {
    private static final String SEARCH = """
            WITH hits AS (
                SELECT 'MEETING' AS kind, m.id, m.title, m.id AS meeting_id, m.summary AS body,
                       'MEETING' AS source, CAST(NULL AS uuid) AS template_id, CAST(NULL AS int) AS version
                FROM visible_team_meetings m WHERE m.team_id = :teamId
                UNION ALL
                SELECT CASE WHEN m.kind = 'DECISION' THEN 'DECISION'
                            WHEN m.kind = 'TEMPLATE' THEN 'TEMPLATE' ELSE 'MATERIAL' END,
                       m.id, m.title, COALESCE(allowed_source.id, fallback.meeting_id), NULL, 'LINK', NULL, NULL
                FROM visible_team_materials m
                LEFT JOIN visible_team_meetings allowed_source ON allowed_source.team_id = m.team_id AND allowed_source.id = m.source_meeting_id
                LEFT JOIN LATERAL (SELECT link.meeting_id FROM meeting_materials link
                    JOIN visible_team_meetings allowed ON allowed.id = link.meeting_id AND allowed.team_id = link.team_id
                    WHERE link.team_id = m.team_id AND link.material_id = m.id ORDER BY allowed.updated_at DESC, allowed.id LIMIT 1
                ) fallback ON allowed_source.id IS NULL
                WHERE m.team_id = :teamId
                UNION ALL
                SELECT 'DECISION', p.id, p.content->>'title', p.meeting_id, p.content->'blocks'->0->>'body', 'MINUTES', NULL, p.draft_version
                FROM minutes_publications p JOIN visible_team_meetings allowed ON allowed.team_id = p.team_id AND allowed.id = p.meeting_id
                WHERE p.team_id = :teamId AND NOT EXISTS (
                    SELECT 1 FROM minutes_publications newer
                    WHERE newer.meeting_id = p.meeting_id AND newer.draft_version > p.draft_version
                )
                UNION ALL
                SELECT 'TEMPLATE', v.id, v.title, NULL, v.body, 'TEMPLATE', t.id, v.number
            """ + TeamTemplates.LATEST + """
                WHERE t.team_id = :teamId AND t.archived_at IS NULL
                UNION ALL
                SELECT 'MATERIAL', f.id, f.name, allowed.id, NULL, 'FILE', NULL, f.version
                FROM visible_team_files f LEFT JOIN visible_team_meetings allowed ON allowed.team_id = f.team_id AND allowed.id = f.meeting_id
                WHERE f.team_id = :teamId

            )
            SELECT kind, id, title, meeting_id, left(body, 160) AS snippet, source, template_id, version FROM hits
            WHERE (CAST(:kind AS text) IS NULL OR kind = :kind)
                AND (strpos(lower(title), lower(:term)) > 0 OR strpos(lower(body), lower(:term)) > 0)
                AND (CAST(:afterKind AS text) IS NULL OR (kind, id) > (:afterKind, CAST(:afterId AS uuid)))
            ORDER BY kind, id LIMIT :limit
            """;

    private final JdbcClient queries;
    private final TeamService teams;
    private final TeamEntitlements entitlements;

    TeamHistory(JdbcTemplate jdbc, TeamService teams, TeamEntitlements entitlements) {
        this.queries = JdbcClient.create(jdbc);
        this.teams = teams;
        this.entitlements = entitlements;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Hit> search(UUID teamId, UUID actor, String term, Kind kind, Cursor cursor, int limit) {
        teams.requireMember(teamId, actor);
        entitlements.requireSearch(teamId);
        var rows = queries.sql(SEARCH).param("teamId", teamId).param("term", term)
                .param("kind", kind == null ? null : kind.name()).param("afterKind", cursor == null ? null : cursor.kind().name())
                .param("afterId", cursor == null ? null : cursor.id()).param("limit", limit + 1)
                .query((row, index) -> new Hit(Kind.valueOf(row.getString("kind")), row.getObject("id", UUID.class),
                        row.getString("title"), row.getObject("meeting_id", UUID.class), row.getString("snippet"),
                        Source.valueOf(row.getString("source")), row.getObject("template_id", UUID.class),
                        row.getObject("version", Integer.class))).list();
        return CatalogPage.of(rows, limit, item -> item.kind().name() + "/" + item.id());
    }

    public enum Kind { MEETING, MATERIAL, DECISION, TEMPLATE }
    public enum Source { MEETING, LINK, MINUTES, TEMPLATE, FILE }
    public record Hit(Kind kind, UUID id, String title, UUID meetingId, String snippet, Source source, UUID templateId, Integer version) {}
    public record Cursor(Kind kind, UUID id) {
        public static Cursor parse(String value) {
            if (value == null) return null;
            var parts = value.split("/", -1);
            if (parts.length != 2) throw new ApiFailure(VALIDATION_FAILED);
            return new Cursor(enumValue(Kind.class, parts[0]), parseUuid(parts[1]));
        }
    }
}

package com.oneul.shareroom.meeting.application;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.SourceSelection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import static com.oneul.shareroom.api.ApiFailure.Reason.DRAFT_SOURCE_UNAVAILABLE;

@Component
public class MeetingDraftSources {
    private final JdbcTemplate jdbc;
    private final JdbcClient queries;
    private final TeamTemplates templates;
    private final MaterialService materials;

    MeetingDraftSources(JdbcTemplate jdbc, TeamTemplates templates, MaterialService materials) {
        this.jdbc = jdbc;
        this.queries = JdbcClient.create(jdbc);
        this.templates = templates;
        this.materials = materials;
    }

    TeamTemplates.Selection validate(UUID teamId, SourceSelection selection) {
        var template = template(teamId, selection.templateVersionId());
        if (selection.templateVersionId() != null && template == null) throw new ApiFailure(DRAFT_SOURCE_UNAVAILABLE);
        var available = visible(teamId, selection);
        if (available.size() != selection.materialIds().size() + selection.fileIds().size()) {
            throw new ApiFailure(DRAFT_SOURCE_UNAVAILABLE);
        }
        return template;
    }

    TeamTemplates.Selection template(UUID teamId, UUID versionId) {
        return versionId == null ? null : templates.findSelection(teamId, versionId);
    }

    List<Source> visible(UUID teamId, SourceSelection selection) {
        var visible = new ArrayList<Source>();
        for (var material : materials.publicByIds(teamId, selection.materialIds())) {
            visible.add(new Source(SourceKind.MATERIAL, material.id(), material.title(), material.sourceMeetingId(), null));
        }
        if (!selection.fileIds().isEmpty()) {
            visible.addAll(queries.sql("""
                    SELECT f.id, f.name, m.id AS meeting_id, f.version FROM visible_team_files f
                    LEFT JOIN visible_team_meetings m ON m.team_id = f.team_id AND m.id = f.meeting_id
                    WHERE f.team_id = :teamId AND f.id IN (:ids) ORDER BY f.id
                    """)
                    .param("teamId", teamId).param("ids", selection.fileIds())
                    .query((row, index) -> new Source(SourceKind.FILE, row.getObject("id", UUID.class), row.getString("name"),
                            row.getObject("meeting_id", UUID.class), row.getInt("version"))).list());
        }
        return List.copyOf(visible);
    }

    void insert(UUID teamId, UUID draftId, int version, SourceSelection selection) {
        var rows = new ArrayList<Object[]>();
        for (UUID id : selection.materialIds()) rows.add(new Object[]{teamId, draftId, version, rows.size(), id, null});
        for (UUID id : selection.fileIds()) rows.add(new Object[]{teamId, draftId, version, rows.size(), null, id});
        if (rows.isEmpty()) return;
        jdbc.batchUpdate("""
                INSERT INTO meeting_document_sources (team_id, draft_id, draft_version, position, material_id, file_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, rows);
    }

    SourceSelection selection(UUID teamId, UUID draftId, int version, UUID templateId) {
        var materialIds = new ArrayList<UUID>();
        var fileIds = new ArrayList<UUID>();
        jdbc.query("""
                SELECT material_id, file_id FROM meeting_document_sources
                WHERE team_id = ? AND draft_id = ? AND draft_version = ? ORDER BY position
                """, row -> {
            UUID materialId = row.getObject("material_id", UUID.class);
            if (materialId != null) materialIds.add(materialId);
            else fileIds.add(row.getObject("file_id", UUID.class));
        }, teamId, draftId, version);
        return new SourceSelection(templateId, List.copyOf(materialIds), List.copyOf(fileIds));
    }

    public enum SourceKind { MATERIAL, FILE }
    public record Source(SourceKind kind, UUID id, String title, UUID meetingId, Integer version) {}
}

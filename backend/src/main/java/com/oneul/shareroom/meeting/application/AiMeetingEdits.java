package com.oneul.shareroom.meeting.application;

import java.util.*;

import com.oneul.shareroom.ai.domain.AiValues;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.today.application.AiPlannerEdits.Edit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

@Service
public class AiMeetingEdits {
    private final MeetingDrafts drafts;
    private final MeetingMinutes minutes;
    private final JdbcTemplate db;
    private final TeamService teams;
    private final ObjectMapper json;

    public AiMeetingEdits(
            MeetingDrafts drafts,
            MeetingMinutes minutes,
            JdbcTemplate db,
            TeamService teams,
            ObjectMapper json) {
        this.drafts = drafts;
        this.minutes = minutes;
        this.db = db;
        this.teams = teams;
        this.json = json;
    }

    public JsonNode currentMinutes(UUID team, UUID meeting, UUID actor) {
        var draft = minutes.draft(team, meeting, actor).draft();
        var result = json.createObjectNode().put("version", draft == null ? 1 : draft.version());
        if (draft != null)
            result.put("title", draft.content().fields().title())
                    .put("note", draft.content().fields().notes());
        return result;
    }

    public int minutesVersion(UUID team, UUID meeting, UUID actor) {
        var draft = minutes.draft(team, meeting, actor).draft();
        return draft == null ? 1 : draft.version();
    }

    public Edit apply(
            UUID team,
            UUID meeting,
            UUID actor,
            String kind,
            JsonNode value,
            int expected,
            UUID key,
            List<UUID> materials) {
        String title = AiValues.required(value, "title", 120);
        String body = AiValues.required(value, "note", 1000);
        if (kind.equals("TEAM_MINUTES") || kind.equals("MEETING_TRANSCRIPT")) {
            var prior = minutes.draft(team, meeting, actor).draft();
            if ((prior == null ? 1 : prior.version()) != expected)
                throw new ApiFailure(VERSION_CONFLICT);
            var old =
                    prior == null
                            ? new MeetingMinutes.DraftFields(title, null, "", "", null, null, null)
                            : prior.content().fields();
            String notes =
                    (old.notes() == null || old.notes().isBlank())
                            ? body
                            : old.notes() + "\n" + body;
            if (notes.length() > 4000) throw new ApiFailure(VALIDATION_FAILED);
            String decision=old.decision();
            String suggested=AiValues.field(value,"decision",1000);
            if(suggested!=null && !suggested.isBlank())
                decision=(decision==null || decision.isBlank())?suggested:decision+"\n"+suggested;
            if(decision!=null && decision.length()>4000) throw new ApiFailure(VALIDATION_FAILED);
            var saved =
                    minutes.saveDraft(
                            team,
                            meeting,
                            actor,
                            new MeetingMinutes.DraftWrite(
                                    expected,
                                    new MeetingMinutes.DraftFields(
                                            old.title(),
                                            old.templateMaterialId(),
                                            notes,
                                            decision,
                                            old.assigneeMembershipId(),
                                            old.dueAt(),
                                            old.nextStartsAt())));
            return new Edit(
                    saved.id(),
                    saved.version(),
                    prior == null ? json.nullNode() : json.valueToTree(old));
        }
        boolean slide = kind.equals("TEAM_SLIDES");
        var interview =
                slide
                        ? new MeetingDraftWrite.Interview(
                                MeetingDraftWrite.Role.PRESENTER, title, body, body)
                        : null;
        var create =
                new MeetingDraftWrite.Create(
                        slide ? MeetingDraftWrite.Kind.PRESENTATION : MeetingDraftWrite.Kind.AGENDA,
                        MeetingDraftWrite.Purpose.PROJECT,
                        title,
                        new MeetingDraftWrite.SourceSelection(null, materials, List.of()),
                        interview);
        var draft = drafts.create(team, meeting, actor, key, create).value();
        var saved =
                drafts.update(
                        team,
                        meeting,
                        draft.id(),
                        actor,
                        new MeetingDraftWrite.Update(
                                title,
                                new MeetingDraftWrite.Content(
                                        List.of(new MeetingDraftWrite.Block(title, body, null)),
                                        interview),
                                null,
                                draft.version()));
        return new Edit(saved.id(), saved.version(), json.nullNode());
    }

    public void undo(
            UUID team,
            UUID meeting,
            UUID actor,
            String kind,
            UUID id,
            int version,
            JsonNode previous) {
        UUID member = teams.lockForMember(team, actor);
        if (kind.equals("TEAM_MINUTES") || kind.equals("MEETING_TRANSCRIPT")) {
            if (minutesVersion(team, meeting, actor) != version
                    || !db.queryForList(
                                    "SELECT id FROM minutes_publications WHERE draft_id=? AND draft_version>=?",
                                    id,
                                    version)
                            .isEmpty()) throw new ApiFailure(VERSION_CONFLICT);
            if (previous.isNull()) {
                if (!db.queryForList("SELECT id FROM minutes_publications WHERE draft_id=?", id)
                        .isEmpty()) throw new ApiFailure(VERSION_CONFLICT);
                db.update(
                        "DELETE FROM meeting_minutes_drafts WHERE id=? AND version=?", id, version);
            } else
                minutes.saveDraft(
                        team,
                        meeting,
                        actor,
                        new MeetingMinutes.DraftWrite(
                                version,
                                json.treeToValue(previous, MeetingMinutes.DraftFields.class)));
        } else {
            var draft = drafts.get(team, meeting, id, actor, false);
            if (!draft.authorMembershipId().equals(member)
                    || draft.version() != version
                    || !db.queryForList(
                                    "SELECT version FROM meeting_document_versions WHERE draft_id=? AND shared_at IS NOT NULL",
                                    id)
                            .isEmpty()) throw new ApiFailure(VERSION_CONFLICT);
            db.update("DELETE FROM meeting_document_sources WHERE draft_id=?", id);
            db.update("DELETE FROM meeting_document_versions WHERE draft_id=?", id);
            db.update("DELETE FROM meeting_document_drafts WHERE id=?", id);
        }
    }
}

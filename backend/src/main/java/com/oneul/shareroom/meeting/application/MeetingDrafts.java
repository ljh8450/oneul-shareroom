package com.oneul.shareroom.meeting.application;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Block;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Content;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Create;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Interview;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Kind;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Purpose;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Role;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.SourceSelection;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Update;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite;
import com.oneul.shareroom.meeting.infrastructure.DraftRepository.Stored;
import com.oneul.shareroom.meeting.infrastructure.DraftRepository;
import com.oneul.shareroom.meeting.live.infrastructure.MeetingEvents;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class MeetingDrafts {
    private final DraftRepository repository;
    private final TeamService teams;
    private final MeetingService meetings;
    private final MeetingDraftSources sources;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeetingEvents events;

    MeetingDrafts(DraftRepository repository, TeamService teams, MeetingService meetings, MeetingDraftSources sources,
            WriteRequests writes, ObjectMapper json, Clock clock, MeetingEvents events) {
        this.repository = repository;
        this.teams = teams;
        this.meetings = meetings;
        this.sources = sources;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
        this.events = events;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<View> list(UUID teamId, UUID meetingId, UUID actor, UUID after, int limit) {
        UUID member = teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        var rows = repository.list(teamId, meetingId, member, after, limit);
        return CatalogPage.of(rows, limit, row -> row.id().toString())
                .map(row -> view(row, member.equals(row.authorMembershipId())));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View get(UUID teamId, UUID meetingId, UUID id, UUID actor, boolean sharedOnly) {
        UUID member = teams.requireMember(teamId, actor);
        var row = repository.find(teamId, meetingId, id, member, sharedOnly);
        return view(row, !sharedOnly && member.equals(row.authorMembershipId()));
    }

    @Transactional
    public Created create(UUID teamId, UUID meetingId, UUID actor, UUID key, Create request) {
        UUID member = teams.lockForMember(teamId, actor);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "createMeetingDraft", key,
                teamId + "/" + meetingId + "\n" + json.writeValueAsString(request), id);
        if (previous.isPresent()) return new Created(view(repository.version(teamId, meetingId, previous.get(), member, 1), true), false);
        requireWriteableMeeting(teamId, meetingId);
        var template = sources.validate(teamId, request.sources());
        repository.insertDraft(teamId, meetingId, member, id, request);
        insertVersion(teamId, id, 1, request.title(), request.sources(),
                MeetingDraftExamples.build(request.purpose(), request.title(), request.interview(), templateBody(template)));
        return new Created(view(repository.version(teamId, meetingId, id, member, 1), true), true);
    }

    @Transactional
    public View update(UUID teamId, UUID meetingId, UUID id, UUID actor, Update request) {
        UUID member = teams.lockForMember(teamId, actor);
        requireWriteableMeeting(teamId, meetingId);
        var current = authorDraft(teamId, meetingId, id, member);
        if (current.version() != request.expectedVersion()) throw new ApiFailure(VERSION_CONFLICT);
        MeetingDraftWrite.validateInterview(current.kind(), request.content().interview());
        var previous = sources.selection(teamId, id, current.version(), current.templateVersionId());
        var selection = request.sources() == null ? previous : request.sources();
        // Keep textual edits possible when a previously chosen source gets withdrawn.
        if (request.sources() != null) sources.validate(teamId, selection);
        if (current.title().equals(request.title()) && current.content().equals(request.content()) && selection.equals(previous)) {
            return view(current, true);
        }
        int next = current.version() + 1;
        insertVersion(teamId, id, next, request.title(), selection, request.content());
        return view(repository.version(teamId, meetingId, id, member, next), true);
    }

    @Transactional
    public View build(UUID teamId, UUID meetingId, UUID id, UUID actor, UUID key, int expectedVersion) {
        UUID member = teams.lockForMember(teamId, actor);
        var current = authorDraft(teamId, meetingId, id, member);
        var previous = writes.claimSingle(actor, "buildMeetingDraft", key,
                teamId + "/" + meetingId + "/" + id + "/" + expectedVersion, id);
        if (previous.isPresent()) return view(repository.version(teamId, meetingId, id, member, expectedVersion + 1), true);
        requireWriteableMeeting(teamId, meetingId);
        if (current.version() != expectedVersion) throw new ApiFailure(VERSION_CONFLICT);
        var selection = sources.selection(teamId, id, expectedVersion, current.templateVersionId());
        var template = sources.validate(teamId, selection);
        int next = expectedVersion + 1;
        insertVersion(teamId, id, next, current.title(), selection, MeetingDraftExamples.build(
                current.purpose(), current.title(), current.content().interview(), templateBody(template)));
        return view(repository.version(teamId, meetingId, id, member, next), true);
    }

    @Transactional
    public View share(UUID teamId, UUID meetingId, UUID id, UUID actor, int expectedVersion) {
        UUID member = teams.lockForMember(teamId, actor);
        var current = authorDraft(teamId, meetingId, id, member);
        if (current.sharedVersion() != null && current.sharedVersion() == expectedVersion) {
            return view(repository.version(teamId, meetingId, id, member, expectedVersion), false);
        }
        requireWriteableMeeting(teamId, meetingId);
        if (current.version() != expectedVersion) throw new ApiFailure(VERSION_CONFLICT);
        sources.validate(teamId, sources.selection(teamId, id, expectedVersion, current.templateVersionId()));
        repository.share(teamId, id, expectedVersion, clock.instant());
        if (current.kind() == Kind.PRESENTATION) events.record(teamId, meetingId, MeetingEvents.Kind.DRAFT, id);
        return view(repository.version(teamId, meetingId, id, member, expectedVersion), false);
    }

    private void insertVersion(UUID teamId, UUID id, int version, String title, SourceSelection selection, Content content) {
        repository.insertVersion(teamId, id, version, title, selection, content);
        sources.insert(teamId, id, version, selection);
    }

    private Stored authorDraft(UUID teamId, UUID meetingId, UUID id, UUID member) {
        var row = repository.find(teamId, meetingId, id, member, false);
        if (!row.authorMembershipId().equals(member)) throw new ApiFailure(NOT_FOUND);
        return row;
    }

    private void requireWriteableMeeting(UUID teamId, UUID meetingId) {
        if (meetings.findMeeting(teamId, meetingId).status() == Meeting.Status.CANCELED) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
    }

    private View view(Stored row, boolean author) {
        var selection = sources.selection(row.teamId(), row.id(), row.version(), row.templateVersionId());
        var visible = sources.visible(row.teamId(), selection);
        var template = sources.template(row.teamId(), row.templateVersionId());
        List<UUID> materials = author ? selection.materialIds() : visible.stream()
                .filter(source -> source.kind() == MeetingDraftSources.SourceKind.MATERIAL).map(MeetingDraftSources.Source::id).toList();
        List<UUID> files = author ? selection.fileIds() : visible.stream()
                .filter(source -> source.kind() == MeetingDraftSources.SourceKind.FILE).map(MeetingDraftSources.Source::id).toList();
        var answers = row.content().interview();
        return new View(row.id(), row.kind(), row.purpose(), row.title(), row.authorMembershipId(), row.content().blocks(), materials,
                files, row.templateVersionId(), template == null ? null : new TemplateReference(
                        template.templateId(), template.version().id(), template.version().title(), template.version().number()),
                visible, answers == null ? null : answers.role(), author ? answers : null,
                row.shared() ? Visibility.TEAM : Visibility.AUTHOR, row.version(), row.sharedVersion());
    }

    private static String templateBody(TeamTemplates.Selection template) {
        return template == null ? null : template.version().body();
    }

    public enum Visibility { AUTHOR, TEAM }
    public record TemplateReference(UUID templateId, UUID versionId, String title, int number) {}
    public record View(UUID id, Kind kind, Purpose meetingPurpose, String title, UUID authorMembershipId, List<Block> blocks,
            List<UUID> sourceMaterialIds, List<UUID> sourceFileIds, UUID templateVersionId, TemplateReference template,
            List<MeetingDraftSources.Source> sources, Role role, Interview interview, Visibility visibility, int version,
            Integer sharedVersion) {}
    public record Created(View value, boolean created) {}
}

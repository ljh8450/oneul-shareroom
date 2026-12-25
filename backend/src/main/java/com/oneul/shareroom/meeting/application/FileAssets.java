package com.oneul.shareroom.meeting.application;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.FileBodyCache;
import com.oneul.shareroom.api.FileDelivery;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Info;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.meeting.infrastructure.FileVersionRepository;
import com.oneul.shareroom.meeting.infrastructure.FileVersionRepository.Stored;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class FileAssets {
    private final FileVersionRepository repository;
    private final TeamService teams;
    private final MeetingService meetings;
    private final WriteRequests writes;
    private final Clock clock;
    private final FileBodyCache bodies;

    FileAssets(FileVersionRepository repository, TeamService teams, MeetingService meetings, WriteRequests writes,
            Clock clock, FileBodyCache bodies) {
        this.bodies = bodies;
        this.repository = repository;
        this.teams = teams;
        this.meetings = meetings;
        this.writes = writes;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Info> list(UUID actor, UUID meetingId, UUID after, int limit) {
        if (meetingId == null) {
            var rows = repository.privateFiles(actor, after, limit);
            return page(rows.stream().map(row -> row.info(actor, false)).toList(), limit);
        }
        UUID teamId = repository.meetingTeam(meetingId);
        boolean leader = teams.isLeader(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        var rows = repository.meetingFiles(teamId, meetingId, after, limit);
        return page(rows.stream().map(row -> row.info(actor, leader)).toList(), limit);
    }

    public PreparedRead<CatalogPage<Info>> firstPrivateRead(UUID actor, int limit) {
        return repository.privateRead(actor, null, limit)
                .map(rows -> page(rows.stream().map(row -> row.info(actor, false)).toList(), limit));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Info> latestForTeam(UUID teamId, UUID actor, UUID after, int limit) {
        boolean leader = teams.isLeader(teamId, actor);
        var rows = repository.latestFiles(teamId, after, limit);
        return page(rows.stream().map(row -> row.info(actor, leader)).toList(), limit);
    }

    @Transactional
    public Written upload(UUID actor, UUID key, AttachmentUpload request, boolean reusePrivate) {
        if (reusePrivate && request.scope() != AttachmentUpload.Scope.PRIVATE) throw new ApiFailure(VALIDATION_FAILED);
        UUID teamId = request.meetingId() == null ? null : repository.meetingTeam(request.meetingId());
        lockScope(teamId, actor);
        if (reusePrivate) return uploadPrivateOnce(actor, key, request);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "uploadFile", key, fingerprint(null, request), id);
        boolean leader = teamId != null && teams.isLeader(teamId, actor);
        if (previous.isPresent()) return new Written(findReadable(previous.get(), actor).info(actor, leader), false);
        if (teamId != null) requireMeetingWrite(teamId, request.meetingId(), actor);
        writes.checkUpload(actor, request.bytes().length);
        return new Written(insert(id, id, null, 1, actor, teamId, request).info(actor, leader), true);
    }

    private Written uploadPrivateOnce(UUID actor, UUID key, AttachmentUpload request) {
        String hashInput = "reuse-private\n" + fingerprint(null, request);
        var replay = writes.previousSingle(actor, "uploadFile", key, hashInput);
        if (replay.isPresent()) return new Written(findReadable(replay.get(), actor).info(actor, false), false);
        writes.checkUpload(actor, request.bytes().length);
        var existing = repository.matchingPrivateFile(actor, request);
        UUID id = existing.orElseGet(UUID::randomUUID);
        var prior = writes.claimSingle(actor, "uploadFile", key, hashInput, id);
        if (prior.isPresent() || existing.isPresent()) {
            return new Written(findReadable(prior.orElse(id), actor).info(actor, false), false);
        }
        return new Written(insert(id, id, null, 1, actor, null, request).info(actor, false), true);
    }

    @Transactional
    public Written replace(UUID actor, UUID sourceId, UUID key, AttachmentUpload request) {
        var source = repository.find(sourceId);
        lockScope(source.teamId(), actor);
        source = repository.find(sourceId);
        if (source.revoked()) throw new ApiFailure(NOT_FOUND);
        boolean leader = requireManager(source, actor);
        if (source.scope() != request.scope() || !Objects.equals(source.meetingId(), request.meetingId())
                || source.kind() != request.kind()) throw new ApiFailure(VALIDATION_FAILED);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "replaceFileVersion", key, fingerprint(sourceId, request), id);
        if (previous.isPresent()) return new Written(findReadable(previous.get(), actor).info(actor, leader), false);
        findReadable(sourceId, actor);
        if (repository.hasSuccessor(sourceId)) throw new ApiFailure(VERSION_CONFLICT);
        writes.checkUpload(actor, request.bytes().length);
        var saved = insert(id, source.rootId(), sourceId, source.version() + 1, source.ownerId(), source.teamId(), request);
        return new Written(saved.info(actor, leader), true);
    }

    @Transactional
    public void link(UUID teamId, UUID meetingId, UUID fileId, UUID actor) {
        teams.lockForLeader(teamId, actor);
        requireMeetingWrite(teamId, meetingId, actor);
        var file = findReadable(fileId, actor);
        if (!teamId.equals(file.teamId())) throw new ApiFailure(NOT_FOUND);
        repository.linkVersion(teamId, meetingId, fileId);
    }

    @Transactional
    public void revoke(UUID id, UUID actor) {
        var file = repository.find(id);
        lockScope(file.teamId(), actor);
        file = repository.find(id);
        requireManager(file, actor);
        repository.revoke(file.rootId(), clock.instant());
        bodies.revoked(file.rootId());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public FileDelivery.Content content(UUID id, UUID actor, UUID cachedVersion) {
        var file = findReadable(id, actor);
        byte[] bytes = id.equals(cachedVersion) ? null : repository.content(id);
        return new FileDelivery.Content(id, file.name(), file.contentType(), bytes, file.rootId());
    }

    private Stored insert(UUID id, UUID root, UUID parent, int version, UUID owner, UUID teamId, AttachmentUpload request) {
        repository.insert(id, root, parent, version, owner, teamId, request, clock.instant());
        bodies.uploaded(FileBodyCache.Source.ASSET, id, id, root, request.bytes(), request.checksum());
        if (teamId != null && parent == null) repository.linkVersion(teamId, request.meetingId(), id);
        return repository.find(id);
    }

    private void requireMeetingWrite(UUID teamId, UUID meetingId, UUID actor) {
        var meeting = meetings.findMeeting(teamId, meetingId);
        if (meeting.status() == Meeting.Status.CANCELED) throw new ApiFailure(INVALID_MEETING_STATE);
        if (meeting.status() == Meeting.Status.COMPLETED && !teams.isLeader(teamId, actor)) {
            throw new ApiFailure(FORBIDDEN);
        }
    }

    private void lockScope(UUID teamId, UUID actor) {
        if (teamId != null) {
            teams.lockForMember(teamId, actor);
        } else if (!repository.lockOwner(actor)) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    private boolean requireManager(Stored file, UUID actor) {
        if (file.teamId() == null) {
            if (!file.ownerId().equals(actor)) throw new ApiFailure(NOT_FOUND);
            return false;
        }
        boolean leader = teams.isLeader(file.teamId(), actor);
        if (!leader && !file.ownerId().equals(actor)) throw new ApiFailure(FORBIDDEN);
        return leader;
    }

    private Stored findReadable(UUID id, UUID actor) {
        var file = repository.find(id);
        if (file.revoked() || (file.teamId() == null && !file.ownerId().equals(actor))) throw new ApiFailure(NOT_FOUND);
        if (file.teamId() != null) {
            teams.requireMember(file.teamId(), actor);
            if (!repository.visible(id, file.teamId())) throw new ApiFailure(NOT_FOUND);
        }
        return file;
    }

    private static String fingerprint(UUID source, AttachmentUpload request) {
        return source + "\n" + request.scope() + "\n" + request.meetingId() + "\n" + request.kind()
                + "\n" + request.checksum() + "\n" + request.name();
    }

    private static CatalogPage<Info> page(List<Info> rows, int limit) {
        return CatalogPage.of(rows, limit, file -> file.id().toString());
    }

    public record Written(Info value, boolean created) {}

}

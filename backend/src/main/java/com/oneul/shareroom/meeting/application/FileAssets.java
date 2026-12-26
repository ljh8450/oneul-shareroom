package com.oneul.shareroom.meeting.application;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.FileBodyCache;
import com.oneul.shareroom.api.FileDelivery;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Info;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Target;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.TaskPage;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.domain.FileTrash;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.meeting.infrastructure.FileTrashRepository;
import com.oneul.shareroom.meeting.infrastructure.FileVersionRepository;
import com.oneul.shareroom.meeting.infrastructure.FileVersionRepository.Stored;
import com.oneul.shareroom.meeting.infrastructure.FileVersionRepository.Task;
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
    private final FileTrashRepository trash;
    private final TeamService teams;
    private final MeetingService meetings;
    private final WriteRequests writes;
    private final Clock clock;
    private final FileBodyCache bodies;

    FileAssets(FileVersionRepository repository, FileTrashRepository trash, TeamService teams, MeetingService meetings,
            WriteRequests writes, Clock clock, FileBodyCache bodies) {
        this.trash = trash;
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
        var rows = repository.latestFiles(teamId, null, null, after, limit);
        return page(rows.stream().map(row -> row.info(actor, leader)).toList(), limit);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TaskPage forTask(UUID actor, Target target, UUID after, int limit) {
        UUID teamId = resolveTeam(target);
        boolean leader = teams.isLeader(teamId, actor);
        var task = repository.requireTask(teamId, target);
        var rows = repository.latestFiles(teamId, target.preparationId(), target.goalId(), after, limit);
        var page = page(rows.stream().map(row -> row.info(actor, leader)).toList(), limit);
        return new TaskPage(page.items(), page.nextCursor(), task.canUpload(actor, leader));
    }

    @Transactional
    public Written upload(UUID actor, UUID key, AttachmentUpload request, boolean reusePrivate) {
        var target = request.target();
        if (reusePrivate && target.scope() != AttachmentUpload.Scope.PRIVATE) throw new ApiFailure(VALIDATION_FAILED);
        UUID teamId = resolveTeam(target);
        lockScope(teamId, actor);
        if (reusePrivate) return uploadPrivateOnce(actor, key, request);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "uploadFile", key, fingerprint(null, request), id);
        boolean leader = teamId != null && teams.isLeader(teamId, actor);
        if (previous.isPresent()) return new Written(findReadable(previous.get(), actor).info(actor, leader), false);
        if (target.task()) requireTaskWrite(repository.requireTask(teamId, target), actor, leader);
        else if (target.meetingId() != null) requireMeetingWrite(teamId, target.meetingId(), actor);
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
        if (!source.target().equals(request.target()) || source.kind() != request.kind()) throw new ApiFailure(VALIDATION_FAILED);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "replaceFileVersion", key, fingerprint(sourceId, request), id);
        if (previous.isPresent()) return new Written(findReadable(previous.get(), actor).info(actor, leader), false);
        // The second lookup ran under the same team/owner lock as all file and assignment changes.
        if (source.teamId() != null && !repository.visible(sourceId, source.teamId())) throw new ApiFailure(NOT_FOUND);
        if (source.target().task()) requireTaskWrite(source.task(), actor, leader);
        if (!source.latest()) throw new ApiFailure(VERSION_CONFLICT);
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
    public FileTrash trash(UUID actor, Target target, UUID after, int limit) {
        UUID team = resolveTeam(target);
        boolean leader = team != null && teams.isLeader(team, actor);
        if (target.task()) repository.requireTask(team, target);
        else if (target.meetingId() != null) meetings.findMeeting(team, target.meetingId());
        var now = clock.instant();
        var rows = trash.list(actor, team, leader, target, after, limit, now);
        var page = CatalogPage.of(rows, limit, item -> item.id().toString());
        return new FileTrash(page.items(), page.nextCursor(), now);
    }

    @Transactional(timeout = 15)
    public void restore(UUID root, UUID actor, Instant revokedAt) {
        var file = repository.find(root);
        if (!root.equals(file.rootId())) throw new ApiFailure(NOT_FOUND);
        lockScope(file.teamId(), actor);
        file = repository.find(root);
        boolean leader = requireManager(file, actor);
        if (!file.revoked()) throw new ApiFailure(VERSION_CONFLICT);
        trash.restore(actor, file.teamId(), leader, root, revokedAt);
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
        if (request.target().meetingId() != null && parent == null) repository.linkVersion(teamId, request.target().meetingId(), id);
        return repository.find(id);
    }

    private UUID resolveTeam(Target target) {
        return target.meetingId() == null ? target.teamId() : repository.meetingTeam(target.meetingId());
    }

    private static void requireTaskWrite(Task task, UUID actor, boolean leader) {
        if (task == null) throw new ApiFailure(NOT_FOUND);
        if (task.status() == Meeting.Status.CANCELED) {
            throw new ApiFailure(INVALID_MEETING_STATE, "취소된 회차에는 파일을 올릴 수 없어요.");
        }
        if (!task.canUpload(actor, leader)) throw new ApiFailure(FORBIDDEN);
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
        // Old private/meeting retries must still resolve after the schema change.
        var target = request.target();
        String location = target.teamId() == null ? String.valueOf(target.meetingId()) : target.teamId().toString();
        if (target.task()) location += "/" + (target.preparationId() == null ? target.goalId() : target.preparationId());
        return source + "\n" + target.scope() + "\n" + location + "\n" + request.kind()
                + "\n" + request.checksum() + "\n" + request.name();
    }

    private static CatalogPage<Info> page(List<Info> rows, int limit) {
        return CatalogPage.of(rows, limit, file -> file.id().toString());
    }

    public record Written(Info value, boolean created) {}

}

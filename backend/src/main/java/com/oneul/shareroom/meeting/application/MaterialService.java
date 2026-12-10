package com.oneul.shareroom.meeting.application;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.domain.Material;
import com.oneul.shareroom.meeting.domain.Material.MaterialWrite;
import com.oneul.shareroom.meeting.domain.Meeting.Status;
import com.oneul.shareroom.meeting.infrastructure.MaterialRepository;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Service
public class MaterialService {
    private static final String CREATE_MATERIAL = "createMeetingMaterial";
    private final MaterialRepository repository;
    private final TeamService teams;
    private final WriteRequests writes;
    private final Clock clock;

    MaterialService(MaterialRepository repository, TeamService teams, WriteRequests writes, Clock clock) {
        this.repository = repository;
        this.teams = teams;
        this.writes = writes;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreatedMaterial create(UUID teamId, UUID meetingId, UUID actor, UUID key, MaterialWrite request) {
        teams.lockForMember(teamId, actor);
        Status status = repository.meetingStatus(teamId, meetingId);

        UUID id = UUID.randomUUID();
        String path = "/api/teams/" + teamId + "/meetings/" + meetingId + "/materials";
        // The path, kind and HTTPS URI cannot contain line breaks. The title is the final field.
        String normalized = path + "\n" + request.kind() + "\n" + request.url() + "\n" + request.title();
        var previous = writes.claimSingle(actor, CREATE_MATERIAL, key, normalized, id);
        if (previous.isPresent()) {
            return new CreatedMaterial(repository.findPublic(teamId, previous.get()), false);
        }
        if (status == Status.COMPLETED) {
            teams.lockForLeader(teamId, actor);
        } else if (!status.isOpen()) {
            throw new ApiFailure(INVALID_MEETING_STATE, "취소된 회차에는 자료를 등록할 수 없어요.");
        }

        repository.insert(teamId, meetingId, id, actor, request, clock.instant());
        return new CreatedMaterial(repository.findPublic(teamId, id), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Material> list(UUID teamId, UUID actor) {
        teams.requireMember(teamId, actor);
        return repository.latest(teamId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String openUrl(UUID teamId, UUID materialId, UUID actor) {
        teams.requireMember(teamId, actor);
        return repository.findPublic(teamId, materialId).url();
    }

    List<Material> listForMeeting(UUID teamId, UUID meetingId) {
        return repository.listForMeeting(teamId, meetingId);
    }

    void requirePublic(UUID teamId, List<UUID> materialIds) {
        if (materialIds.isEmpty()) {
            return;
        }
        long publicCount = repository.publicCount(teamId, materialIds);
        if (publicCount != materialIds.size()) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    List<Material> publicByIds(UUID teamId, List<UUID> ids) {
        return repository.publicByIds(teamId, ids);
    }

    void linkToNewMeeting(UUID teamId, UUID meetingId, List<UUID> materialIds) {
        repository.linkToNewMeeting(teamId, meetingId, materialIds);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(UUID teamId, UUID materialId, UUID actor) {
        teams.lockForLeader(teamId, actor);
        int updated = repository.revoke(teamId, materialId, clock.instant());
        if (updated == 0 && !repository.exists(teamId, materialId)) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    public record CreatedMaterial(Material material, boolean created) {
    }
}

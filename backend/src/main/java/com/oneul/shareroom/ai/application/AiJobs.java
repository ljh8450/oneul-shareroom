package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.monitoring.ObservedJob;
import com.oneul.shareroom.monitoring.ObservedJob.Outcome;
import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.ai.domain.AiValues;
import com.oneul.shareroom.ai.infrastructure.AiCallUsage;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.*;

import com.oneul.shareroom.api.*;
import com.oneul.shareroom.meeting.application.AiMeetingEdits;
import com.oneul.shareroom.today.application.AiPlannerEdits;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.*;
import tools.jackson.databind.node.*;

import java.time.*;
import java.util.*;

@Service
public class AiJobs {
    private static final String CLAIMABLE = """
            FROM ai_jobs WHERE created_at>now()-interval '30 days' AND
            (status='PENDING' OR (status='RUNNING' AND
                (leased_at IS NULL OR leased_at<now()-interval '3 minutes')))
            """;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final WriteRequests writes;
    private final AiSources sources;
    private final AiPlannerEdits planner;
    private final AiMeetingEdits meetings;
    private final AiCallUsage usage;
    private final boolean paused;
    private final Clock clock;

    AiJobs(
            JdbcTemplate db,
            ObjectMapper json,
            WriteRequests writes,
            AiSources sources,
            AiPlannerEdits planner,
            AiMeetingEdits meetings,
            AiCallUsage usage,
            Clock clock,
            @Value("${shareroom.ai.paused:${SHAREROOM_AI_PAUSED:false}}") boolean paused) {
        this.db = db;
        this.json = json;
        this.writes = writes;
        this.sources = sources;
        this.planner = planner;
        this.meetings = meetings;
        this.usage = usage;
        this.paused = paused;
        this.clock = clock;
        LoggerFactory.getLogger(AiJobs.class).info("AI processing paused={}", paused);
    }

    boolean paused() {
        return paused;
    }

    private void requireActive() {
        if (paused) throw new ApiFailure(AI_PAUSED);
    }

    record Job(
            UUID id,
            UUID owner,
            UUID team,
            UUID meeting,
            String kind,
            String status,
            JsonNode input,
            JsonNode result,
            String errorCode,
            Instant createdAt) {}

    public record View(
            UUID id,
            String kind,
            String status,
            JsonNode result,
            String errorCode,
            Instant createdAt,
            JsonNode input,
            List<Application> applications) {}

    public record Status(String status, boolean inputDeleted) {}

    public record Application(
            UUID id,
            UUID jobId,
            List<UUID> changedResourceIds,
            List<UUID> appliedChangeIds,
            Instant appliedAt,
            Instant undoneAt) {}

    public record Applied(Application application, boolean created) {}

    record Work(Job job, UUID token, List<Map<String, Object>> sources) {}

    static final Set<String> MINUTES = Set.of("TEAM_MINUTES", "MEETING_TRANSCRIPT");

    @Transactional
    public View start(UUID actor, UUID key, AiJobRequest command) {
        return start(actor, key, command, false);
    }

    @Transactional
    public View start(UUID actor, UUID key, AiJobRequest command, boolean omitMedia) {
        var kind = command.kind();
        UUID team = command.teamId(), meeting = command.meetingId();
        JsonNode request = command.body();
        UUID member = team == null ? null : sources.member(team, meeting, actor);
        UUID id = UUID.randomUUID();
        var prior = writes.claimSingle(actor, "startAiJob", key, request.toString(), id);
        if (prior.isPresent()) return get(actor, prior.get(), omitMedia);
        // Replays stay readable. A pause rolls back a new key before charging any budget.
        requireActive();
        writes.checkAiAdmission(actor);
        command.validate();
        var original = json.createObjectNode();
        for (String field :
                List.of(
                        "text",
                        "audio",
                        "ink",
                        "image",
                        "photo",
                        "area",
                        "sourceMaterialIds",
                        "assetIds",
                        "feedbackIds",
                        "previousDecisionId",
                        "recordingEpoch",
                        "sketchTarget"))
            if (request.hasNonNull(field)) original.set(field, request.get(field));
        if (request.hasNonNull("fieldAssist")) {
            String field = AiValues.required(request,"fieldAssist",20);
            if (team != null || !Set.of("PERSONAL_PLAN","PERSONAL_AUDIO").contains(kind.name())
                    || !Set.of("text","title","date","time","datetime-local","number","document").contains(field)
                    || request.hasNonNull("targetId")) throw new ApiFailure(VALIDATION_FAILED);
            original.put("fieldAssist",field);
            if ("document".equals(field)) {
                original.set("editInstruction", request.get("editInstruction"));
                original.set("editKind", request.get("editKind"));
            }
        }
        String sketch = AiValues.field(original, "sketchTarget", 20);
        if (sketch != null
                && (kind != AiJobRequest.Kind.INK_OR_SKETCH
                        || team == null
                        || !Set.of("TEAM_MINUTES", "TEAM_SLIDES").contains(sketch)))
            throw new ApiFailure(VALIDATION_FAILED);
        String docKind = sketch == null ? kind.name() : sketch;
        if (team != null && MINUTES.contains(docKind))
            original.put("minutesVersion", meetings.minutesVersion(team, meeting, actor));
        if (kind == AiJobRequest.Kind.MEETING_TRANSCRIPT)
            sources.checkRecording(actor, team, meeting, original);
        UUID target = AiValues.id(request, "targetId");
        if (target != null) {
            if (team != null) throw new ApiFailure(VALIDATION_FAILED);
            original.set(
                    "target",
                    planner.target(actor, request.path("targetResource").asString(""), target));
        }
        original.put("date", LocalDate.ofInstant(clock.instant(), ZoneId.of("Asia/Seoul")).toString());
        original.set(
                "sources",
                json.valueToTree(sources.submitted(actor, team, meeting, original)));
        db.update(
                "INSERT INTO ai_jobs(id,owner_id,team_id,meeting_id,member_id,kind,input,status) VALUES(?,?,?,?,?,?,?::jsonb,'PENDING')",
                id,
                actor,
                team,
                meeting,
                member,
                kind.name(),
                original.toString());
        return get(actor, id, omitMedia);
    }

    Job locked(UUID actor, UUID id) {
        return locked(actor, id, false);
    }

    // Only provider leases and explicit full reads need the original media. Permission checks
    // and review actions only need the references, policy epoch and versioned inputs.
    Job locked(UUID actor, UUID id, boolean omitMedia) {
        // Team writes, including consent withdrawal, lock the team before touching a job.
        var scope =
                db.queryForList(
                        "SELECT team_id,meeting_id FROM ai_jobs WHERE id=? AND owner_id=?",
                        id,
                        actor);
        if (scope.isEmpty()) throw new ApiFailure(NOT_FOUND);
        UUID team = (UUID) scope.getFirst().get("team_id");
        if (team != null) sources.member(team, (UUID) scope.getFirst().get("meeting_id"), actor);
        return db
                .query(
                        """
                        SELECT meeting_id, kind, status, %s AS input, result, error_code, created_at
                        FROM ai_jobs WHERE id=? AND owner_id=? AND created_at>now()-interval '30 days' FOR UPDATE
                        """.formatted(omitMedia ? """
                                CASE WHEN kind='PERSONAL_PLAN' AND input->>'fieldAssist'='document'
                                     THEN input - ARRAY['text','editInstruction']
                                     ELSE input - ARRAY['audio','image','photo','ink'] END
                                """ : "input"),
                        (r, n) ->
                                new Job(
                                        id,
                                        actor,
                                        team,
                                        r.getObject("meeting_id", UUID.class),
                                        r.getString("kind"),
                                        r.getString("status"),
                                        tree(r.getString("input")),
                                        tree(r.getString("result")),
                                        r.getString("error_code"),
                                        r.getTimestamp("created_at").toInstant()),
                        id,
                        actor)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private JsonNode tree(String value) {
        return value == null ? json.nullNode() : json.readTree(value);
    }

    void authorize(Job job) {
        if (job.input.isNull()) return;
        var references =
                json.valueToTree(
                        sources.resolve(job.owner, job.team, job.meeting, job.input, false));
        if (job.input.has("sources") && !references.equals(job.input.get("sources")))
            throw new ApiFailure(DRAFT_SOURCE_UNAVAILABLE);
        if (job.kind.equals("MEETING_TRANSCRIPT"))
            sources.checkRecording(job.owner, job.team, job.meeting, job.input);
    }

    @Transactional
    public View get(UUID actor, UUID id) {
        return get(actor, id, false);
    }

    @Transactional
    public View get(UUID actor, UUID id, boolean omitMedia) {
        var job = locked(actor, id, omitMedia);
        authorize(job);
        return new View(
                id,
                job.kind,
                job.status,
                job.status.equals("REVIEW") ? job.result : json.nullNode(),
                job.errorCode,
                job.createdAt,
                job.input,
                applications(id, null));
    }

    // The full read still rechecks all current source permissions. This probe returns
    // only lifecycle flags, without acquiring team, membership or job write locks.
    @Transactional(readOnly = true)
    public Status status(UUID actor, UUID id) {
        return db.query("""
                SELECT j.status, j.input IS NULL OR j.input @> '{"deleted":true}'::jsonb
                FROM ai_jobs j
                WHERE j.id=? AND j.owner_id=? AND j.created_at > now()-interval '30 days'
                  AND (j.team_id IS NULL OR EXISTS (
                    SELECT 1 FROM memberships m JOIN visible_team_meetings v ON v.team_id=m.team_id
                    WHERE m.team_id=j.team_id AND m.id=j.member_id AND m.account_id=j.owner_id
                      AND m.revoked_at IS NULL AND v.id=j.meeting_id))
                """, (r, n) -> new Status(r.getString(1), r.getBoolean(2)), id, actor)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    @Transactional
    public List<Map<String, Object>> list(UUID actor, UUID team, UUID meeting) {
        if ((team == null) != (meeting == null)) throw new ApiFailure(VALIDATION_FAILED);
        if (team != null) sources.member(team, meeting, actor);
        return listRead(actor, meeting).read(db);
    }

    public PreparedRead<List<Map<String, Object>>> personalRead(UUID actor) {
        return listRead(actor, null);
    }

    private PreparedRead<List<Map<String, Object>>> listRead(UUID actor, UUID meeting) {
        return PreparedRead.maps(
                """
                SELECT id,kind,status,created_at AS "createdAt" FROM ai_jobs WHERE owner_id=? AND meeting_id IS NOT DISTINCT FROM ? AND created_at>now()-interval '30 days'
                ORDER BY created_at DESC LIMIT 50
                """,
                actor,
                meeting);
    }

    @Transactional
    public JsonNode current(UUID actor, UUID id) {
        var job = locked(actor, id, true);
        authorize(job);
        var target = job.input.path("target");
        if (target.isObject())
            return planner.target(
                    actor, target.get("resource").asString(), AiValues.id(target, "id"));
        if (job.team != null && MINUTES.contains(job.input.path("sketchTarget").asString(job.kind)))
            return meetings.currentMinutes(job.team, job.meeting, actor);
        return json.nullNode();
    }

    @Transactional
    public View retry(UUID actor, UUID id, JsonNode body) {
        return retry(actor, id, body, UUID.randomUUID());
    }

    @Transactional
    public View retry(UUID actor, UUID id, JsonNode body, UUID requestKey) {
        return retry(actor, id, body, requestKey, false);
    }

    @Transactional
    public View retry(UUID actor, UUID id, JsonNode body, UUID requestKey, boolean omitMedia) {
        var job = locked(actor, id, true);
        authorize(job);
        // The previous retry might already be back in REVIEW or FAILED. Check its
        // original intent before deciding whether another transfer may be queued.
        if (writes.claimSingle(actor, "retryAiJob", requestKey, id + "/" + body, id).isPresent())
            return get(actor, id, omitMedia);
        requireActive();
        if (!Set.of("REVIEW", "FAILED").contains(job.status)
                || job.input.path("deleted").asBoolean(false)
                || Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM ai_applications WHERE job_id=?)",
                        Boolean.class, id))) throw new ApiFailure(VERSION_CONFLICT);
        // The row is locked. Merge only validated fields in PostgreSQL so the original media
        // never crosses the wire on a compact retry and cannot be replaced by its payload.
        var patch = json.createObjectNode();
        if (body.path("refreshTarget").asBoolean(false)) {
            var current = current(actor, id);
            if (job.input.has("target") && current.isObject()) patch.set("target", current);
            else if (job.input.has("minutesVersion"))
                patch.put("minutesVersion", current.path("version").asInt(1));
        }
        if (body.has("correctedTranscript")) {
            String text = AiValues.required(body, "correctedTranscript", 12000);
            if (!Set.of("PERSONAL_AUDIO", "MEETING_TRANSCRIPT").contains(job.kind))
                throw new ApiFailure(VALIDATION_FAILED);
            // An explicit regeneration may send the same words. Only an actual
            // edit invalidates the alignment of the original audio.
            if (!text.equals(job.result.path("transcriptText").asString(""))
                    && !text.equals(job.result.path("speech").path("text").asString("")))
                patch.put("correctedTranscript", text);
        }
        writes.checkAiAdmission(actor);
        // A retry cannot replace the original audio. A corrected transcript always wins.
        db.update("""
                UPDATE ai_jobs SET status='PENDING',input=input || ?::jsonb,
                    result='{"clusters":[],"proposals":[]}'::jsonb || CASE WHEN ? THEN NULL
                                WHEN result->'speech' IS NOT NULL THEN jsonb_build_object('speech',result->'speech')
                                WHEN result->>'transcriptText' IS NOT NULL THEN
                                    jsonb_build_object('speech',jsonb_build_object('text',result->>'transcriptText',
                                        'segments',?::jsonb))
                           END,
                    error_code=NULL,attempt=NULL WHERE id=?
                """, patch.toString(), patch.hasNonNull("correctedTranscript")
                        || job.input.hasNonNull("correctedTranscript"),
                        speechSegments(job.result.path("transcript"), true,
                                job.result.path("transcriptText").asString("")).toString(), id);
        return get(actor, id, omitMedia);
    }

    @Transactional
    public void delete(UUID actor, UUID id, boolean original) {
        var job = locked(actor, id, true);
        if (original) {
            // Keep only access references required by a retained review.
            var refs = json.createObjectNode().put("deleted", true);
            for (var key :
                    List.of(
                            "sourceMaterialIds",
                            "feedbackIds",
                            "assetIds",
                            "previousDecisionId",
                            "recordingEpoch",
                            "sketchTarget",
                            "minutesVersion"))
                if (job.input.has(key)) refs.set(key, job.input.get(key));
            db.update(
                    """
                    UPDATE ai_jobs SET input=?::jsonb,attempt=NULL,
                       status=CASE WHEN status='REVIEW' THEN status ELSE 'CANCELED' END,
                       result=CASE WHEN status='REVIEW' THEN result ELSE NULL END WHERE id=?
                    """,
                    refs.toString(),
                    id);
        } else
            db.update(
                    "UPDATE ai_jobs SET result=NULL,status='CANCELED',attempt=NULL,error_code=NULL WHERE id=?",
                    id);
    }

    boolean hasClaimable() {
        // Select the prepared-statement overload even though the lease uses the database clock.
        return !paused && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT 1 " + CLAIMABLE + ")", Boolean.class, new Object[0]));
    }

    @Transactional
    public Work claim() {
        if (paused) return null;
        // Serve each owner's oldest eligible job. After a lease, queue their next turn
        // behind owners already waiting. The lease update below remains the race fence.
        var candidates = db.queryForList("""
                WITH heads AS (
                    SELECT DISTINCT ON (owner_id) id, owner_id, created_at
                    %s
                    ORDER BY owner_id, created_at, id
                )
                SELECT h.id, h.owner_id
                FROM heads h LEFT JOIN ai_jobs j
                  ON j.owner_id=h.owner_id AND j.created_at>now()-interval '30 days' AND j.leased_at IS NOT NULL
                GROUP BY h.id, h.owner_id, h.created_at
                ORDER BY greatest(h.created_at, max(j.leased_at)), h.created_at, h.id
                LIMIT 1
                """.formatted(CLAIMABLE));
        if (candidates.isEmpty()) return null;
        UUID id = (UUID) candidates.getFirst().get("id"),
                actor = (UUID) candidates.getFirst().get("owner_id"),
                token = UUID.randomUUID();
        Job job;
        try {
            job = locked(actor, id);
        } catch (ApiFailure denied) {
            db.update(
                    "UPDATE ai_jobs SET status='FAILED',error_code='SOURCE_UNAVAILABLE',attempt=NULL,result=NULL WHERE id=? AND status IN ('PENDING','RUNNING')",
                    id);
            return null;
        }
        // Only a matching lease from this protocol proves there was no open transfer.
        // A legacy worker can replace attempt without changing result. Fail closed.
        if (job.status.equals("RUNNING") && db.update("""
                    UPDATE ai_jobs SET status='FAILED',error_code='PROVIDER_UNKNOWN',attempt=NULL,
                        result=CASE WHEN result->'speech' IS NOT NULL THEN
                          '{"clusters":[],"proposals":[]}'::jsonb || jsonb_build_object('speech',result->'speech') END
                    WHERE id=? AND status='RUNNING' AND
                        (leased_at IS NULL OR (leased_at < now()-interval '3 minutes'
                         AND (attempt IS NULL OR result->>'claim' IS DISTINCT FROM md5(attempt::text)
                              OR jsonb_exists(result,'transfer'))))
                    """, id) == 1) return null;
        // Old clients expect these two arrays on every non-null result. The current
        // API exposes result only in REVIEW and never returns the internal marker.
        if (db.update(
                        """
                        UPDATE ai_jobs SET status='RUNNING',leased_at=now(),attempt=?,
                            result=coalesce(result,'{}'::jsonb) || '{"clusters":[],"proposals":[]}'::jsonb
                                || jsonb_build_object('claim',md5(?::text))
                        WHERE id=? AND
                        (status='PENDING' OR (status='RUNNING' AND leased_at<now()-interval '3 minutes'))
                        """,
                        token,
                        token,
                        id)
                != 1) return null;
        try {
            authorize(job);
            return new Work(
                    job, token, sources.resolve(actor, job.team, job.meeting, job.input, true));
        } catch (ApiFailure denied) {
            db.update(
                    "UPDATE ai_jobs SET status='FAILED',error_code='SOURCE_UNAVAILABLE',attempt=NULL,result=NULL WHERE id=?",
                    id);
            return null;
        }
    }

    private void checkBeforeTransfer(Work work) {
        var job = locked(work.job.owner, work.job.id, true);
        if (!job.status.equals("RUNNING") || !Boolean.TRUE.equals(db.queryForObject(
                "SELECT attempt=? FROM ai_jobs WHERE id=?", Boolean.class, work.token, job.id))) {
            throw new ApiFailure(FORBIDDEN);
        }
        authorize(job);
    }

    @Transactional
    public UUID beginTransfer(Work work, String operation, String model) {
        requireActive();
        checkBeforeTransfer(work);
        return usage.begin(work.job.kind, operation, model, work.job.id);
    }

    @Transactional
    public void checkpoint(Work work, AudioTranscriber.Transcript speech) {
        checkBeforeTransfer(work);
        var saved = json.createObjectNode().put("text", boundedText(speech.text(), 12000));
        var segments = speechSegments(speech.segments(), false, saved.path("text").asString());
        if (!segments.isEmpty()) saved.set("segments", segments);
        if (db.update("""
                UPDATE ai_jobs SET result=(result-'transfer') || jsonb_build_object('speech',?::jsonb)
                WHERE id=? AND attempt=? AND status='RUNNING' AND result->>'transfer'='TRANSCRIPTION'
                """, saved.toString(), work.job.id, work.token) != 1)
            throw new ApiFailure(FORBIDDEN);
    }

    // The provider and checkpoint use seconds. Public reviews use integer milliseconds.
    // Timing metadata cannot introduce extra text, even in a private checkpoint.
    private ArrayNode speechSegments(JsonNode rows, boolean fromReview, String transcript) {
        var clean = json.createArrayNode();
        if (rows == null || !rows.isArray() || transcript.isBlank()) return clean;
        int remaining = 12000;
        int cursor = 0;
        for (var row : rows) {
            if (clean.size() >= 2000 || remaining == 0) break;
            var start = row.path(fromReview ? "startMs" : "start");
            var end = row.path(fromReview ? "endMs" : "end");
            if (!start.isNumber() || !end.isNumber() || !row.path("text").isString()) continue;
            if (fromReview && (!start.isIntegralNumber() || !end.isIntegralNumber())) continue;
            double scale = fromReview ? 1000.0 : 1.0;
            double a = start.asDouble() / scale, b = end.asDouble() / scale;
            if (!Double.isFinite(a) || !Double.isFinite(b) || a < 0 || b < a
                    || b * 1000 >= Long.MAX_VALUE) continue;
            String part;
            try {
                part = AiValues.field(row, "text", Math.min(remaining, 4000));
            } catch (ApiFailure invalid) {
                continue;
            }
            if (part == null || part.isBlank()) continue;
            int offset = transcript.indexOf(part, cursor);
            if (offset < 0) continue;
            cursor = offset + part.length();
            remaining -= part.codePointCount(0, part.length());
            clean.addObject().put("start", a).put("end", b).put("text", part);
        }
        return clean;
    }

    @Transactional
    @ObservedJob(ObservedJob.Kind.AI)
    public Outcome finish(Work work, JsonNode response, String error) {
        var job = locked(work.job.owner, work.job.id, true);
        if (!job.status.equals("RUNNING")) return null;
        // Never publish a private in-flight marker or partial transcript as a review.
        JsonNode result = null;
        if (error == null) {
            try {
                authorize(job);
                result = review(job, response);
            } catch (RuntimeException invalid) {
                error = "SOURCE_OR_RESULT_INVALID";
            }
        }
        if (error != null && job.result.hasNonNull("speech")) {
            try {
                authorize(job);
                var saved = json.createObjectNode();
                saved.putArray("clusters");
                saved.putArray("proposals");
                result = saved.set("speech", job.result.get("speech"));
            } catch (ApiFailure denied) {
                error = "SOURCE_UNAVAILABLE";
            }
        }
        int completed = db.update(
                "UPDATE ai_jobs SET result=?::jsonb,status=?,error_code=?,attempt=NULL WHERE id=? AND attempt=?",
                result == null ? null : result.toString(),
                error == null ? "REVIEW" : "FAILED",
                error,
                job.id,
                work.token);
        if (completed == 0) return null;
        if (error == null) return Outcome.SUCCESS;
        return switch (error) {
            case "DAILY_API_LIMIT" -> Outcome.DAILY_LIMIT;
            case "PROVIDER_UNCONFIGURED" -> Outcome.UNCONFIGURED;
            default -> Outcome.FAILED;
        };
    }

    private ObjectNode review(Job job, JsonNode response) {
        var result = json.createObjectNode();
        result.putNull("draftId");
        var changes = result.putArray("proposals");
        var blocks = result.putArray("blocks");
        var segments = result.putArray("transcript");
        String transcript = AiValues.field(response, "transcriptText", 12000);
        if (transcript != null) {
            result.put("transcriptText", transcript);
            for (var segment : speechSegments(response.path("segments"), false, transcript)) {
                segments.addObject()
                        .put("startMs", Math.round(segment.path("start").asDouble() * 1000))
                        .put("endMs", Math.round(segment.path("end").asDouble() * 1000))
                        .putNull("speaker")
                        .put("text", segment.path("text").asString());
            }
        }
        var clusters = result.putArray("clusters");
        if (job.input.hasNonNull("fieldAssist")) {
            result.putArray("sourceMaterialIds");
            // These jobs only produce a draft for the active field. No planner mutation is proposed.
            boolean document = "document".equals(job.input.path("fieldAssist").asString(""));
            String value = AiValues.field(response, "fieldSuggestion", document ? 2000 : 12000);
            if (document && "number".equals(job.input.path("editKind").asString(""))) {
                if (value == null || !value.matches("-?[0-9]+(?:\\.[0-9]+)?"))
                    throw new ApiFailure(VALIDATION_FAILED);
                var decimal = new java.math.BigDecimal(value).stripTrailingZeros();
                if (decimal.precision() > 15 || !Double.isFinite(decimal.doubleValue())
                        || (decimal.signum() != 0 && decimal.doubleValue() == 0))
                    throw new ApiFailure(VALIDATION_FAILED);
            }
            if (value == null || value.isBlank()) {
                if (transcript == null) throw new ApiFailure(VALIDATION_FAILED);
            } else result.put("fieldSuggestion",value);
            return result;
        }
        var feedback = AiValues.ids(job.input, "feedbackIds", 100);
        for (var group : response.path("clusters")) {
            var ids = AiValues.ids(group, "feedbackIds", 50);
            if (!ids.isEmpty() && feedback.containsAll(ids) && clusters.size() < 30) {
                var cluster =
                        clusters.addObject().put("label", AiValues.required(group, "label", 120));
                cluster.set("feedbackIds", json.valueToTree(ids));
            }
        }
        result.set(
                "sourceMaterialIds",
                json.valueToTree(AiValues.ids(job.input, "sourceMaterialIds", 30)));
        JsonNode target = job.input.path("target");
        for (var item : response.path("items")) {
            if (target.isObject() && !changes.isEmpty()) break;
            String resource =
                    job.team != null
                            ? "MEETING_DRAFT"
                            : target.path("resource").asString(item.path("resource").asString(""));
            if (!Set.of("TASK", "EVENT", "ROUTINE", "REFLECTION", "MEETING_DRAFT")
                            .contains(resource)
                    || (job.team == null && resource.equals("MEETING_DRAFT")))
                throw new ApiFailure(VALIDATION_FAILED);
            var after = json.createObjectNode();
            for (String k :
                    List.of(
                            "note",
                            "plannedDate",
                            "dueAt",
                            "startsAt",
                            "repeat",
                            "isCompleted",
                            "routineStatus")) {
                if (item.hasNonNull(k)
                        && (!item.path(k).isString() || !item.path(k).asString("").isBlank()))
                    after.set(k, item.get(k));
                else if (target.hasNonNull(k)) after.set(k, target.get(k));
                else after.putNull(k);
            }
            if (after.path("note").isNull() && target.hasNonNull("memo"))
                after.set("note", target.get("memo"));
            after.put("title", AiValues.required(item, "title", 120));
            if (MINUTES.contains(job.input.path("sketchTarget").asString(job.kind))) {
                after.put("decision", AiValues.field(item, "decision", 1000));
            }
            boolean remove =
                    target.isObject()
                            && Set.of("TASK", "EVENT").contains(resource)
                            && item.path("action").asString("").equals("REMOVE");
            var proposal =
                    changes.addObject()
                            .put("id", UUID.randomUUID().toString())
                            .put("resource", resource)
                            .put(
                                    "action",
                                    remove ? "REMOVE" : target.isObject() ? "UPDATE" : "CREATE");
            String quote=AiValues.field(item,"evidence",400);
            if (quote!=null && !quote.isBlank() && (job.input.path("text").asString("").contains(quote)
                    || (transcript!=null && transcript.contains(quote))
                    || job.input.path("sources").valueStream().anyMatch(s->s.path("body").asString("").contains(quote))))
                proposal.put("evidence",quote);
            proposal.set("before", target.isObject() ? target : json.nullNode());
            proposal.set("after", after);
            proposal.set("resourceId", target.has("id") ? target.get("id") : json.nullNode());
            proposal.set(
                    "expectedVersion",
                    target.has("version")
                            ? target.get("version")
                            : job.input.has("minutesVersion")
                                    ? job.input.get("minutesVersion")
                                    : json.nullNode());
            var needs = proposal.putArray("needsConfirmation");
            if (remove) needs.add("SCOPE");
            for (var flag : item.path("needsConfirmation"))
                if (Set.of("DATE", "TIME", "SCOPE", "ASSIGNEE", "CONFLICT")
                        .contains(flag.asString(""))) needs.add(flag.asString());
            if (resource.equals("EVENT") && !after.hasNonNull("startsAt")) needs.add("TIME");
            if (resource.equals("REFLECTION") && !after.hasNonNull("plannedDate"))
                needs.add("DATE");
            if (job.team != null)
                blocks.addObject()
                        .put("title", after.get("title").asString())
                        .put("body", after.path("note").asString(""))
                        .putNull("speakerNotes");
        }
        if (changes.isEmpty() && clusters.isEmpty()) throw new ApiFailure(VALIDATION_FAILED);
        return result;
    }

    // One snapshot, including applications with no changes and repeated resource IDs.
    private List<Application> applications(UUID job, UUID selected) {
        return db.query(
                """
                SELECT a.id, a.applied_at, a.undone_at,
                       coalesce(array_agg(c.resource_id ORDER BY c.resource_id,c.change_id)
                           FILTER (WHERE c.change_id IS NOT NULL), '{}'::uuid[]) AS resources,
                       coalesce(array_agg(c.change_id ORDER BY c.resource_id,c.change_id)
                           FILTER (WHERE c.change_id IS NOT NULL), '{}'::uuid[]) AS changes
                FROM ai_applications a
                LEFT JOIN ai_applied_changes c ON c.job_id=a.job_id AND c.application_id=a.id
                WHERE a.job_id=? AND (?::uuid IS NULL OR a.id=?)
                GROUP BY a.id
                ORDER BY a.applied_at, a.id
                """,
                (r, n) -> new Application(
                        r.getObject("id", UUID.class),
                        job,
                        List.of((UUID[]) r.getArray("resources").getArray()),
                        List.of((UUID[]) r.getArray("changes").getArray()),
                        r.getTimestamp("applied_at").toInstant(),
                        r.getTimestamp("undone_at") == null ? null : r.getTimestamp("undone_at").toInstant()),
                job, selected, selected);
    }

    @Transactional
    public Applied apply(UUID actor, UUID jobId, UUID key, JsonNode body) {
        var job = locked(actor, jobId, true);
        authorize(job);
        UUID application = UUID.randomUUID();
        var replay =
                writes.claimSingle(actor, "applyAiSelection", key, jobId + "/" + body, application);
        if (replay.isPresent()) return new Applied(findApplication(jobId, replay.get()), false);
        var items = body.path("items");
        if (!job.status.equals("REVIEW")
                || !items.isArray()
                || items.isEmpty()
                || items.size() > 50) throw new ApiFailure(VALIDATION_FAILED);
        db.update("INSERT INTO ai_applications(id,job_id) VALUES(?,?)", application, jobId);
        String docKind = job.input.path("sketchTarget").asString(job.kind);
        int minutesVersion = MINUTES.contains(docKind) ? db.queryForObject(
                "SELECT coalesce(minutes_head,?) FROM ai_jobs WHERE id=?",Integer.class,job.input.path("minutesVersion").asInt(1),jobId) : 0;
        for (var selection : items) {
            UUID change = AiValues.id(selection, "changeId");
            var p =
                    job.result
                            .path("proposals")
                            .valueStream()
                            .filter(v -> v.path("id").asString().equals(String.valueOf(change)))
                            .findFirst()
                            .orElseThrow(() -> new ApiFailure(VALIDATION_FAILED));
            if (!Objects.equals(
                            p.path("expectedVersion").asInt(0),
                            selection.path("expectedVersion").asInt(0))
                    || !db.queryForList(
                                    "SELECT change_id FROM ai_applied_changes WHERE job_id=? AND change_id=?",
                                    jobId,
                                    change)
                            .isEmpty()) throw new ApiFailure(VERSION_CONFLICT);
            var value = p.path("after").deepCopy();
            var edited = selection.path("editedValue");
            if (!p.path("needsConfirmation").isEmpty() && (!edited.isObject() || !selection.path("confirmed").asBoolean(false)))
                throw new ApiFailure(VALIDATION_FAILED);
            if (edited.isObject()) ((ObjectNode) value).setAll((ObjectNode) edited);
            if (!value.hasNonNull("title")) throw new ApiFailure(VALIDATION_FAILED);
            String resource = p.get("resource").asString();
            var edit =
                    p.path("action").asString().equals("REMOVE")
                            ? planner.remove(actor, resource, p.path("before"))
                            : job.team == null
                                    ? planner.apply(
                                            actor, resource, value, p.path("before"), change)
                                    : meetings.apply(
                                            job.team,
                                            job.meeting,
                                            actor,
                                            docKind,
                                            value,
                                            minutesVersion,
                                            change,
                                            AiValues.ids(job.input, "sourceMaterialIds", 30));
            if (MINUTES.contains(docKind)) minutesVersion = edit.version();
            db.update(
                    "INSERT INTO ai_applied_changes VALUES(?,?,?,?,?,?,?::jsonb)",
                    jobId,
                    change,
                    application,
                    resource,
                    edit.id(),
                    edit.version(),
                    edit.previous().toString());
        }
        if(MINUTES.contains(docKind)) db.update("UPDATE ai_jobs SET minutes_head=? WHERE id=?",minutesVersion,jobId);
        return new Applied(findApplication(jobId, application), true);
    }

    private Application findApplication(UUID job, UUID id) {
        if (id == null) throw new ApiFailure(NOT_FOUND);
        return applications(job, id).stream()
                .findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    @Transactional
    public Application undo(UUID actor, UUID id, UUID app, UUID key) {
        var job = locked(actor, id, true);
        var application = findApplication(id, app);
        writes.claimSingle(actor, "undoAiApplication", key, id + "/" + app, app);
        if (application.undoneAt != null) return application;
        var rows =
                db.queryForList(
                        "SELECT * FROM ai_applied_changes WHERE application_id=? ORDER BY after_version DESC",
                        app);
        int restoredVersion = 0;
        String kind = job.input.path("sketchTarget").asString(job.kind);
        if(MINUTES.contains(kind)) {
            UUID latest=db.queryForObject("""
                    SELECT c.application_id FROM ai_applied_changes c JOIN ai_applications a ON a.id=c.application_id
                    WHERE c.job_id=? AND a.undone_at IS NULL ORDER BY c.after_version DESC LIMIT 1
                    """,UUID.class,id);
            if(!app.equals(latest)) throw new ApiFailure(VERSION_CONFLICT);
            restoredVersion=db.queryForObject("SELECT minutes_head FROM ai_jobs WHERE id=?",Integer.class,id);
        }
        for (var row : rows) {
            UUID resource = (UUID) row.get("resource_id");
            int version = (int) row.get("after_version");
            var before = tree(row.get("previous").toString());
            if (job.team == null)
                planner.undo(actor, (String) row.get("resource"), resource, version, before);
            else {
                meetings.undo(
                        job.team,
                        job.meeting,
                        actor,
                        kind,
                        resource,
                        restoredVersion == 0 ? version : restoredVersion,
                        before);
                if (MINUTES.contains(kind) && !before.isNull())
                    restoredVersion = meetings.minutesVersion(job.team, job.meeting, actor);
            }
        }
        if(MINUTES.contains(kind)) db.update("UPDATE ai_jobs SET minutes_head=? WHERE id=?",meetings.minutesVersion(job.team,job.meeting,actor),id);
        db.update("UPDATE ai_applications SET undone_at=now() WHERE id=?", app);
        return findApplication(id, app);
    }
}

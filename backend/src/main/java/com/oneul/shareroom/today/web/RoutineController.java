package com.oneul.shareroom.today.web;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.today.application.Reflections;
import com.oneul.shareroom.today.application.Routines;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.boundedText;
import static com.oneul.shareroom.api.ApiRequest.expectedVersion;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.today.domain.PlannerChanges.date;
import static com.oneul.shareroom.today.web.PlannerController.response;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.OK;

@RestController
@RequestMapping("/api/planner")
class RoutineController {
    private static final Set<String> CHANGE_FIELDS = Set.of("expectedVersion", "status", "position", "quantity", "progressMemo");
    private final Routines routines;
    private final Reflections reflections;

    RoutineController(Routines routines, Reflections reflections) {
        this.routines = routines;
        this.reflections = reflections;
    }

    @GetMapping("/routine-templates")
    ResponseEntity<Routines.TemplateList> templates(@AuthenticationPrincipal AccountOidcUser user) {
        return response(OK).body(routines.templates(accountId(user)));
    }

    @PostMapping("/routine-templates")
    ResponseEntity<Routines.Template> create(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        requireObjectSize(body, 2);
        var items = body.path("items");
        if (!items.isArray() || items.isEmpty() || items.size() > 40) throw new ApiFailure(VALIDATION_FAILED);
        var parsed = new ArrayList<Routines.Item>();
        for (var item : items) {
            requireObjectSize(item, item.has("remindAtStart") ? 6 : 5);
            if (!item.path("id").isNull()) throw new ApiFailure(VALIDATION_FAILED);
            String time = startTime(item);
            parsed.add(new Routines.Item(null, requiredText(stringValue(item.path("title")), 120),
                    enumValue(Routines.Repeat.class, item.path("repeat")), time, quantity(item.path("quantity")),
                    item.has("remindAtStart") ? reminder(item, time) : null));
        }
        var created = routines.create(accountId(user), parseUuid(key), requiredText(stringValue(body.path("title")), 120), parsed);
        return response(created.created() ? CREATED : OK).body(created.template());
    }

    @PutMapping("/routine-templates/{templateId}/items/{itemId}/reminder")
    ResponseEntity<Routines.Template> reminder(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String templateId, @PathVariable String itemId, @RequestBody JsonNode body) {
        requireObjectSize(body, 3);
        String time = startTime(body);
        return response(OK).body(routines.setReminder(accountId(user), parseUuid(templateId), parseUuid(itemId),
                expectedVersion(body), time, reminder(body, time)));
    }

    private static String startTime(JsonNode item) {
        String time = nullableText(item.path("startsLocalTime"), 5);
        if (time != null && !time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) throw new ApiFailure(VALIDATION_FAILED);
        return time;
    }

    private static boolean reminder(JsonNode item, String time) {
        var enabled = item.path("remindAtStart");
        if (!enabled.isBoolean() || (enabled.asBoolean() && time == null)) throw new ApiFailure(VALIDATION_FAILED);
        return enabled.asBoolean();
    }

    @PutMapping("/routine-default")
    ResponseEntity<Routines.Selection> setDefault(@AuthenticationPrincipal AccountOidcUser user, @RequestBody JsonNode body) {
        return response(OK).body(routines.setDefault(accountId(user), templateId(body)));
    }

    @GetMapping("/days/{day}/routine")
    ResponseEntity<?> routine(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String day,
            @RequestParam MultiValueMap<String, String> parameters) {
        var owner = accountId(user);
        var requested = date(day);
        var include = parameters.get("includeTemplates");
        if (include == null) return response(OK).body(routines.day(owner, requested));
        if (!include.equals(List.of("1"))) throw new ApiFailure(VALIDATION_FAILED);
        return response(OK).body(routines.dayWithTemplates(owner, requested));
    }

    @PutMapping("/days/{day}/routine")
    ResponseEntity<Routines.Day> prepare(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String day,
            @RequestBody JsonNode body) {
        return response(OK).body(routines.prepare(accountId(user), date(day), templateId(body)));
    }

    @PatchMapping("/days/{day}/routine-entries/{entryId}")
    ResponseEntity<Routines.Entry> update(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String day,
            @PathVariable String entryId, @RequestBody JsonNode body) {
        if (!body.isObject() || body.size() < 2 || !CHANGE_FIELDS.containsAll(body.propertyNames())) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var position = body.get("position");
        if (position != null && (!position.isIntegralNumber() || !position.canConvertToInt() || position.asInt() < 0)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var change = new Routines.Change(expectedVersion(body), null, body.has("status") ? enumValue(Routines.Status.class, body.get("status")) : null,
                position == null ? null : position.asInt(), body.has("quantity"), body.has("quantity") ? quantity(body.get("quantity")) : null,
                body.has("progressMemo"), body.has("progressMemo") ? nullableText(body.get("progressMemo"), 1000) : null);
        return response(OK).body(routines.update(accountId(user), date(day), parseUuid(entryId), change));
    }

    @GetMapping("/reflections/{day}")
    ResponseEntity<Reflections.Reflection> reflection(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String day) {
        return response(OK).body(reflections.get(accountId(user), date(day)));
    }

    @GetMapping("/reflections/{day}/candidates")
    ResponseEntity<Reflections.View> candidates(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String day) {
        return response(OK).body(reflections.view(accountId(user), date(day)));
    }

    @PutMapping("/reflections/{day}")
    ResponseEntity<Reflections.Reflection> save(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String day,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        requireObjectSize(body, body.has("scheduleIds") ? 4 : 3);
        var schedules = body.path("scheduleIds");
        var selection = new ArrayList<UUID>();
        if (!schedules.isMissingNode()) {
            if (!schedules.isArray() || schedules.size() > 50) throw new ApiFailure(VALIDATION_FAILED);
            for (var schedule : schedules) {
                UUID id = parseUuid(stringValue(schedule));
                if (selection.contains(id)) throw new ApiFailure(VALIDATION_FAILED);
                selection.add(id);
            }
        }
        var moves = body.path("moveTasks");
        if (!moves.isArray() || moves.size() > 50) throw new ApiFailure(VALIDATION_FAILED);
        var list = new ArrayList<Reflections.Move>();
        var ids = new HashSet<UUID>();
        for (var move : moves) {
            requireObjectSize(move, 2);
            UUID id = parseUuid(stringValue(move.path("taskId")));
            if (!ids.add(id)) throw new ApiFailure(VALIDATION_FAILED);
            list.add(new Reflections.Move(id, expectedVersion(move)));
        }
        var plan = new Reflections.Plan(nullableText(body.path("note"), 1000), date(stringValue(body.path("targetDate"))), list,
                schedules.isMissingNode() ? null : selection);
        return response(OK).body(reflections.save(accountId(user), date(day), parseUuid(key), plan));
    }

    @GetMapping("/weeks/{day}")
    ResponseEntity<Reflections.Week> week(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String day) {
        return response(OK).body(reflections.week(accountId(user), date(day)));
    }

    private static UUID templateId(JsonNode body) {
        requireObjectSize(body, 1);
        var field = body.path("templateId");
        return field.isNull() ? null : parseUuid(stringValue(field));
    }

    private static String nullableText(JsonNode value, int max) {
        return value.isNull() ? null : boundedText(stringValue(value), max);
    }

    private static String quantity(JsonNode value) {
        return value.isNull() ? null : requiredText(stringValue(value), 160);
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, JsonNode field) {
        try {
            return Enum.valueOf(type, stringValue(field));
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }
}

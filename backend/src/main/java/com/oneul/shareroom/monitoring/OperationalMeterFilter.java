package com.oneul.shareroom.monitoring;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("metrics")
class OperationalMeterFilter implements MeterFilter {
    private static final String HTTP = "http.server.requests";
    private static final Set<String> METERS = Set.of(HTTP, "hikaricp.connections.pending",
            "shareroom.push.backlog", "shareroom.push.oldest.delay", "shareroom.ai.jobs.completed",
            "shareroom.write.admissions", "shareroom.write.usage",
            "shareroom.ai.backlog", "shareroom.ai.oldest.delay", "shareroom.push.interaction.unconfirmed",
            "shareroom.push.interaction.expired.pending",
            "shareroom.push.interaction.no.device", "shareroom.push.worker.last.success", "shareroom.push.results",
            "shareroom.push.worker.skips", "shareroom.push.worker.failures",
            "shareroom.incident.spool.failures", "shareroom.incident.relay.retries", "shareroom.incident.relay.delay");
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    private static final List<String> API_GROUPS =
            List.of("teams", "planner", "ai", "push", "support", "billing", "me", "csrf");

    @Override
    public Meter.Id map(Meter.Id id) {
        if (!HTTP.equals(id.getName())) return id;
        String method = id.getTag("method");
        String status = id.getTag("status");
        return id.replaceTags(List.of(Tag.of("route", route(id.getTag("uri"))),
                Tag.of("method", method != null && METHODS.contains(method) ? method : "OTHER"),
                Tag.of("status", status != null && status.matches("[1-5][0-9][0-9]") ? status : "UNKNOWN")));
    }

    @Override
    public MeterFilterReply accept(Meter.Id id) {
        return METERS.contains(id.getName()) ? MeterFilterReply.NEUTRAL : MeterFilterReply.DENY;
    }

    private static String route(String uri) {
        if (uri == null) return "other";
        if (uri.equals("/actuator/prometheus")) return "scrape";
        if (uri.equals("/actuator/health")) return "health";
        for (String group : API_GROUPS) {
            if (uri.equals("/api/" + group) || uri.startsWith("/api/" + group + "/")) return group;
        }
        if (uri.startsWith("/api/")) return "api_other";
        if (uri.startsWith("/oauth2/") || uri.startsWith("/login/oauth2/")) return "login";
        return "other";
    }
}

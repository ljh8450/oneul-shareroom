package com.oneul.shareroom.incident;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class GitHubIssues {
    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}");
    private static final Base64.Encoder URL_BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final String JWT_HEADER = encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private static final byte[] RSA_IDENTIFIER = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48,
            (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00};
    private final URI origin;
    private final String repository;
    private final long appId;
    private final long installationId;
    private final PrivateKey key;
    private final HttpClient client;
    private final ObjectMapper json;
    private final Clock clock;
    private final String assignee;
    private InstallationToken token;

    GitHubIssues(URI origin, String repository, long appId, long installationId, PrivateKey key,
            HttpClient client, ObjectMapper json, Clock clock) {
        this(origin, repository, appId, installationId, key, client, json, clock, null);
    }

    GitHubIssues(URI origin, String repository, long appId, long installationId, PrivateKey key,
            HttpClient client, ObjectMapper json, Clock clock, String assignee) {
        if (assignee != null && !assignee.matches("[A-Za-z0-9][A-Za-z0-9-]{0,38}")) {
            throw new IllegalArgumentException("Invalid GitHub incident assignee");
        }
        this.assignee = assignee;
        if (!REPOSITORY.matcher(repository).matches() || repository.endsWith("/.") || repository.endsWith("/..")
                || appId < 1 || installationId < 1) throw new IllegalArgumentException("Invalid GitHub App configuration");
        this.origin = origin;
        this.repository = repository;
        this.appId = appId;
        this.installationId = installationId;
        this.key = key;
        this.client = client;
        this.json = json;
        this.clock = clock;
    }

    Result create(IncidentData.View incident) throws InterruptedException {
        try {
            var bearer = installationToken();
            var payload = payload(incident);
            var response = send("/repos/" + repository + "/issues", bearer, payload);
            if (response.statusCode() == 201) {
                var issue = read(response.body());
                return issue == null ? uncertain("CREATE_RESPONSE_INVALID") : linked(issue);
            }
            return responseFailure(response, true);
        } catch (Preflight failed) {
            return failed.result;
        } catch (IOException lost) {
            // The request may have reached GitHub even when the local client received no response.
            return uncertain("CREATE_RESPONSE_LOST");
        }
    }

    Result reconcile(IncidentData.Claim claim) throws InterruptedException {
        try {
            var bearer = installationToken();
            JsonNode match = null;
            String since = java.net.URLEncoder.encode(claim.firstAttemptAt().minusSeconds(120).toString(), StandardCharsets.UTF_8);
            for (int page = 1; page <= 5; page++) {
                var response = send("/repos/" + repository + "/issues?state=all&sort=created&direction=desc&per_page=100&since="
                        + since + "&page=" + page, bearer, null);
                if (response.statusCode() != 200) return responseFailure(response, false);
                var items = read(response.body());
                if (items == null || !items.isArray()) return uncertain("LOOKUP_RESPONSE_INVALID");
                for (var issue : items) {
                    if (issue.has("pull_request") || issue.path("performed_via_github_app").path("id").asLong(0) != appId
                            || !issue.path("body").asString("").contains(marker(claim.incident().id()))) continue;
                    long number = issue.path("number").asLong(0);
                    if (number < 1 || (match != null && match.path("number").asLong(0) != number)) return uncertain("LOOKUP_MULTIPLE_MATCHES");
                    match = issue;
                }
                if (response.headers().firstValue("Link").stream().noneMatch(value -> value.contains("rel=\"next\""))) {
                    return match != null ? linked(match) : uncertain("LOOKUP_NOT_FOUND");
                }
            }
            return uncertain("LOOKUP_PAGE_LIMIT");
        } catch (Preflight failed) {
            return failed.result;
        } catch (IOException lost) {
            return new Result(Outcome.RETRY, null, "LOOKUP_NETWORK", null);
        }
    }

    private Map<String, Object> payload(IncidentData.View incident) {
        String title = "fix: " + incident.environment() + " " + incident.component() + " 운영 장애";
        String body = """
                        ## 배경

                        - 환경 · %s
                        - 장애 유형 · %s
                        - 구성 요소 · %s
                        - 영향 범위 · %s
                        - 탐지 시각 · %s
                        - %s

                        ## 완료 기준

                        - [ ] 영향 경로가 복구됐는지 확인한다.
                        - [ ] 운영 기록에 복구 결과를 남긴다.
                        """.formatted(incident.environment(), incident.kind(), incident.component(), incident.impact(),
                        incident.detectedAt(), marker(incident.id()));
        return assignee == null ? Map.of("title", title, "body", body)
                : Map.of("title", title, "body", body, "assignees", List.of(assignee));
    }

    private static String marker(UUID id) { return "추적 키 `" + id + "`"; }

    private String installationToken() throws InterruptedException, Preflight {
        if (token != null && token.expiresAt().isAfter(clock.instant().plusSeconds(60))) return token.value();
        var appToken = jwt();
        HttpResponse<String> response;
        try {
            response = send("/app/installations/" + installationId + "/access_tokens", appToken,
                    Map.of("repositories", List.of(repository.substring(repository.indexOf('/') + 1)),
                            "permissions", Map.of("issues", "write")));
        } catch (IOException unavailable) {
            throw new Preflight(new Result(Outcome.RETRY, null, "TOKEN_NETWORK", null));
        }
        if (response.statusCode() != 201) throw new Preflight(responseFailure(response, false));
        var body = read(response.body());
        try {
            if (body == null || body.path("token").asString("").isBlank()) throw new IllegalArgumentException();
            token = new InstallationToken(body.path("token").asString(), Instant.parse(body.path("expires_at").asString()));
            return token.value();
        } catch (RuntimeException invalid) {
            throw new Preflight(new Result(Outcome.RETRY, null, "TOKEN_RESPONSE_INVALID", null));
        }
    }

    private HttpResponse<String> send(String path, String bearer, Map<String, ?> body) throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(12))
                .header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2026-03-10")
                .header("Authorization", "Bearer " + bearer);
        if (body != null) builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Result responseFailure(HttpResponse<String> response, boolean creating) {
        int status = response.statusCode();
        var headers = response.headers();
        boolean exhausted = headers.firstValue("X-RateLimit-Remaining").filter("0"::equals).isPresent();
        var retryAfter = headers.firstValue("Retry-After");
        boolean secondary = status == 403 && response.body().toLowerCase(java.util.Locale.ROOT).contains("secondary rate limit");
        if (status == 429 || (status == 403 && (retryAfter.isPresent() || exhausted || secondary))) {
            Instant now = clock.instant();
            long delay = number(retryAfter.orElse(null));
            long reset = exhausted ? number(headers.firstValue("X-RateLimit-Reset").orElse(null)) : 0;
            Instant when = delay > 0 ? now.plusSeconds(delay) : now.plusSeconds(60);
            if (reset > now.getEpochSecond()) when = later(when, Instant.ofEpochSecond(reset).plusSeconds(1));
            return new Result(Outcome.RATE_LIMIT, null, "GITHUB_RATE_LIMIT", when);
        }
        if (status == 401) token = null;
        if (status >= 500 || status == 408 || status >= 300 && status < 400) {
            return new Result(creating ? Outcome.UNCERTAIN : Outcome.RETRY, null, "GITHUB_HTTP_" + status, null);
        }
        return new Result(Outcome.REJECTED, null, "GITHUB_HTTP_" + status, null);
    }

    private Result linked(JsonNode issue) {
        long number = issue.path("number").asLong(0);
        if (number < 1) return uncertain("ISSUE_NUMBER_INVALID");
        String error = null;
        if (assignee != null) {
            boolean assigned = false;
            for (var account : issue.path("assignees")) {
                if (assignee.equalsIgnoreCase(account.path("login").asString(""))) {
                    assigned = true;
                    break;
                }
            }
            if (!assigned) error = "GITHUB_ASSIGNEE_NOT_APPLIED";
        }
        return new Result(Outcome.LINKED, new Link(number, "https://github.com/" + repository + "/issues/" + number), error, null);
    }

    private static Result uncertain(String code) { return new Result(Outcome.UNCERTAIN, null, code, null); }

    private static Instant later(Instant a, Instant b) { return a.isAfter(b) ? a : b; }

    private static long number(String value) {
        if (value == null || !value.matches("[0-9]{1,12}")) return 0;
        return Long.parseLong(value);
    }

    private JsonNode read(String body) {
        try {
            return json.readTree(body);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private String jwt() throws Preflight {
        Instant now = clock.instant();
        try {
            String claims = json.writeValueAsString(Map.of("iss", Long.toString(appId),
                    "iat", now.minusSeconds(60).getEpochSecond(), "exp", now.plusSeconds(480).getEpochSecond()));
            String input = JWT_HEADER + "." + encode(claims.getBytes(StandardCharsets.UTF_8));
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(key);
            signer.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + encode(signer.sign());
        } catch (GeneralSecurityException invalid) {
            throw new Preflight(new Result(Outcome.REJECTED, null, "GITHUB_SIGNING_FAILED", null));
        }
    }

    static PrivateKey privateKey(String pem) throws GeneralSecurityException {
        boolean pkcs1 = pem.contains("-----BEGIN RSA PRIVATE KEY-----");
        byte[] encoded = Base64.getDecoder().decode(pem.replaceAll("-----[^-]+-----|\\s+", ""));
        if (pkcs1) {
            var sequence = new ByteArrayOutputStream();
            sequence.writeBytes(new byte[] {2, 1, 0});
            sequence.writeBytes(RSA_IDENTIFIER);
            sequence.writeBytes(der(4, encoded));
            encoded = der(0x30, sequence.toByteArray());
        }
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(encoded));
    }

    private static byte[] der(int type, byte[] content) {
        var bytes = new ByteArrayOutputStream();
        bytes.write(type);
        int length = content.length;
        if (length < 128) bytes.write(length);
        else {
            int octets = (32 - Integer.numberOfLeadingZeros(length) + 7) / 8;
            bytes.write(128 | octets);
            for (int shift = (octets - 1) * 8; shift >= 0; shift -= 8) bytes.write(length >>> shift & 255);
        }
        bytes.writeBytes(content);
        return bytes.toByteArray();
    }

    private static String encode(byte[] input) { return URL_BASE64.encodeToString(input); }

    enum Outcome { LINKED, RETRY, RATE_LIMIT, REJECTED, UNCERTAIN }
    record Link(long number, String url) {}
    record Result(Outcome outcome, Link link, String error, Instant retryAt) {}
    private record InstallationToken(String value, Instant expiresAt) {}
    private static final class Preflight extends Exception {
        private final Result result;
        private Preflight(Result result) { this.result = result; }
    }
}

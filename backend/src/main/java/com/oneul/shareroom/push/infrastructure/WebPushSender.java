package com.oneul.shareroom.push.infrastructure;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.push.domain.PushKeys;
import com.oneul.shareroom.push.infrastructure.ReminderJobs.Delivery;

import tools.jackson.databind.ObjectMapper;

public final class WebPushSender {
    private static final Set<String> PROVIDERS = Set.of("fcm.googleapis.com", "updates.push.services.mozilla.com");
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final String JWT_HEADER = BASE64.encodeToString(ascii("{\"typ\":\"JWT\",\"alg\":\"ES256\"}"));
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    private final WebPushEncoding encoding;
    private final PrivateKey signingKey;
    private final String applicationKey;
    private final String subject;
    private final ObjectMapper json;
    private final Clock clock;
    private final Transport transport;

    WebPushSender(String publicKey, String privateKey, String subject, ObjectMapper json, Clock clock,
            Transport transport) {
        try {
            if (publicKey.contains("=") || !validSubject(subject)) {
                throw new IllegalArgumentException();
            }
            encoding = new WebPushEncoding();
            signingKey = encoding.privateKey(PushKeys.decode(privateKey));
            var verification = Signature.getInstance("SHA256withECDSAinP1363Format");
            verification.initVerify(encoding.publicKey(PushKeys.decode(publicKey)));
            byte[] challenge = ascii("Web Push VAPID key check");
            verification.update(challenge);
            if (!verification.verify(WebPushEncoding.sign(signingKey, challenge))) {
                throw new IllegalArgumentException();
            }
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new IllegalStateException("Configure a matching Web Push VAPID key pair and contact URI");
        }
        this.applicationKey = publicKey;
        this.subject = subject;
        this.json = json;
        this.clock = clock;
        this.transport = transport;
    }

    public Result send(Delivery delivery, BooleanSupplier holdsLease) throws InterruptedException {
        return send(delivery, null, holdsLease);
    }

    private static String roleMessage(String role, String fallback) {
        if ("LEADER".equals(role)) return "팀장 준비 · 진행 순서와 준비 상태를 확인하세요.";
        if ("MEMBER".equals(role)) return "멤버 준비 · 회차 자료와 내 담당 항목을 확인하세요.";
        return fallback;
    }

    public Result send(Delivery delivery, String role, BooleanSupplier holdsLease) throws InterruptedException {
        String tag = "meeting-" + delivery.meetingId() + "-" + delivery.revision();
        String url = "/teams/" + delivery.teamId() + "/meetings/" + delivery.meetingId();
        return send(new Subscription(delivery.endpoint(), delivery.p256dh(), delivery.auth()),
                new Payload("오늘, 공유함", roleMessage(role, "회차가 곧 시작돼요."), tag, url), delivery.startsAt(), "MEETING_STARTED",
                holdsLease);
    }

    public Result sendPersonal(Subscription subscription, java.util.UUID id, Instant expiresAt, BooleanSupplier authorized)
            throws InterruptedException {
        return send(subscription, new Payload("오늘, 공유함", "개인 일정 알림이에요.", "personal-"+id,
                "/personal-reminders/"+id), expiresAt, "EXPIRED", authorized);
    }

    public Result sendNotice(Subscription subscription, String tag, Instant expiresAt, BooleanSupplier authorized)
            throws InterruptedException {
        return sendNotice(subscription, tag, expiresAt, null, authorized);
    }

    public Result sendNotice(Subscription subscription, String tag, Instant expiresAt, String role, BooleanSupplier authorized)
            throws InterruptedException {
        return send(subscription, new Payload("오늘, 공유함", roleMessage(role, "새 알림이 도착했어요."), tag, "/inbox"), expiresAt,
                "NOTICE_EXPIRED", authorized);
    }

    private Result send(Subscription subscription, Payload message, Instant expiresAt, String expiredCode,
            BooleanSupplier authorized) throws InterruptedException {
        URI endpoint = providerEndpoint(subscription.endpoint());
        if (endpoint == null) return new Result(Outcome.REJECTED, "PROVIDER_NOT_ALLOWED", null);
        byte[] payload = json.writeValueAsBytes(message);
        try {
            byte[] encrypted = encoding.encrypt(PushKeys.decode(subscription.p256dh()), PushKeys.decode(subscription.auth()),
                    payload);
            String authorization = authorization(endpoint);
            if (!authorized.getAsBoolean()) {
                return new Result(Outcome.CLAIM_LOST, null, null);
            }
            Duration remaining = Duration.between(clock.instant(), expiresAt);
            if (remaining.isNegative() || remaining.isZero()) {
                return new Result(Outcome.EXPIRED, expiredCode, null);
            }
            // Topic has a 32-character limit. The payload also carries the stable browser notification tag.
            String topic = BASE64.encodeToString(Arrays.copyOf(ApiRequest.sha256(message.tag()), 24));
            Duration timeout = remaining.compareTo(REQUEST_TIMEOUT) < 0 ? remaining : REQUEST_TIMEOUT;
            var payloadRequested = new AtomicBoolean();
            var body = HttpRequest.BodyPublishers.ofByteArray(encrypted);
            var request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                    .header("Authorization", authorization)
                    .header("Content-Encoding", "aes128gcm")
                    .header("Content-Type", "application/octet-stream")
                    .header("TTL", Long.toString(remaining.toSeconds()))
                    .header("Topic", topic)
                    .POST(HttpRequest.BodyPublishers.fromPublisher(subscriber -> {
                        payloadRequested.set(true);
                        body.subscribe(subscriber);
                    }, body.contentLength())).build();
            try {
                return classify(transport.post(request));
            } catch (ConnectException | HttpConnectTimeoutException | UnknownHostException connection) {
                // A later connection error cannot disprove an earlier send of this payload.
                // Only a typed establishment failure before any subscription is known unsent.
                if (payloadRequested.get()) throw connection;
                return new Result(Outcome.RETRY, "CONNECTION_FAILED", null);
            }
        } catch (GeneralSecurityException invalid) {
            return new Result(Outcome.REJECTED, "INVALID_SUBSCRIPTION_KEYS", null);
        } catch (IOException failed) {
            return new Result(Outcome.RETRY, "NETWORK_ERROR", null);
        }
    }

    private String authorization(URI endpoint) throws GeneralSecurityException {
        String audience = "https://" + endpoint.getHost().toLowerCase(Locale.ROOT);
        long expires = clock.instant().plus(Duration.ofHours(1)).getEpochSecond();
        String data = JWT_HEADER + "." + BASE64.encodeToString(json.writeValueAsBytes(new VapidClaims(
                audience, expires, subject)));
        return "vapid t=" + data + "." + BASE64.encodeToString(WebPushEncoding.sign(signingKey, ascii(data)))
                + ", k=" + applicationKey;
    }

    private static Result classify(Response response) {
        int status = response.status();
        String error = "HTTP_" + status;
        return switch (status) {
            case 404, 410 -> new Result(Outcome.GONE, error, null);
            case 408, 429 -> new Result(Outcome.RETRY, error, response.retryAfter());
            default -> {
                if (status >= 200 && status < 300) {
                    yield new Result(Outcome.ACCEPTED, null, null);
                }
                if (status >= 500 && status < 600) {
                    yield new Result(Outcome.RETRY, error, response.retryAfter());
                }
                yield new Result(Outcome.REJECTED, error, null);
            }
        };
    }

    private static URI providerEndpoint(String raw) {
        URI uri = parseUri(raw);
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            return null;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return PROVIDERS.contains(host) || host.endsWith(".push.apple.com") || host.endsWith(".notify.windows.com")
                ? uri : null;
    }

    private static boolean validSubject(String subject) {
        URI uri = parseUri(subject);
        if (uri == null || uri.getRawFragment() != null) {
            return false;
        }
        return ("mailto".equals(uri.getScheme()) && uri.getSchemeSpecificPart().contains("@"))
                || ("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null);
    }

    private static URI parseUri(String raw) {
        try {
            return URI.create(raw);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    interface Transport {
        Response post(HttpRequest request) throws IOException, InterruptedException;
    }

    public record Response(int status, String retryAfter) {
    }

    public enum Outcome { ACCEPTED, RETRY, GONE, REJECTED, EXPIRED, CLAIM_LOST }

    public record Result(Outcome outcome, String error, String retryAfter) {
    }

    public record Subscription(String endpoint, String p256dh, String auth) {
        @Override public String toString() { return "Subscription[redacted]"; }
    }

    private record Payload(String title, String body, String tag, String url) {
    }

    private record VapidClaims(String aud, long exp, String sub) {
    }
}

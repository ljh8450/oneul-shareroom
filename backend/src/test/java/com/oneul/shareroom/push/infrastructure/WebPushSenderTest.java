package com.oneul.shareroom.push.infrastructure;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.oneul.shareroom.push.infrastructure.ReminderJobs.Delivery;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebPushSenderTest {
    // Public test vectors from RFC 8291, not application credentials.
    static final String PUBLIC_KEY =
            "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8";
    static final String PRIVATE_KEY = "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw";
    static final String RECEIVER_KEY =
            "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4";
    static final String AUTH = "BTBZMqHH6r4Tts7J_aSIgg";
    static final String SUBJECT = "mailto:test@example.org";
    private static final String RECEIVER_PRIVATE_KEY = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94";
    private static final Instant NOW = Instant.parse("2030-01-01T10:00:00Z");
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void matchesTheRfc8291Aes128GcmExample() throws Exception {
        var encoding = new WebPushEncoding();
        var sender = new KeyPair(encoding.publicKey(decode(PUBLIC_KEY)), encoding.privateKey(decode(PRIVATE_KEY)));
        byte[] encrypted = encoding.encrypt(decode(RECEIVER_KEY), decode(AUTH),
                "When I grow up, I want to be a watermelon".getBytes(StandardCharsets.UTF_8),
                sender, decode("DGv6ra1nlYgDCS1FRnbzlw"));
        assertThat(encrypted).isEqualTo(decode("""
                DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml
                mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT
                pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN
                """.replaceAll("\\s", "")));
    }

    @Test
    void sendsFixedFeatureTextAndKeepsTheDestinationAndTag() throws Exception {
        var requests = new ArrayList<HttpRequest>();
        var sender = sender(request -> {
            requests.add(request);
            return new WebPushSender.Response(201, null);
        });
        var device = new WebPushSender.Subscription("https://fcm.googleapis.com/fcm/send/test", RECEIVER_KEY, AUTH);
        var id = UUID.randomUUID();
        for (var message : PushMessage.values()) {
            boolean personal = message.name().startsWith("PERSONAL_");
            var tag = (personal ? "personal-" : "notice-") + id;
            var url = personal ? "/personal-reminders/" + id : "/inbox";
            var result = personal
                    ? sender.sendPersonal(device, id, NOW.plusSeconds(60), message, () -> true)
                    : sender.sendNotice(device, tag, NOW.plusSeconds(60), message, () -> true);
            assertThat(result.outcome()).isEqualTo(WebPushSender.Outcome.ACCEPTED);
            assertThat(json.readTree(decrypt(body(requests.getLast())))).isEqualTo(json.createObjectNode()
                    .put("title", "오늘, 공유함").put("body", message.body()).put("tag", tag).put("url", url));
        }
    }

    @Test
    void sendsASignedEncryptedNoticeWithStableTagsAndOnlyAnInAppUrl() throws Exception {
        var requests = new ArrayList<HttpRequest>();
        var sender = sender(request -> {
            requests.add(request);
            return new WebPushSender.Response(201, null);
        });
        var delivery = delivery("https://fcm.googleapis.com:443/fcm/send/opaque-subscription");
        assertThat(sender.send(delivery, () -> true).outcome()).isEqualTo(WebPushSender.Outcome.ACCEPTED);
        assertThat(sender.send(delivery, () -> true).outcome()).isEqualTo(WebPushSender.Outcome.ACCEPTED);
        var first = requests.getFirst();
        var second = requests.getLast();
        assertThat(first.method()).isEqualTo("POST");
        assertThat(first.headers().firstValue("TTL")).contains("90");
        assertThat(first.headers().firstValue("Content-Encoding")).contains("aes128gcm");
        assertThat(first.headers().firstValue("Topic").orElseThrow()).matches("[A-Za-z0-9_-]{32}");
        assertThat(first.headers().firstValue("Topic")).isEqualTo(second.headers().firstValue("Topic"));
        var firstBody = body(first);
        var secondBody = body(second);
        assertThat(firstBody).isNotEqualTo(secondBody);
        var notice = json.readTree(decrypt(firstBody));
        assertThat(notice).isEqualTo(json.readTree(decrypt(secondBody)));
        assertThat(notice).isEqualTo(json.createObjectNode().put("title", "오늘, 공유함").put("body", "회차가 곧 시작돼요.")
                .put("tag", "meeting-" + delivery.meetingId() + "-" + delivery.revision())
                .put("url", "/teams/" + delivery.teamId() + "/meetings/" + delivery.meetingId()));

        String authorization = first.headers().firstValue("Authorization").orElseThrow();
        assertThat(authorization).startsWith("vapid t=").endsWith(", k=" + PUBLIC_KEY);
        String[] jwt = authorization.substring("vapid t=".length(), authorization.indexOf(", k=")).split("\\.");
        assertThat(json.readTree(decode(jwt[0])).path("alg").asString()).isEqualTo("ES256");
        var claims = json.readTree(decode(jwt[1]));
        assertThat(claims.path("aud").asString()).isEqualTo("https://fcm.googleapis.com");
        assertThat(claims.path("exp").asLong()).isEqualTo(NOW.plusSeconds(3_600).getEpochSecond());
        assertThat(claims.path("sub").asString()).isEqualTo(SUBJECT);
        var verify = Signature.getInstance("SHA256withECDSAinP1363Format");
        verify.initVerify(new WebPushEncoding().publicKey(decode(PUBLIC_KEY)));
        verify.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verify.verify(decode(jwt[2]))).isTrue();
    }

    @Test
    void validatesProviderAndSchemeBeforeTransportAndTreatsRedirectAsFailure() throws Exception {
        var requests = new ArrayList<HttpRequest>();
        var sender = sender(request -> {
            requests.add(request);
            return new WebPushSender.Response(302, null);
        });
        for (String invalid : List.of("https://unapproved.example.test/subscription",
                "https://fcm.googleapis.com.example.test/subscription", "https://fcm.googleapis.com:8443/subscription",
                "https://user@fcm.googleapis.com/subscription", "http://fcm.googleapis.com/subscription",
                "https://fcm.googleapis.com/subscription#fragment", "https://127.0.0.1/subscription")) {
            assertThat(sender.send(delivery(invalid), () -> true).error()).isEqualTo("PROVIDER_NOT_ALLOWED");
        }
        var denied = sender.send(delivery("https://web.push.apple.com/subscription"), () -> false);
        assertThat(denied.outcome()).isEqualTo(WebPushSender.Outcome.CLAIM_LOST);
        assertThat(requests).isEmpty();
        assertThat(sender.send(delivery("https://web.push.apple.com/subscription"), () -> true).error())
                .isEqualTo("HTTP_302");
        assertThat(requests).hasSize(1);
        try (HttpClient client = new ReminderWorkerConfiguration().webPushClient()) {
            assertThat(client.followRedirects()).isEqualTo(HttpClient.Redirect.NEVER);
        }
        assertThatThrownBy(() -> new WebPushSender(RECEIVER_KEY, PRIVATE_KEY, SUBJECT, json,
                Clock.fixed(NOW, ZoneOffset.UTC), request -> new WebPushSender.Response(201, null)))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(PRIVATE_KEY);
    }

    @Test
    void onlyDefiniteConnectionFailuresBeforeBodySubscriptionAreKnownUnsent() throws Exception {
        var delivery = delivery("https://fcm.googleapis.com/fcm/send/fixture");
        for (IOException error : List.of(new HttpConnectTimeoutException("timeout"),
                new ConnectException("refused"), new UnknownHostException("lookup"))) {
            var before = sender(request -> { throw error; }).send(delivery, () -> true);
            assertThat(before).isEqualTo(new WebPushSender.Result(WebPushSender.Outcome.RETRY, "CONNECTION_FAILED", null));
            var after = sender(request -> {
                try {
                    assertThat(body(request)).isNotEmpty();
                } catch (Exception failed) {
                    throw new AssertionError(failed);
                }
                throw error;
            }).send(delivery, () -> true);
            assertThat(after.error()).isEqualTo("NETWORK_ERROR");
        }
        for (IOException error : List.of(new HttpTimeoutException("timeout"), new SocketTimeoutException("read"),
                new IOException("Connection refused"), new IOException(new ConnectException("refused")))) {
            var result = sender(request -> { throw error; }).send(delivery, () -> true);
            assertThat(result.error()).isEqualTo("NETWORK_ERROR");
        }
    }

    private WebPushSender sender(WebPushSender.Transport transport) {
        return new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, Clock.fixed(NOW, ZoneOffset.UTC), transport);
    }

    private static Delivery delivery(String endpoint) {
        return new Delivery(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                3, NOW.plusSeconds(90), endpoint, RECEIVER_KEY, AUTH, NOW, 1);
    }

    private static byte[] body(HttpRequest request) throws Exception {
        var complete = new CompletableFuture<byte[]>();
        var buffer = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer chunk) {
                byte[] bytes = new byte[chunk.remaining()];
                chunk.get(bytes);
                buffer.writeBytes(bytes);
            }
            @Override public void onError(Throwable error) { complete.completeExceptionally(error); }
            @Override public void onComplete() { complete.complete(buffer.toByteArray()); }
        });
        return complete.get(5, TimeUnit.SECONDS);
    }

    private static byte[] decrypt(byte[] encoded) throws Exception {
        var frame = ByteBuffer.wrap(encoded);
        byte[] salt = new byte[16];
        frame.get(salt);
        assertThat(frame.getInt()).isEqualTo(4096);
        byte[] sender = new byte[Byte.toUnsignedInt(frame.get())];
        frame.get(sender);
        var encoding = new WebPushEncoding();
        var agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(encoding.privateKey(decode(RECEIVER_PRIVATE_KEY)));
        agreement.doPhase(encoding.publicKey(sender), true);
        var info = new ByteArrayOutputStream();
        info.writeBytes("WebPush: info\0".getBytes(StandardCharsets.US_ASCII));
        info.writeBytes(decode(RECEIVER_KEY));
        info.writeBytes(sender);
        info.write(1);
        byte[] inputKey = hmac(hmac(decode(AUTH), agreement.generateSecret()), info.toByteArray());
        byte[] key = hmac(salt, inputKey);
        byte[] aes = hmac(key, "Content-Encoding: aes128gcm\0\1".getBytes(StandardCharsets.US_ASCII));
        byte[] nonce = hmac(key, "Content-Encoding: nonce\0\1".getBytes(StandardCharsets.US_ASCII));
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aes, 0, 16, "AES"), new GCMParameterSpec(128, nonce, 0, 12));
        byte[] plaintext = cipher.doFinal(encoded, frame.position(), frame.remaining());
        assertThat(plaintext[plaintext.length - 1]).isEqualTo((byte) 2);
        return Arrays.copyOf(plaintext, plaintext.length - 1);
    }

    private static byte[] hmac(byte[] key, byte[] input) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(input);
    }

    private static byte[] decode(String value) {
        return Base64.getUrlDecoder().decode(value);
    }
}

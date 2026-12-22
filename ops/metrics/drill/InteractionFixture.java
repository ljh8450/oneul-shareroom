package com.oneul.shareroom.push.infrastructure;

import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.push.application.InteractionPushWorker;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/** A real friendship trigger, subscription and worker. The final HTTP transport exists in memory only. */
public final class InteractionFixture {
    private static final String ENDPOINT = "https://fcm.googleapis.com/fcm/send/local-drill";
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private final UUID author = UUID.randomUUID();
    private final UUID recipient = UUID.randomUUID();
    private final UUID event = UUID.randomUUID();
    private final AtomicInteger posts = new AtomicInteger();
    private final JdbcTemplate db;
    private final InteractionPushWorker worker;

    public InteractionFixture(JdbcTemplate db, ObjectMapper json) throws Exception {
        this.db = db;
        var keygen = KeyPairGenerator.getInstance("EC");
        keygen.initialize(new ECGenParameterSpec("secp256r1"));
        var signing = keygen.generateKeyPair();
        var receiver = keygen.generateKeyPair();
        var secret = new byte[16];
        new SecureRandom().nextBytes(secret);
        for (UUID id : new UUID[]{author, recipient}) {
            db.update("INSERT INTO accounts (id, oidc_issuer, oidc_subject, display_name) VALUES (?, 'fixture', ?, 'fixture')",
                    id, id.toString());
        }
        db.update("""
                INSERT INTO push_subscriptions (id, account_id, endpoint, endpoint_digest, p256dh, auth, registered_session_id)
                VALUES (gen_random_uuid(), ?, ?, ?, ?, ?, gen_random_uuid())
                """, recipient, ENDPOINT, ApiRequest.sha256(ENDPOINT), point((ECPublicKey) receiver.getPublic()),
                ENCODE.encodeToString(secret));
        var sender = new WebPushSender(point((ECPublicKey) signing.getPublic()),
                ENCODE.encodeToString(bytes(((ECPrivateKey) signing.getPrivate()).getS())),
                "https://drill.invalid", json, Clock.systemUTC(), request -> {
                    if (!request.uri().toString().equals(ENDPOINT) || !request.method().equals("POST")
                            || request.bodyPublisher().orElseThrow().contentLength() <= 0 || posts.incrementAndGet() != 1) {
                        throw new IllegalStateException("unexpected transport");
                    }
                    return new WebPushSender.Response(201, null);
                });
        worker = new InteractionPushWorker(db, sender);
    }

    public void enqueue() {
        db.update("INSERT INTO friendships(id, sender, recipient, created_at) VALUES (?, ?, ?, now())",
                event, author, recipient);
        verify(true);
    }

    private void verify(boolean pending) {
        boolean found = Boolean.TRUE.equals(db.queryForObject("""
                SELECT count(*) = 1 FROM interaction_push p
                JOIN current_interactions i ON i.id=p.notice_id AND i.event_id=p.event_id
                WHERE i.event_id=? AND i.kind='FRIEND_REQUEST' AND i.account_id=? AND i.read_at IS NULL
                  AND p.pending=? AND p.attempts=? AND isfinite(p.ready_at)
                """, Boolean.class, event, recipient, pending, pending ? 0 : 1));
        if (!found) throw new IllegalStateException("delivery row");
    }

    public int release() throws InterruptedException {
        verify(true);
        for (int pass = 0; pass < 2; pass++) {
            worker.runBatch(() -> true, result -> {
                if (result.outcome() != WebPushSender.Outcome.ACCEPTED) throw new IllegalStateException("push result");
            });
            verify(false);
        }
        return posts.get();
    }

    private static String point(ECPublicKey key) {
        var w = key.getW();
        return ENCODE.encodeToString(ByteBuffer.allocate(65).put((byte) 4)
                .put(bytes(w.getAffineX())).put(bytes(w.getAffineY())).array());
    }

    private static byte[] bytes(BigInteger value) {
        var raw = value.toByteArray();
        byte[] out = new byte[32];
        int length = Math.min(raw.length, out.length);
        System.arraycopy(raw, raw.length - length, out, out.length - length, length);
        return out;
    }
}

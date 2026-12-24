package com.oneul.shareroom.auth;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import javax.net.SocketFactory;

import com.oneul.shareroom.api.FileBodyCache;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** Fresh PG17, real HTTP with synthetic sessions. Count inbound JDBC bytes only. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.UploadReuseIntegrationTest$Meter",
        "shareroom.ai.worker.enabled=false"
})
public class UploadReuseIntegrationTest extends ServiceReliabilityTest {
    @Autowired FileBodyCache cache;
    private static final String FILE = "/api/files?scope=PRIVATE&kind=ATTACHMENT";
    private static final String TYPE = "multipart/form-data; boundary=case";

    private static String form(String content) {
        return "--case\r\nContent-Disposition: form-data; name=\"file\"; filename=\"sample.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n" + content + "\r\n--case--\r\n";
    }

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        try (var api = new FixtureApi(port, json, provider)) {
            var owner = api.login(780);
            var viewer = api.login(781);
            long hot = 0, cold = 0;
            for (int index = 0; index < 100; index++) {
                String body = String.format(java.util.Locale.ROOT, "%03d", index) + "a".repeat(65533);
                var key = UUID.randomUUID();
                var saved = owner.send("upload", "POST", FILE, key, form(body), TYPE, 201);
                var id = UUID.fromString(json.readTree(saved).get("id").asString());
                var path = "/api/files/" + id + "/content";
                long start = Meter.bytes.sum();
                var original = owner.send("warm", "GET", path, null, null, null, 200);
                hot += Meter.bytes.sum() - start;
                assertThat(original).isEqualTo(body.getBytes(StandardCharsets.US_ASCII));
                // Force an otherwise identical first read without a cache entry. No DB state changes.
                tx.executeWithoutResult(status -> cache.revoked(id));
                if (index == 0) {
                    assertThat(owner.send("retry", "POST", FILE, key, form(body), TYPE, 200)).isEqualTo(saved);
                    owner.send("conflict", "POST", FILE, key, form("other"), TYPE, 409);
                }
                start = Meter.bytes.sum();
                var uncached = owner.send("cold", "GET", path, null, null, null, 200);
                var traffic = Meter.bytes.sum() - start;
                assertThat(traffic).isGreaterThanOrEqualTo((long) original.length);
                cold += traffic;
                assertThat(uncached).isEqualTo(original);
                if (index == 0) {
                    viewer.send("private", "GET", path, null, null, null, 404);
                    owner.send("revoke", "DELETE", "/api/files/" + id, null, null, null, 204);
                    owner.send("revoked", "GET", path, null, null, null, 404);
                }
                tx.executeWithoutResult(status -> cache.revoked(id));
            }
            assertThat(hot).isPositive().isLessThan(cold / 2);
            assertThat(db.queryForObject("SELECT count(*) FROM file_assets WHERE owner_id=?", Integer.class, owner.owner))
                    .isEqualTo(100);
            System.out.printf("UPLOAD_REUSE pairs=100 payload=6553600 coldDbBytes=%d warmDbBytes=%d%n", cold, hot);

            UUID room = UUID.randomUUID();
            db.update("""
                    INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
                    VALUES(?,?,?,now()-interval '2 days',now()-interval '1 day')
                    """, room, owner.owner, viewer.owner);
            String files = "/api/friends/" + room + "/chat/files";
            var key = UUID.randomUUID();
            var bytes = "x".repeat(65536);
            for (int i = 0; i < 2; i++) owner.send("send", "POST", files, key, form(bytes), TYPE, 204);
            var message = db.queryForObject("SELECT id FROM friend_chat_messages WHERE friendship_id=?", UUID.class, room);
            var path = files + "/" + message;
            long start = Meter.bytes.sum();
            var response = api.client.send(viewer.authenticated(path).build(), HttpResponse.BodyHandlers.ofByteArray());
            long fromDb = Meter.bytes.sum() - start;
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo(bytes.getBytes(StandardCharsets.US_ASCII));
            assertThat(fromDb).isPositive().isLessThan(65536);
            var tag = response.headers().firstValue("ETag").orElseThrow();
            assertThat(api.client.send(viewer.authenticated(path).header("If-None-Match", tag).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(304);
            db.update("UPDATE friendships SET ended_at=now() WHERE id=?", room);
            for (boolean conditional : new boolean[]{false, true}) {
                var request = viewer.authenticated(path);
                if (conditional) request.header("If-None-Match", tag);
                assertThat(api.client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode())
                        .isEqualTo(404);
            }
            System.out.printf("UPLOAD_CHAT payload=65536 warmDbBytes=%d%n", fromDb);
        }
    }

    public static final class Meter extends SocketFactory {
        static final LongAdder bytes = new LongAdder();

        @Override public Socket createSocket() {
            return new Socket() {
                @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
                    if (!(endpoint instanceof InetSocketAddress ip) || ip.isUnresolved() || !ip.getAddress().isLoopbackAddress())
                        throw new IOException("Expected loopback PG17");
                    super.connect(endpoint, timeout);
                }
                @Override public InputStream getInputStream() throws IOException {
                    return new FilterInputStream(super.getInputStream()) {
                        @Override public int read() throws IOException {
                            int b = in.read();
                            if (b >= 0) bytes.increment();
                            return b;
                        }
                        @Override public int read(byte[] b, int off, int n) throws IOException {
                            int count = in.read(b, off, n);
                            if (count > 0) bytes.add(count);
                            return count;
                        }
                    };
                }
            };
        }

        @Override public Socket createSocket(String h, int p) { throw new UnsupportedOperationException(); }
        @Override public Socket createSocket(InetAddress h, int p) { throw new UnsupportedOperationException(); }
        @Override public Socket createSocket(String h, int p, InetAddress l, int n) { throw new UnsupportedOperationException(); }
        @Override public Socket createSocket(InetAddress h, int p, InetAddress l, int n) { throw new UnsupportedOperationException(); }
    }
}

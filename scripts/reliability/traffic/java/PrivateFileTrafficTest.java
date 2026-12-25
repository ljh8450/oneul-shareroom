package com.oneul.shareroom.auth;

import com.oneul.shareroom.meeting.application.FileAssets;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import static org.assertj.core.api.Assertions.assertThat;

/** Loopback PG and real service transactions. Compare explicit copies with owner-scoped reuse. */
@TestPropertySource(properties = {
        "shareroom.ai.worker.enabled=false",
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class PrivateFileTrafficTest extends ServiceReliabilityTest {
    @Autowired FileAssets files;

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
        assertThat(DB.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        for (int n : List.of(50, 100)) {
            for (boolean reuse : List.of(false, true)) runGroup(n, reuse);
        }
    }

    private void runGroup(int n, boolean reuse) throws Exception {
        String prefix = "files-" + n + "-" + reuse;
        var actors = new ArrayList<UUID>();
        var requests = new ArrayList<AttachmentUpload>();
        for (int i = 0; i < n; i++) {
            var owner = key(prefix, i);
            actors.add(owner);
            db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,?,?,?)",
                    owner, provider.origin(), owner.toString(), "합성" + i);
            byte[] data = new byte[100 * 1024];
            if (i % 2 == 0) new Random(SEED + i).nextBytes(data);
            else Arrays.fill(data, (byte) 65);
            String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
            requests.add(new AttachmentUpload(AttachmentUpload.Scope.PRIVATE, null,
                    AttachmentUpload.Kind.ATTACHMENT, prefix + ".pdf", "application/pdf", data, checksum));
        }
        long space = space();
        long sent = CountingSockets.sent.sum(), received = CountingSockets.received.sum();
        long start = System.nanoTime();
        Set<UUID> ids = new HashSet<>();
        try (var exec = Executors.newFixedThreadPool(8)) {
            var responses = new ArrayList<Future<FileAssets.Written>>();
            for (int i = 0; i < n; i++) {
                UUID owner = actors.get(i);
                AttachmentUpload file = requests.get(i);
                for (int k = 0; k < 2; k++) {
                    responses.add(exec.submit(() -> files.upload(owner, UUID.randomUUID(), file, reuse)));
                }
            }
            for (int i = 0; i < responses.size(); i++) {
                var id = responses.get(i).get(45, TimeUnit.SECONDS).value().id();
                if (reuse && i % 2 == 1) assertThat(id).isEqualTo(responses.get(i-1).get().value().id());
                ids.add(id);
            }
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        sent = CountingSockets.sent.sum() - sent;
        received = CountingSockets.received.sum() - received;
        int count = reuse ? n : n * 2;
        assertThat(ids).hasSize(count);
        long bytes = db.queryForObject("SELECT sum(octet_length(content)) FROM file_assets WHERE name=?",
                Long.class, prefix + ".pdf");
        assertThat(bytes).isEqualTo(count * 102400L);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM write_requests w JOIN file_assets f
                    ON (w.result_resource_ids->>0)::uuid = f.id AND f.owner_id = w.actor_id
                WHERE f.name = ? AND w.operation = 'uploadFile'
                """, Integer.class, prefix + ".pdf")).isEqualTo(2 * n);
        System.out.printf("PRIVATE_FILES users=%d reuse=%s transactions=%d rows=%d bytes=%d spaceDelta=%d toPg=%d fromPg=%d ms=%d%n",
                n, reuse, n * 2, count, bytes, space()-space, sent, received, ms);
    }

    private long space() {
        return db.queryForObject("SELECT pg_total_relation_size('file_assets')", Long.class);
    }
}

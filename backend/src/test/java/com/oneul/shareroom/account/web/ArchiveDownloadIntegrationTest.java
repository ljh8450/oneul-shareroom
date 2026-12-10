package com.oneul.shareroom.account.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.oneul.shareroom.account.application.DataRequests;
import com.oneul.shareroom.auth.AccountOidcUser;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"google.client.id=false","shareroom.notices.scheduler.enabled=false"})
class ArchiveDownloadIntegrationTest {
    @Container @ServiceConnection static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    @TempDir static Path scratch;
    @DynamicPropertySource static void directory(DynamicPropertyRegistry properties) {
        properties.add("shareroom.export.temp-directory", () -> scratch.toString());
    }

    @Autowired DataRequestController controller;
    @Autowired DataRequests requests;
    @Autowired JdbcTemplate jdbc;

    @Test
    void stalledReceiverAllowsRevocationAndDisconnectCleansUp() throws Exception {
        UUID account = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'fixture')",
                account, account.toString());
        UUID id = requests.create(account, UUID.randomUUID(), DataRequests.Kind.EXPORT).id();
        var user = mock(AccountOidcUser.class);
        when(user.getAccountId()).thenReturn(account);
        var response = mock(HttpServletResponse.class);
        var writing = new CountDownLatch(1);
        var disconnect = new CountDownLatch(1);
        when(response.getOutputStream()).thenReturn(new ServletOutputStream() {
            public boolean isReady() { return true; }
            public void setWriteListener(WriteListener listener) {}
            public void write(int value) throws IOException {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                writing.countDown();
                try {
                    if (!disconnect.await(8, TimeUnit.SECONDS)) throw new AssertionError("receiver timed out");
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                throw new IOException("receiver disconnected");
            }
        });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var download = pool.submit(() -> assertThatIOException().isThrownBy(() -> controller.download(user, id.toString(), response)));
            try {
                assertThat(writing.await(8, TimeUnit.SECONDS)).isTrue();
                pool.submit(() -> requests.revoke(account, id)).get(3, TimeUnit.SECONDS);
                assertThatThrownBy(() -> controller.download(user, id.toString(), mock(HttpServletResponse.class)))
                        .isInstanceOf(com.oneul.shareroom.api.ApiFailure.class);
            } finally {
                disconnect.countDown();
            }
            download.get(5, TimeUnit.SECONDS);
        }
        try (var files = Files.list(scratch)) { assertThat(files.count()).isZero(); }
    }
}

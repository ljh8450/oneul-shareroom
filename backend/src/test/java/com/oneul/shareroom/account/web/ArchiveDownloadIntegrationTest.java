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
@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"google.client.id=false","shareroom.notices.scheduler.enabled=false",
                "server.address=127.0.0.1","spring.datasource.hikari.maximum-pool-size=4"})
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
    void fourSlowDownloadsReleaseConnectionsAndCleanUpAfterOneDisconnect() throws Exception {
        var arrived = new CountDownLatch(4);
        var resume = new CountDownLatch(1);
        var owners = new UUID[5];
        var bytes = new int[4];
        for (int i=0;i<owners.length;i++) {
            owners[i] = UUID.randomUUID();
            jdbc.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'zip',?,'fixture')",
                    owners[i],owners[i].toString());
        }
        var dataSource = jdbc.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class);
        assertThat(dataSource.getMaximumPoolSize()).isEqualTo(4);
        var downloads = new java.util.ArrayList<java.util.concurrent.Future<?>>();
        var ids = new UUID[4];
        try (var executor=Executors.newFixedThreadPool(5)) {
            try {
                for (int i=0;i<4;i++) {
                    int n=i;
                    var who = mock(AccountOidcUser.class);
                    when(who.getAccountId()).thenReturn(owners[n]);
                    ids[n]=requests.create(owners[n],UUID.randomUUID(),DataRequests.Kind.EXPORT).id();
                    var response = mock(HttpServletResponse.class);
                    when(response.getOutputStream()).thenReturn(new ServletOutputStream() {
                        public boolean isReady() { return true; }
                        public void setWriteListener(WriteListener listener) {}
                        public void write(int value) throws IOException {
                            if (bytes[n]==0) {
                                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                                bytes[n]++;
                                arrived.countDown();
                                try {
                                    if (!resume.await(25, TimeUnit.SECONDS)) throw new AssertionError("receiver timed out");
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(e);
                                }
                                if (n==0) throw new IOException("simulated disconnect");
                            } else bytes[n]++;
                        }
                    });
                    downloads.add(executor.submit(() -> {
                        if (n==0) assertThatIOException().isThrownBy(() -> controller.download(who,ids[n].toString(),response))
                                .withMessage("simulated disconnect");
                        else controller.download(who,ids[n].toString(),response);
                        return null;
                    }));
                }
                assertThat(arrived.await(15,TimeUnit.SECONDS)).isTrue();
                var blocked = dataSource.getHikariPoolMXBean().getThreadsAwaitingConnection();
                assertThat(blocked).isZero();
                var elapsed = new long[2];
                for(int i=0;i<2;i++) {
                    UUID actor = owners[i==0 ? 0 : 4];
                    long begin=System.nanoTime();
                    int updated=executor.submit(() -> jdbc.update(
                            "INSERT INTO personal_tasks(id,owner_id,title) VALUES(?,?,'manual')",UUID.randomUUID(),actor))
                            .get(5,TimeUnit.SECONDS);
                    assertThat(updated).isOne();
                    elapsed[i]=(System.nanoTime()-begin)/1000;
                }
                requests.revoke(owners[0],ids[0]);
                var denied = mock(AccountOidcUser.class);
                when(denied.getAccountId()).thenReturn(owners[0]);
                assertThatThrownBy(() -> controller.download(denied, ids[0].toString(), mock(HttpServletResponse.class)))
                        .isInstanceOf(com.oneul.shareroom.api.ApiFailure.class);
                System.out.printf("E28 poolWaiters=%d sameAccountInsertUs=%d otherAccountInsertUs=%d%n",
                        blocked,elapsed[0],elapsed[1]);
            } finally {
                resume.countDown();
            }
            for (var download : downloads) download.get(10,TimeUnit.SECONDS);
        }
        assertThat(bytes[0]).isOne();
        for (int n=1;n<4;n++) assertThat(bytes[n]).isGreaterThan(1);
        try (var files=Files.list(scratch)) { assertThat(files.count()).isZero(); }
        System.out.printf("E28 firstBytes=%d completed=3 cancelled=1 scratchFiles=0%n",bytes[0]);
    }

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

package com.oneul.shareroom.monitoring;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static com.oneul.shareroom.monitoring.DbWire.Operation.*;
import static com.oneul.shareroom.monitoring.DbWireFilter.classify;
import static org.assertj.core.api.Assertions.*;

class DbWireTest {
    @Test void pilotAndOptOutChangeBothPartsTogether() {
        var runner = new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(DbWireFilter.class);
        String key = "spring.datasource.hikari.data-source-properties[socketFactory]";
        runner.withPropertyValues("spring.profiles.active=pilot").run(context -> {
            assertThat(context).hasSingleBean(DbWireFilter.class);
            assertThat(context.getEnvironment().getProperty(key)).isEqualTo(PostgresSockets.class.getName());
        });
        for (String profiles : List.of("pilot,no-db-wire", "local")) {
            runner.withPropertyValues("spring.profiles.active=" + profiles).run(context -> {
                assertThat(context).doesNotHaveBean(DbWireFilter.class);
                assertThat(context.getEnvironment().containsProperty(key)).isFalse();
            });
        }
    }

    @Test void categoriesDoNotDependOnTheIdentityOrTheRequestBody() {
        assertThat(classify("POST", "/api/teams/1/chat/files")).isEqualTo(FILES);
        assertThat(classify("POST", "/api/teams/1/chat")).isEqualTo(CHAT_SEND);
        assertThat(classify("GET", "/api/friends/2/chat/live")).isEqualTo(CHAT_CONNECT);
        assertThat(classify("GET", "/api/friends/3/chat")).isEqualTo(CHAT_READ);
        assertThat(classify("GET", "/api/friends/entry")).isEqualTo(ENTRY);
        assertThat(classify("GET", "/api/planner/tasks")).isEqualTo(TASK_READ);
        assertThat(classify("PATCH", "/api/today/tasks/other")).isEqualTo(TASK_WRITE);
        assertThat(classify("GET", "/api/today/panels")).isEqualTo(PANELS);
        assertThat(classify("GET", "/login/oauth2/code/google")).isEqualTo(LOGIN);
        assertThat(classify("GET", "/api/unknown/abc/chat")).isEqualTo(OTHER_API);
        assertThat(classify("GET", "/actuator/health")).isEqualTo(HEALTH);
    }

    @Test void reusedSocketMeasuresBytesOnceAndRestoresAfterErrors() throws Exception {
        var filter = new DbWireFilter();
        filter.sample();
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                var client = new PostgresSockets().createSocket()) {
            client.connect(server.getLocalSocketAddress(), 3000);
            client.setSoTimeout(3000);
            try (var peer = server.accept()) {
                peer.setSoTimeout(3000);
                var input = client.getInputStream();
                var output = client.getOutputStream();
                peer.getOutputStream().write(new byte[]{1, 2, 3, 4, 5, 6});
                peer.shutdownOutput();
                var request = new MockHttpServletRequest("POST", "/app/api/friends/private-room/chat");
                request.setContextPath("/app");
                request.setQueryString("token=private");
                request.addHeader("Authorization", "private");
                assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), (r, s) -> {
                    output.write(1);
                    output.write(new byte[]{2, 3});
                    assertThat(input.read()).isEqualTo(1);
                    assertThat(input.readNBytes(2)).containsExactly(2, 3);
                    throw new IOException("private failure");
                })).isInstanceOf(IOException.class).hasMessage("private failure");
                assertThat(DbWire.current()).isEqualTo(BACKGROUND);
                output.write(4);
                filter.doFilter(new MockHttpServletRequest("POST", "/api/planner/tasks"),
                        new MockHttpServletResponse(), (r, s) -> {
                            output.write(new byte[]{0, 5, 6}, 1, 2);
                            input.skipNBytes(1);
                            assertThat(input.readAllBytes()).containsExactly(5, 6);
                            assertThat(input.read()).isNegative();
                        });
                assertThat(peer.getInputStream().readNBytes(6)).containsExactly(1, 2, 3, 4, 5, 6);
                client.shutdownOutput();
                assertThatThrownBy(() -> output.write(7)).isInstanceOf(IOException.class);
            }
        }
        assertThat(filter.sample()).matches("db_wire sockets=[0-9]+ elapsed_ms=[0-9]+ BACKGROUND=0/1/0 TASK_CREATE=1/2/3 CHAT_SEND=1/3/3");
        assertThat(filter.sample()).matches("db_wire sockets=[0-9]+ elapsed_ms=[0-9]+");
    }

    @Test void concurrentRequestsStayIsolatedAndNestedScopesRestoreTheCaller() throws Exception {
        var filter = new DbWireFilter();
        filter.sample();
        var barrier = new CyclicBarrier(4);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var results = List.of(HEALTH, CHAT_READ, ENTRY, TASK_CREATE).stream().map(op -> pool.submit(() -> {
                var previous = DbWire.begin(op);
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    var nested = DbWire.begin(OTHER_API);
                    try {
                        DbWire.current().received.increment();
                    } finally {
                        DbWire.restore(nested);
                    }
                    assertThat(DbWire.current()).isEqualTo(op);
                    DbWire.current().sent.add(64);
                } finally {
                    DbWire.restore(previous);
                }
                return DbWire.current();
            })).toList();
            for (var result : results) assertThat(result.get()).isEqualTo(BACKGROUND);
        }
        assertThat(filter.sample()).contains("HEALTH=1/64/0", "CHAT_READ=1/64/0", "ENTRY=1/64/0",
                "TASK_CREATE=1/64/0", "OTHER_API=4/0/4");
    }
}

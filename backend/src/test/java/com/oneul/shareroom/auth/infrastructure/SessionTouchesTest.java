package com.oneul.shareroom.auth.infrastructure;

import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionTouchesTest {
    @Test
    void poolFailureDoesNotMultiplyConnectionAttempts() throws Exception {
        var source = mock(DataSource.class);
        var waiting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(source.getConnection()).thenAnswer(call -> {
            waiting.countDown();
            release.await(10, TimeUnit.SECONDS);
            throw new SQLException("Connection unavailable", "08001");
        });
        var touches = new SessionTouches(new JdbcTemplate(source));
        var leader = new FutureTask<Void>(() -> touches.save("one", 1, 2), null);
        var second = new FutureTask<Void>(() -> touches.save("two", 1, 3), null);
        Thread.startVirtualThread(leader);
        try {
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
            var follower = Thread.startVirtualThread(second);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (follower.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(follower.getState()).isEqualTo(Thread.State.TIMED_WAITING);
        } finally {
            release.countDown();
        }
        assertThatThrownBy(() -> leader.get(5, TimeUnit.SECONDS)).hasRootCauseInstanceOf(SQLException.class);
        assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
                .hasRootCauseInstanceOf(DataAccessResourceFailureException.class);
        verify(source).getConnection();
    }
}

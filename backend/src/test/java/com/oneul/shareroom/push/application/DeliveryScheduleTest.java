package com.oneul.shareroom.push.application;

import java.time.Clock;
import java.util.Optional;

import com.oneul.shareroom.notice.infrastructure.NoticeSchedule;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;

class DeliveryScheduleTest {
    @Test
    void disabledWorkersNeverProbe() {
        var db = mock(JdbcTemplate.class);
        new DeliverySchedule(db, Clock.systemUTC(), Optional.empty(), Optional.empty()).tick();
        verifyNoInteractions(db);
    }

    @Test
    void newPublicationWakesAnInitiallyEmptyNoticeLaneInTheSameTick() {
        var db = new JdbcTemplate() {
            @Override @SuppressWarnings("unchecked")
            public <T> T query(String sql, PreparedStatementSetter setter, ResultSetExtractor<T> extractor) {
                return (T) new DeliverySchedule.Due(true, false, false, false, false, false, false);
            }
        };
        var publications = mock(NoticeSchedule.class);
        var push = mock(PushDispatcher.class);
        new DeliverySchedule(db, Clock.systemUTC(), Optional.of(publications), Optional.of(push)).tick();
        var order = inOrder(push, publications);
        order.verify(push).dispatch(false, false);
        order.verify(push).observeQueues(eq(false), eq(false), anyLong());
        order.verify(publications).publishAutomatic();
        order.verify(push).publicationsReady();
        order.verifyNoMoreInteractions();
    }

    @Test
    void unavailableProbeFallsBackToEachOriginalQueueEvenWhenOneFails() {
        var db = new JdbcTemplate() {
            @Override public <T> T query(String sql, PreparedStatementSetter setter, ResultSetExtractor<T> extractor) {
                throw new DataAccessResourceFailureException("probe failed");
            }
        };
        var publications = mock(NoticeSchedule.class);
        var push = mock(PushDispatcher.class);
        doThrow(new IllegalStateException("publish failed")).when(publications).publishAutomatic();
        var schedule = new DeliverySchedule(db, Clock.systemUTC(), Optional.of(publications), Optional.of(push));
        assertThatThrownBy(schedule::tick).isInstanceOf(IllegalStateException.class);
        verify(push).dispatch(true, true);
        verify(push).observeQueues(eq(true), eq(true), anyLong());
        verify(publications).publishDue();
        verify(push).publicationsReady();
    }
}

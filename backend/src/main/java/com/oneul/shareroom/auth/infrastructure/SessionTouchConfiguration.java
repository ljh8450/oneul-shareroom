package com.oneul.shareroom.auth.infrastructure;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.session.jdbc.autoconfigure.JdbcSessionAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Only requests that changed the access time alone can use a single autocommit UPDATE. */
@AutoConfiguration(after = JdbcSessionAutoConfiguration.class)
@ConditionalOnBean(JdbcIndexedSessionRepository.class)
@ConditionalOnProperty(name = "shareroom.session.touch", matchIfMissing = true)
@ConditionalOnProperty(name = "spring.session.jdbc.flush-mode", havingValue = "on-save", matchIfMissing = true)
@ConditionalOnProperty(name = "spring.session.jdbc.save-mode", havingValue = "on-set-attribute", matchIfMissing = true)
public class SessionTouchConfiguration {
    @Bean
    @Primary
    SessionRepository<Session> requestSessions(JdbcIndexedSessionRepository store, DataSource source) {
        return new Requests<>(store, source);
    }

    static final class Requests<S extends Session> implements SessionRepository<Session> {
        private final SessionRepository<S> store;
        private final DataSource source;
        private final JdbcTemplate jdbc;

        Requests(SessionRepository<S> store, DataSource source) {
            this.store = store;
            this.source = source;
            this.jdbc = new JdbcTemplate(source);
        }

        @Override public Session createSession() {
            return new Tracked<>(store.createSession(), true);
        }

        @Override public Session findById(String id) {
            S session = store.findById(id);
            return session == null ? null : new Tracked<>(session, false);
        }

        @Override public void deleteById(String id) { store.deleteById(id); }

        @SuppressWarnings("unchecked")
        @Override public void save(Session session) {
            Tracked<S> current = (Tracked<S>) session;
            // Spring may commit on response flush and again on filter exit.
            // Never repeat a successful time-only write for the same request.
            if (!current.changed && !current.accessed) return;
            if (!current.changed && current.accessed && current.getMaxInactiveInterval().isPositive()
                    && source instanceof HikariDataSource pool && pool.isAutoCommit()
                    && !TransactionSynchronizationManager.isActualTransactionActive()
                    && !TransactionSynchronizationManager.isSynchronizationActive()
                    && !TransactionSynchronizationManager.hasResource(source)) {
                // A late response must never undo rotation, restore a revoked session,
                // overwrite a newer access time or change the principal or timeout.
                jdbc.update("""
                        UPDATE spring_session
                        SET last_access_time = t.ms, expiry_time = t.ms + 1000::bigint * max_inactive_interval
                        FROM (SELECT ?::bigint AS ms) t
                        WHERE session_id = ? AND creation_time = ? AND last_access_time < t.ms
                          AND expiry_time > t.ms AND max_inactive_interval > 0
                          AND NOT push_logout_started
                          AND expiry_time > extract(epoch FROM clock_timestamp()) * 1000
                        """, current.getLastAccessedTime().toEpochMilli(), current.getId(),
                        current.getCreationTime().toEpochMilli());
                current.accessed = false;
            } else {
                store.save(current.delegate);
            }
        }
    }

    private static final class Tracked<S extends Session> implements Session {
        private final S delegate;
        private boolean changed;
        private boolean accessed;

        Tracked(S delegate, boolean changed) {
            this.delegate = delegate;
            this.changed = changed;
        }

        @Override public String getId() { return delegate.getId(); }
        @Override public String changeSessionId() { changed = true; return delegate.changeSessionId(); }
        @Override public <T> T getAttribute(String key) { return delegate.getAttribute(key); }
        @Override public Set<String> getAttributeNames() { return delegate.getAttributeNames(); }
        @Override public void setAttribute(String key, Object value) {
            changed = true;
            delegate.setAttribute(key, value);
        }
        @Override public void removeAttribute(String key) { changed = true; delegate.removeAttribute(key); }
        @Override public Instant getCreationTime() { return delegate.getCreationTime(); }
        @Override public Instant getLastAccessedTime() { return delegate.getLastAccessedTime(); }
        @Override public void setLastAccessedTime(Instant time) {
            accessed = true;
            delegate.setLastAccessedTime(time);
        }
        @Override public Duration getMaxInactiveInterval() { return delegate.getMaxInactiveInterval(); }
        @Override public void setMaxInactiveInterval(Duration interval) {
            changed = true;
            delegate.setMaxInactiveInterval(interval);
        }
        @Override public boolean isExpired() { return delegate.isExpired(); }
    }
}

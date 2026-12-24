package com.oneul.shareroom.auth.infrastructure;

import java.util.function.Consumer;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
class SessionTransactions {
    // Spring Session only uses JDBC. Preserve its independent, atomic transactions
    // without starting a Hibernate persistence context on every lookup and save.
    @Bean(defaultCandidate = false)
    TransactionOperations springSessionTransactionOperations(DataSource dataSource,
            PlatformTransactionManager applicationManager,
            @Value("${shareroom.session.statement-reads:true}") boolean statementReads) {
        var jdbc = requiresNew(new JdbcTransactionManager(dataSource));
        var application = requiresNew(applicationManager);
        // In 4.1.2 JdbcIndexedSessionRepository uses execute for lookup, index lookup
        // and a single cleanup DELETE. All create/save/revoke operations, including
        // multi-statement attribute updates, enter executeWithoutResult. Fall back to
        // explicit transactions for an unknown build, even when just upgrading Spring.
        boolean standalone = statementReads && dataSource instanceof HikariDataSource pool && pool.isAutoCommit()
                && (pool.getTransactionIsolation() == null || "TRANSACTION_READ_COMMITTED".equals(pool.getTransactionIsolation()))
                && "4.1.2".equals(
                JdbcIndexedSessionRepository.class.getPackage().getImplementationVersion());
        return new TransactionOperations() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                if (bound()) return application.execute(action);
                // PostgreSQL READ COMMITTED uses a snapshot per statement. The optional
                // cold byte fetch already checks both IDs and the fingerprint again.
                return (standalone ? TransactionOperations.withoutTransaction() : jdbc).execute(action);
            }

            @Override
            public void executeWithoutResult(Consumer<TransactionStatus> action) {
                (bound() ? application : jdbc).executeWithoutResult(action);
            }

            private boolean bound() {
                // Only the application manager can safely suspend its persistence context
                // and the connection it has bound. Never commit a business transaction here.
                return TransactionSynchronizationManager.isActualTransactionActive()
                        || TransactionSynchronizationManager.isSynchronizationActive()
                        || TransactionSynchronizationManager.hasResource(dataSource);
            }
        };
    }

    private static TransactionTemplate requiresNew(PlatformTransactionManager manager) {
        var template = new TransactionTemplate(manager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }
}

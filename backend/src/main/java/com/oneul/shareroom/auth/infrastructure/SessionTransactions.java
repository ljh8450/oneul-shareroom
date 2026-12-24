package com.oneul.shareroom.auth.infrastructure;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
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
            PlatformTransactionManager applicationManager) {
        var jdbc = requiresNew(new JdbcTransactionManager(dataSource));
        var application = requiresNew(applicationManager);
        return new TransactionOperations() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                // Only the application manager can safely suspend its persistence context
                // and the connection it has bound. Never commit a business transaction here.
                boolean bound = TransactionSynchronizationManager.isActualTransactionActive()
                        || TransactionSynchronizationManager.isSynchronizationActive()
                        || TransactionSynchronizationManager.hasResource(dataSource);
                return (bound ? application : jdbc).execute(action);
            }
        };
    }

    private static TransactionTemplate requiresNew(PlatformTransactionManager manager) {
        var template = new TransactionTemplate(manager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }
}

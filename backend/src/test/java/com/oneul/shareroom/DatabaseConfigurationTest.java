package com.oneul.shareroom;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseConfigurationTest {
    @Test
    void leavesSchemaCreationToFlyway() throws IOException {
        var configuration = PropertiesLoaderUtils.loadProperties(
                new ClassPathResource("application.properties"));

        assertThat(configuration)
                .containsEntry("spring.jpa.hibernate.ddl-auto", "validate")
                .containsEntry("spring.session.jdbc.initialize-schema", "never");
    }
}

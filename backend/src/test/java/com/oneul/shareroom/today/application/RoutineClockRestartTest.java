package com.oneul.shareroom.today.application;

import com.oneul.shareroom.ShareroomApplication;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.push.infrastructure.PersonalPushJobs;
import com.oneul.shareroom.push.infrastructure.WebPushSender;
import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@EnabledIfEnvironmentVariable(named = "SHAREROOM_CLOCK_SMOKE", matches = "1")
class RoutineClockRestartTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    private static final LocalDate DAY = LocalDate.of(2028, 2, 29);
    private static final UUID DEFAULT = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID CUSTOM = UUID.fromString("00000000-0000-4000-8000-000000000002");

    @Test
    void freshJvmCatchesUpAtTwoMinutesWithoutReplacingSelections(@TempDir Path directory) throws Exception {
        // Gradle loads test dependencies in a child loader. An argument file avoids Windows command length limits.
        var classpath = new StringJoiner(File.pathSeparator).add(System.getProperty("java.class.path"));
        if (getClass().getClassLoader() instanceof URLClassLoader loader) {
            for (var url : loader.getURLs()) classpath.add(Path.of(url.toURI()).toString());
        }
        var argfile = Files.writeString(directory.resolve("classpath.args"),
                "-cp \"" + classpath.toString().replace('\\', '/') + "\"");
        for (String seconds : List.of("0", "120")) {
            var launch = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-XX:ActiveProcessorCount=2", "-Xmx384m", "@" + argfile, getClass().getName(), seconds);
            launch.environment().put("SPRING_DATASOURCE_URL", POSTGRES.getJdbcUrl());
            launch.environment().put("SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername());
            launch.environment().put("SPRING_DATASOURCE_PASSWORD", POSTGRES.getPassword());
            var child = launch.inheritIO().start();
            try {
                assertThat(child.waitFor(90, TimeUnit.SECONDS)).isTrue();
                assertThat(child.exitValue()).as("routine process at +%ss", seconds).isZero();
            } finally {
                if (child.isAlive()) child.destroyForcibly();
            }
        }
    }

    public static void main(String[] args) {
        try (var app = new SpringApplicationBuilder(ShareroomApplication.class, Fixture.class).run(
                "--clock.offset=" + args[0], "--server.address=127.0.0.1", "--server.port=0", "--google.client.id=false",
                "--shareroom.push.worker.enabled=false", "--shareroom.notices.scheduler.enabled=false",
                "--shareroom.ai.worker.enabled=false", "--spring.session.jdbc.cleanup-cron=-")) {
            var db = app.getBean(JdbcTemplate.class);
            var routines = app.getBean(Routines.class);
            var jobs = app.getBean(PersonalPushJobs.class);
            if ("0".equals(args[0])) {
                for (var owner : List.of(DEFAULT, CUSTOM)) {
                    db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'clock',?,'합성')",
                            owner, owner.toString());
                    var endpoint = "https://push.example.test/" + owner;
                    db.update("""
                            INSERT INTO push_subscriptions(id,account_id,endpoint,endpoint_digest,p256dh,auth,registered_session_id)
                            VALUES(gen_random_uuid(),?,?,?,'unused','unused',gen_random_uuid())
                            """, owner, endpoint, ApiRequest.sha256(endpoint));
                    routines.setDefault(owner, template(routines, owner, "기본"));
                }
                var chosen = routines.prepare(CUSTOM, DAY, template(routines, CUSTOM, "선택")).entries().getFirst();
                routines.update(CUSTOM, DAY, chosen.id(), new Routines.Change(1, null, Routines.Status.SKIPPED,
                        null, false, null, false, null));
                assertThat(routines.day(DEFAULT, DAY).entries()).isEmpty();
                assertThat(jobs.due()).isEmpty();
                return;
            }
            routines.prepareReminderDays();
            routines.prepareReminderDays();
            assertThat(routines.day(DEFAULT, DAY).entries()).singleElement()
                    .satisfies(item -> assertThat(item.title()).isEqualTo("기본"));
            assertThat(routines.day(CUSTOM, DAY).entries()).singleElement().satisfies(item -> {
                assertThat(item.title()).isEqualTo("선택");
                assertThat(item.status()).isEqualTo(Routines.Status.SKIPPED);
            });
            var due = jobs.due();
            assertThat(due).hasSize(1);
            var job = due.getFirst();
            assertThat(job.owner()).isEqualTo(DEFAULT);
            assertThat(job.due().toInstant()).isEqualTo(Instant.parse("2028-02-28T15:00:00Z"));
            var claim = jobs.claim(job);
            assertThat(jobs.authorize(job, claim)).isTrue();
            jobs.finish(job, claim, new WebPushSender.Result(WebPushSender.Outcome.ACCEPTED, null, null));
            routines.prepareReminderDays();
            assertThat(jobs.claim(job)).isNull();
            assertThat(jobs.due()).isEmpty();
            assertThat(db.queryForObject("SELECT count(*) FROM personal_reminder_deliveries", Integer.class)).isOne();
        }
    }

    private static UUID template(Routines routines, UUID owner, String title) {
        var item = new Routines.Item(null, title, Routines.Repeat.DAILY, "00:00", null, true);
        return routines.create(owner, UUID.randomUUID(), title, List.of(item)).template().id();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean @Primary Clock fixedClock(@Value("${clock.offset}") int seconds) {
            return Clock.fixed(Instant.parse("2028-02-28T15:00:00Z").plusSeconds(seconds), ZoneOffset.UTC);
        }
    }
}

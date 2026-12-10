package com.oneul.shareroom.push.infrastructure;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;

import com.oneul.shareroom.push.application.NoticePushWorker;
import com.oneul.shareroom.push.application.ReminderWorker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "shareroom.push.worker.enabled", havingValue = "true")
@EnableScheduling
class ReminderWorkerConfiguration {
    @Bean(destroyMethod = "close")
    HttpClient webPushClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Bean
    WebPushSender.Transport webPushTransport(HttpClient webPushClient) {
        return request -> {
            var response = webPushClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try {
                response.body().close();
            } catch (IOException ignored) {
                // The provider status is already available. Cancel the unread response body.
            }
            return new WebPushSender.Response(response.statusCode(),
                    response.headers().firstValue("Retry-After").orElse(null));
        };
    }

    @Bean
    WebPushSender webPushSender(ObjectMapper json, Clock clock, WebPushSender.Transport transport,
            @Value("${SHAREROOM_VAPID_PUBLIC_KEY:}") String publicKey,
            @Value("${SHAREROOM_VAPID_PRIVATE_KEY:}") String privateKey,
            @Value("${SHAREROOM_PUSH_SUBJECT:}") String subject) {
        return new WebPushSender(publicKey, privateKey, subject, json, clock, transport);
    }

    @Bean
    ReminderWorker reminderWorker(ReminderJobs jobs, WebPushSender sender, Clock clock) {
        return new ReminderWorker(jobs, sender, clock);
    }

    @Bean
    NoticePushWorker noticePushWorker(NoticePushJobs jobs, WebPushSender sender) {
        return new NoticePushWorker(jobs, sender);
    }
}

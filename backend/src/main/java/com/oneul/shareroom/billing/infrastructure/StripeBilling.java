package com.oneul.shareroom.billing.infrastructure;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

import com.oneul.shareroom.api.ApiFailure;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@Component
public class StripeBilling {
    public static final String VERSION = "2024-06-20";
    public static final String PLAN = "TEAM_MONTHLY";
    private final int amount;
    private final String mode;
    private final RestClient client;
    private final Clock clock;
    private final String origin, price, apiKey, secret;

    @org.springframework.beans.factory.annotation.Autowired
    public StripeBilling(
            @Value("${SHAREROOM_STRIPE_KEY:}") String apiKey,
            @Value("${SHAREROOM_STRIPE_WEBHOOK_SECRET:}") String secret,
            @Value("${SHAREROOM_STRIPE_PRICE:}") String price,
            @Value("${SHAREROOM_PUBLIC_ORIGIN:http://localhost:5173}") String origin,
            @Value("${SHAREROOM_STRIPE_MODE:test}") String mode,
            @Value("${SHAREROOM_BILLING_AMOUNT_KRW:14900}") int amount,
            Clock clock) {
        this(
                apiKey,
                secret,
                price,
                origin,
                mode,
                amount,
                clock,
                URI.create("https://api.stripe.com"));
    }

    public StripeBilling(
            String apiKey,
            String secret,
            String price,
            String origin,
            String mode,
            int amount,
            Clock clock,
            URI endpoint) {
        this.mode = mode;
        this.amount = amount;
        this.apiKey = apiKey;
        this.price = price;
        this.secret = secret;
        this.origin = origin;
        this.clock = clock;
        var transport =
                new JdkClientHttpRequestFactory(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        transport.setReadTimeout(Duration.ofSeconds(10));
        this.client =
                RestClient.builder().baseUrl(endpoint.toString()).requestFactory(transport).build();
    }

    public boolean enabled() {
        return (testMode() || mode.equals("live"))
                && amount > 0
                && apiKey.startsWith("sk_" + mode + "_")
                && secret.startsWith("whsec_")
                && price.startsWith("price_");
    }

    public boolean testMode() {
        return mode.equals("test");
    }

    public int amount() {
        return amount;
    }

    public String mode() {
        return mode;
    }

    public String price() {
        return price;
    }

    public record Redirect(String url, Instant expiresAt) {}

    public record Session(String id, Redirect redirect) {}

    public Session checkout(UUID team, UUID order) {
        var form = new LinkedMultiValueMap<String, String>();
        form.set("mode", "subscription");
        form.set("line_items[0][price]", price);
        form.set("line_items[0][quantity]", "1");
        form.set("success_url", origin + "/teams/" + team);
        form.set("cancel_url", origin + "/teams/" + team);
        for (String prefix : new String[] {"metadata", "subscription_data[metadata]"}) {
            form.set(prefix + "[team]", team.toString());
            form.set(prefix + "[order]", order.toString());
            form.set(prefix + "[plan]", PLAN);
        }
        var result = post("/v1/checkout/sessions", form, order.toString());
        var id = result.path("id").asString("");
        if (!id.startsWith("cs_" + mode + "_")
                || result.path("amount_total").asLong(-1) != amount
                || !"krw".equals(result.path("currency").asString(""))
                || result.path("expires_at").asLong(0) <= clock.instant().getEpochSecond())
            throw new ApiFailure(BILLING_UNAVAILABLE);
        return new Session(
                id,
                new Redirect(
                        url(result, "checkout.stripe.com"),
                        Instant.ofEpochSecond(result.path("expires_at").asLong())));
    }

    public Redirect portal(UUID team, String customer) {
        var form = new LinkedMultiValueMap<String, String>();
        form.set("customer", customer);
        form.set("return_url", origin + "/teams/" + team);
        var result = post("/v1/billing_portal/sessions", form, UUID.randomUUID().toString());
        if (!customer.equals(result.path("customer").asString("")))
            throw new ApiFailure(BILLING_UNAVAILABLE);
        return new Redirect(url(result, "billing.stripe.com"), null);
    }

    public JsonNode subscription(String id) {
        try {
            return checked(
                    client.get()
                            .uri("/v1/subscriptions/{id}", id)
                            .headers(h -> h.setBearerAuth(apiKey))
                            .header("Stripe-Version", VERSION)
                            .retrieve()
                            .body(JsonNode.class));
        } catch (RestClientException ex) {
            throw new ApiFailure(BILLING_UNAVAILABLE);
        }
    }

    private JsonNode checked(JsonNode result) {
        if (result == null
                || !result.path("livemode").isBoolean()
                || result.path("livemode").asBoolean() == testMode())
            throw new ApiFailure(BILLING_UNAVAILABLE);
        return result;
    }

    private JsonNode post(String path, LinkedMultiValueMap<String, String> form, String key) {
        if (!enabled()) throw new ApiFailure(BILLING_UNAVAILABLE);
        try {
            var result =
                    client.post()
                            .uri(path)
                            .headers(h -> h.setBearerAuth(apiKey))
                            .header("Stripe-Version", VERSION)
                            .header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                            .body(form)
                            .retrieve()
                            .body(JsonNode.class);
            return checked(result);
        } catch (RestClientException ex) {
            throw new ApiFailure(BILLING_UNAVAILABLE);
        }
    }

    private static String url(JsonNode result, String host) {
        URI uri;
        try {
            uri = URI.create(result.path("url").asString(""));
        } catch (IllegalArgumentException ex) {
            throw new ApiFailure(BILLING_UNAVAILABLE);
        }
        if (!"https".equals(uri.getScheme())
                || !host.equals(uri.getHost())
                || uri.getUserInfo() != null
                || uri.getPort() != -1) throw new ApiFailure(BILLING_UNAVAILABLE);
        return uri.toString();
    }

    public void verify(byte[] body, String signature) {
        if (!enabled()) throw new ApiFailure(BILLING_UNAVAILABLE);
        if (signature == null) throw new ApiFailure(INVALID_PROVIDER_SIGNATURE);
        long time = 0;
        var candidates = new ArrayList<byte[]>();
        try {
            for (String item : signature.split(",")) {
                String field = item.trim();
                if (field.startsWith("t=")) time = Long.parseLong(field.substring(2));
                if (field.startsWith("v1=") && field.length() == 67)
                    candidates.add(HexFormat.of().parseHex(field.substring(3)));
            }
            long now = clock.instant().getEpochSecond();
            if (time < now - 300 || time > now + 300)
                throw new ApiFailure(INVALID_PROVIDER_SIGNATURE);
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((time + ".").getBytes(StandardCharsets.US_ASCII));
            var digest = mac.doFinal(body);
            if (candidates.stream()
                    .noneMatch(candidate -> MessageDigest.isEqual(digest, candidate)))
                throw new ApiFailure(INVALID_PROVIDER_SIGNATURE);
        } catch (IllegalArgumentException ex) {
            throw new ApiFailure(INVALID_PROVIDER_SIGNATURE);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}

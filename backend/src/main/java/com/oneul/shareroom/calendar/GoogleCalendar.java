package com.oneul.shareroom.calendar;

import static com.oneul.shareroom.api.ApiFailure.Reason.SERVER_ERROR;

import com.oneul.shareroom.api.ApiFailure;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

@Component
class GoogleCalendar {
    static final String SCOPE = "https://www.googleapis.com/auth/calendar.events.readonly";
    private static final String TOKEN = "https://oauth2.googleapis.com/token";
    private static final String EVENTS =
            "https://www.googleapis.com/calendar/v3/calendars/primary/events";
    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final SecureRandom random = new SecureRandom();
    private final ObjectMapper json;
    private final String clientId, secret, key, redirect;

    GoogleCalendar(
            ObjectMapper json,
            @Value("${google.client.id:}") String clientId,
            @Value("${google.client.secret:}") String secret,
            @Value("${SHAREROOM_CALENDAR_KEY:}") String key,
            @Value("${SHAREROOM_PUBLIC_ORIGIN:http://localhost:5173}") URI origin) {
        this.json = json;
        this.clientId = clientId;
        this.secret = secret;
        this.key = key;
        this.redirect = origin.resolve("/api/calendar/oauth/callback").toString();
    }

    String authorization(UUID state, String challenge) {
        encryptionKey();
        if (clientId.isBlank() || secret.isBlank()) throw new ApiFailure(SERVER_ERROR);
        return "https://accounts.google.com/o/oauth2/v2/auth?"
                + form(
                        Map.of(
                                "client_id",
                                clientId,
                                "redirect_uri",
                                redirect,
                                "response_type",
                                "code",
                                "scope",
                                SCOPE,
                                "state",
                                state.toString(),
                                "access_type",
                                "offline",
                                "prompt",
                                "consent",
                                "code_challenge",
                                challenge,
                                "code_challenge_method",
                                "S256"));
    }

    String exchange(String code, String verifier) {
        JsonNode token =
                token(
                        Map.of(
                                "grant_type",
                                "authorization_code",
                                "code",
                                code,
                                "code_verifier",
                                verifier,
                                "redirect_uri",
                                redirect));
        if (!Arrays.asList(token.path("scope").asString("").split(" ")).contains(SCOPE))
            throw new ApiFailure(SERVER_ERROR);
        return required(token, "refresh_token");
    }

    List<Item> events(String refreshToken, Instant now) {
        String access =
                required(
                        token(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken)),
                        "access_token");
        var items = new ArrayList<Item>();
        var params =
                new HashMap<>(
                        Map.of(
                                "singleEvents",
                                "true",
                                "maxResults",
                                "2500",
                                "timeMin",
                                now.minus(Duration.ofDays(30)).toString(),
                                "timeMax",
                                now.plus(Duration.ofDays(90)).toString(),
                                "fields",
                                "nextPageToken,items(id,status,summary,start,end)"));
        for (int page = 0; page < 20; page++) {
            JsonNode result =
                    request(
                            HttpRequest.newBuilder(URI.create(EVENTS + "?" + form(params)))
                                    .header("Authorization", "Bearer " + access));
            if (!result.path("items").isArray()) throw new ApiFailure(SERVER_ERROR);
            for (var event : result.path("items")) {
                if ("cancelled".equals(event.path("status").asString(""))) continue;
                String title = event.path("summary").asString("").strip();
                if (title.isEmpty()) title = "외부 약속";
                if (title.codePointCount(0, title.length()) > 120)
                    title = title.substring(0, title.offsetByCodePoints(0, 120));
                items.add(
                        new Item(
                                required(event, "id"),
                                title,
                                instant(event.path("start")),
                                instant(event.path("end")),
                                event.path("start").has("date")));
            }
            if (!result.hasNonNull("nextPageToken")) return items;
            params.put("pageToken", required(result, "nextPageToken"));
        }
        throw new ApiFailure(SERVER_ERROR);
    }

    private static Instant instant(JsonNode when) {
        if (when.has("date"))
            return LocalDate.parse(required(when, "date"))
                    .atStartOfDay(ZoneId.of("Asia/Seoul"))
                    .toInstant();
        return OffsetDateTime.parse(required(when, "dateTime")).toInstant();
    }

    private JsonNode token(Map<String, String> fields) {
        var params = new HashMap<>(fields);
        params.put("client_id", clientId);
        params.put("client_secret", secret);
        return request(
                HttpRequest.newBuilder(URI.create(TOKEN))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form(params))));
    }

    JsonNode request(HttpRequest.Builder builder) {
        try {
            var result =
                    client.send(
                            builder.timeout(Duration.ofSeconds(10)).build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            try (var input = result.body()) {
                if (result.statusCode() != 200) throw new ApiFailure(SERVER_ERROR);
                byte[] body = input.readNBytes(4_000_001);
                if (body.length > 4_000_000) throw new ApiFailure(SERVER_ERROR);
                return json.readTree(body);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ApiFailure(SERVER_ERROR);
        } catch (java.io.IOException | tools.jackson.core.JacksonException failed) {
            throw new ApiFailure(SERVER_ERROR);
        }
    }

    private static String required(JsonNode node, String name) {
        String value = node.path(name).asString("");
        if (value.isBlank()) throw new ApiFailure(SERVER_ERROR);
        return value;
    }

    private static String form(Map<String, String> params) {
        return params.entrySet().stream()
                .map(
                        e ->
                                e.getKey()
                                        + "="
                                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private SecretKeySpec encryptionKey() {
        try {
            byte[] bytes = Base64.getDecoder().decode(key);
            if (bytes.length == 32) return new SecretKeySpec(bytes, "AES");
        } catch (IllegalArgumentException invalid) {
            /* report missing configuration without credentials */
        }
        throw new ApiFailure(SERVER_ERROR);
    }

    byte[] encrypt(UUID owner, String token) {
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] ciphertext =
                crypt(Cipher.ENCRYPT_MODE, owner, nonce, token.getBytes(StandardCharsets.UTF_8));
        return ByteBuffer.allocate(12 + ciphertext.length).put(nonce).put(ciphertext).array();
    }

    String decrypt(UUID owner, byte[] stored) {
        return new String(
                crypt(
                        Cipher.DECRYPT_MODE,
                        owner,
                        Arrays.copyOf(stored, 12),
                        Arrays.copyOfRange(stored, 12, stored.length)),
                StandardCharsets.UTF_8);
    }

    private byte[] crypt(int mode, UUID owner, byte[] nonce, byte[] data) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, encryptionKey(), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(owner.toString().getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException failure) {
            throw new ApiFailure(SERVER_ERROR);
        }
    }

    record Item(String externalId, String title, Instant start, Instant end, boolean allDay) {}
}

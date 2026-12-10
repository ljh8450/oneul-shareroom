package com.oneul.shareroom.meeting.live.infrastructure;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MediaIce {
    public record Server(List<String> urls, String username, String credential) {}
    public record Configuration(List<Server> iceServers, String iceTransportPolicy) {}

    private final List<String> stun;
    private final List<String> turn;
    private final String secret;
    private final boolean relayOnly;

    MediaIce(@Value("${shareroom.media.stun:}") String stun, @Value("${shareroom.media.turn:}") String turn,
            @Value("${shareroom.media.secret:}") String secret, @Value("${shareroom.media.relay-only:false}") boolean relayOnly) {
        this.stun = urls(stun, "stuns?");
        this.turn = urls(turn, "turns?");
        this.secret = secret;
        this.relayOnly = relayOnly;
        if (this.turn.isEmpty() != secret.isBlank() || (relayOnly && this.turn.isEmpty()))
            throw new IllegalArgumentException("TURN URLs and shared secret must be configured together for relay.");
    }

    private static List<String> urls(String value, String scheme) {
        return Arrays.stream(value.split(",")).map(String::strip).filter(url -> !url.isEmpty()).peek(url -> {
            if (!url.matches(scheme + ":[^@/\\s]+")) throw new IllegalArgumentException("Invalid ICE server URL.");
        }).toList();
    }

    public Configuration forPeer(UUID peer) {
        var servers = new ArrayList<Server>();
        if (!stun.isEmpty()) servers.add(new Server(stun, null, null));
        if (!turn.isEmpty()) {
            String username = (Instant.now().getEpochSecond() + 3600) + ":" + peer;
            try {
                var mac = Mac.getInstance("HmacSHA1");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
                var credential = Base64.getEncoder().encodeToString(mac.doFinal(username.getBytes(StandardCharsets.UTF_8)));
                servers.add(new Server(turn, username, credential));
            } catch (GeneralSecurityException unavailable) {
                throw new IllegalStateException("TURN credential generation unavailable", unavailable);
            }
        }
        return new Configuration(servers, relayOnly ? "relay" : "all");
    }
}

package com.oneul.shareroom.chat;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.CloseReason;
import jakarta.websocket.DeploymentException;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerContainer;
import jakarta.websocket.server.ServerEndpointConfig;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static jakarta.websocket.CloseReason.CloseCodes.*;

/** Single-instance delivery and optional badge reads. HTTP remains authoritative across disconnects. */
@RestController
class ChatSockets {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(ChatSockets.class);
    private final Set<Peer> peers = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor delivery = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), Thread.ofPlatform().daemon().name("chat-delivery").factory());
    private final java.util.concurrent.ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("chat-heartbeat").factory());
    private final ChatAudience audience;
    private final ObjectMapper json;
    private final String origin;

    ChatSockets(ChatAudience audience, ObjectMapper json,
            @Value("${SHAREROOM_PUBLIC_ORIGIN:http://localhost:5173}") String origin) {
        this.audience = audience;
        this.json = json;
        this.origin = origin.replaceFirst("/$", "");
    }

    @PostConstruct
    void start() {
        heartbeat.scheduleWithFixedDelay(() -> peers.forEach(Peer::pulse), 45, 45, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        heartbeat.shutdownNow();
        delivery.shutdownNow();
        peers.forEach(peer -> peer.close(GOING_AWAY));
    }

    // Upgrade inside MVC so the regular security chain and Spring Session still own authentication.
    @GetMapping("/api/{scope:friends|teams}/{id}/chat/live")
    void upgrade(@PathVariable String scope, @PathVariable String id, @AuthenticationPrincipal AccountOidcUser user,
            HttpServletRequest request, HttpServletResponse response) throws IOException, DeploymentException {
        if (!Collections.list(request.getHeaders("Origin")).equals(List.of(origin))) throw new ApiFailure(FORBIDDEN);
        if (!"GET".equals(request.getMethod()) || !"websocket".equalsIgnoreCase(request.getHeader("Upgrade"))
                || !"13".equals(request.getHeader("Sec-WebSocket-Version")) || request.getQueryString() != null
                || request.getHeader("Sec-WebSocket-Key") == null) throw new ApiFailure(VALIDATION_FAILED);
        var session = request.getSession(false);
        if (session == null) throw new ApiFailure(AUTH_REQUIRED);
        var viewer = new ChatAudience.Viewer(accountId(user), session.getId(), null);
        var kind = scope.equals("teams") ? ChatFile.Room.TEAM : ChatFile.Room.FRIEND;
        UUID room = parseUuid(id);
        var grant = audience.grants(kind, room, List.of(viewer), null);
        if (!grant.allowed()[0]) throw new ApiFailure(NOT_FOUND);
        var peer = new Peer(kind, room, new ChatAudience.Viewer(viewer.actor(), viewer.session(), grant.joined()));
        var container = (ServerContainer) request.getServletContext().getAttribute(ServerContainer.class.getName());
        var config = ServerEndpointConfig.Builder.create(Peer.class, request.getRequestURI())
                .configurator(new ServerEndpointConfig.Configurator() {
                    @Override public <T> T getEndpointInstance(Class<T> type) { return type.cast(peer); }
                }).build();
        container.upgradeHttpToWebSocket(request, response, config, Map.of());
    }

    @TransactionalEventListener
    public void committed(ChatPosted event) {
        if (peers.stream().noneMatch(peer -> peer.matches(event))) return;
        try {
            delivery.execute(() -> deliver(event));
        } catch (RejectedExecutionException overflow) {
            // Force reconciliation instead of silently jumping past a dropped event.
            peers.stream().filter(peer -> peer.matches(event)).forEach(peer -> peer.close(TRY_AGAIN_LATER));
        }
    }

    private void deliver(ChatPosted event) {
        var targets = peers.stream().filter(peer -> peer.matches(event)).toList();
        if (targets.isEmpty()) return;
        try {
            var entry = event.entry();
            var grants = audience.grants(event.kind(), event.room(), targets.stream().map(p -> p.viewer).toList(),
                    entry == null ? null : entry.actor());
            // Invitations can change state, so always re-read those through the history API.
            String mine = entry == null ? "{\"type\":\"refresh\"}" : frame(entry, grants.author(), true);
            String theirs = entry == null ? mine : frame(entry, grants.author(), false);
            for (int i = 0; i < targets.size(); i++) {
                Peer peer = targets.get(i);
                if (!grants.allowed()[i]) peer.close(VIOLATED_POLICY);
                else peer.send(entry != null && entry.actor().equals(peer.viewer.actor()) ? mine : theirs, false);
            }
        } catch (RuntimeException failure) {
            LOG.warn("Chat delivery failed ({})", failure.getClass().getSimpleName());
            targets.forEach(peer -> peer.close(UNEXPECTED_CONDITION));
        }
    }

    private String frame(ChatPosted.Entry entry, String name, boolean mine) {
        return json.writeValueAsString(Map.of("type", "message", "message", entry.message(name, mine),
                "previous", entry.previous()));
    }

    private final class Peer extends Endpoint {
        private final ChatFile.Room kind;
        private final UUID room;
        private final ChatAudience.Viewer viewer;
        private final long deadline = System.nanoTime() + TimeUnit.HOURS.toNanos(1);
        private boolean writing;
        private String pending;
        private int sequence;
        private long lastRequest;
        private Session socket;

        Peer(ChatFile.Room kind, UUID room, ChatAudience.Viewer viewer) {
            this.kind = kind;
            this.room = room;
            this.viewer = viewer;
        }

        boolean matches(ChatPosted event) {
            return event.kind() == kind && event.room().equals(room);
        }

        @Override public void onOpen(Session session, EndpointConfig config) {
            socket = session;
            session.setMaxTextMessageBufferSize(128);
            session.setMaxBinaryMessageBufferSize(128);
            session.setMaxIdleTimeout(120_000);
            session.getAsyncRemote().setSendTimeout(3_000);
            session.addMessageHandler(String.class, this::badge);
            session.addMessageHandler(java.nio.ByteBuffer.class, data -> close(VIOLATED_POLICY));
            synchronized (peers) {
                if (peers.size() >= 256 || peers.stream().filter(p -> p.viewer.actor().equals(viewer.actor())).count() >= 4) {
                    close(TRY_AGAIN_LATER);
                    return;
                }
                peers.add(this);
                send(json.writeValueAsString(Map.of("type", "ready", "viewer", viewer.actor(), "badge", true)), false);
            }
        }

        @Override public void onClose(Session session, CloseReason reason) { peers.remove(this); }
        @Override public void onError(Session session, Throwable cause) { close(UNEXPECTED_CONDITION); }

        void pulse() {
            if (System.nanoTime() - deadline >= 0) close(GOING_AWAY);
            else send(".", true);
        }

        // A single ordered text handler per connection. No account, room or count from the client.
        private void badge(String request) {
            long now = System.nanoTime();
            if (!peers.contains(this) || now - deadline >= 0 || !request.equals("badge:" + (sequence + 1))
                    || sequence > 0 && now - lastRequest < TimeUnit.MILLISECONDS.toNanos(300)) {
                close(VIOLATED_POLICY);
                return;
            }
            sequence++;
            lastRequest = now;
            try {
                var count = audience.badge(kind, room, viewer);
                if (count.isEmpty()) close(VIOLATED_POLICY);
                else send(json.writeValueAsString(Map.of("type", "badge", "seq", sequence, "count", count.getAsLong())), false);
            } catch (RuntimeException failure) {
                close(UNEXPECTED_CONDITION);
            }
        }

        // Serialize a badge and a delivery arriving together. Keep at most one waiting frame.
        void send(String frame, boolean pulse) {
            if (!peers.contains(this)) return;
            boolean busy;
            synchronized (this) {
                busy = writing;
                if (!busy) writing = true;
                else if (pulse) return;
                else if (pending == null) {
                    pending = frame;
                    return;
                }
            }
            if (busy) close(TRY_AGAIN_LATER);
            else write(frame);
        }

        private void write(String frame) {
            try {
                socket.getAsyncRemote().sendText(frame, result -> {
                    if (!result.isOK()) {
                        close(UNEXPECTED_CONDITION);
                        return;
                    }
                    String next;
                    synchronized (this) {
                        next = pending;
                        pending = null;
                        writing = next != null;
                    }
                    if (next != null && peers.contains(this)) write(next);
                });
            } catch (RuntimeException closed) {
                close(UNEXPECTED_CONDITION);
            }
        }

        void close(CloseReason.CloseCode code) {
            peers.remove(this);
            try {
                if (socket.isOpen()) socket.close(new CloseReason(code, ""));
            } catch (IOException | IllegalStateException ignored) { /* peer disconnected */ }
        }
    }
}

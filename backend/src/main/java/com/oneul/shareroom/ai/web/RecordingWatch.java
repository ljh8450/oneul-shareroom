package com.oneul.shareroom.ai.web;

import com.oneul.shareroom.ai.application.AiSources;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static jakarta.websocket.CloseReason.CloseCodes.*;

/** A short lived, same-origin channel for active microphones. Never receives media. */
@RestController
class RecordingWatch {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(RecordingWatch.class);
    private static final Pattern TICK = Pattern.compile("([1-9][0-9]?):([0-9a-f]{32})");
    private final Set<Peer> peers = ConcurrentHashMap.newKeySet();
    private final AiSources sources;
    private final String origin;

    RecordingWatch(AiSources sources, @Value("${SHAREROOM_PUBLIC_ORIGIN:http://localhost:5173}") String origin) {
        this.sources = sources;
        this.origin = origin.replaceFirst("/$", "");
    }

    @PreDestroy
    void stop() {
        peers.forEach(peer -> peer.close(GOING_AWAY));
    }

    @GetMapping(AiController.CONSENT + "/watch")
    void watch(@PathVariable UUID team, @PathVariable UUID meeting, @AuthenticationPrincipal AccountOidcUser user,
               HttpServletRequest request, HttpServletResponse response) throws IOException, DeploymentException {
        if (!Collections.list(request.getHeaders("Origin")).equals(List.of(origin))) throw new ApiFailure(FORBIDDEN);
        if (!"GET".equals(request.getMethod()) || request.getQueryString() != null
                || !"websocket".equalsIgnoreCase(request.getHeader("Upgrade"))
                || !"13".equals(request.getHeader("Sec-WebSocket-Version"))
                || request.getHeader("Sec-WebSocket-Key") == null) throw new ApiFailure(VALIDATION_FAILED);
        var session = request.getSession(false);
        if (session == null) throw new ApiFailure(AUTH_REQUIRED);
        var peer = new Peer(sources.recorder(team, meeting, accountId(user)), session.getId());
        var container = (ServerContainer) request.getServletContext().getAttribute(ServerContainer.class.getName());
        var config = ServerEndpointConfig.Builder.create(Peer.class, request.getRequestURI())
                .configurator(new ServerEndpointConfig.Configurator() {
                    @Override public <T> T getEndpointInstance(Class<T> type) { return type.cast(peer); }
                }).build();
        container.upgradeHttpToWebSocket(request, response, config, Map.of());
    }

    private final class Peer extends Endpoint {
        private final AiSources.Recorder viewer;
        private final String sessionId;
        private final long started = System.nanoTime();
        private final AtomicBoolean writing = new AtomicBoolean();
        private Session socket;
        private int next = 1;
        private long last;
        private String revision;

        Peer(AiSources.Recorder viewer, String sessionId) {
            this.viewer = viewer;
            this.sessionId = sessionId;
        }

        @Override public void onOpen(Session session, EndpointConfig config) {
            socket = session;
            session.setMaxTextMessageBufferSize(128);
            session.setMaxBinaryMessageBufferSize(128);
            session.setMaxIdleTimeout(5_000);
            session.getAsyncRemote().setSendTimeout(800);
            session.addMessageHandler(String.class, this::check);
            session.addMessageHandler(java.nio.ByteBuffer.class, ignored -> close(VIOLATED_POLICY));
            boolean admitted;
            synchronized (peers) {
                admitted = peers.size() < 128 &&
                        peers.stream().filter(p -> p.viewer.actor().equals(viewer.actor())).count() < 2;
                if (admitted) peers.add(this);
            }
            if (!admitted) close(TRY_AGAIN_LATER);
            else send("ready:" + viewer.actor());
        }

        @Override public void onClose(Session session, CloseReason reason) { peers.remove(this); }
        @Override public void onError(Session session, Throwable error) { close(UNEXPECTED_CONDITION); }

        // Jakarta serializes inbound callbacks per connection. Bound both the request
        // rate and the lifetime. No retry queue, cached permission or client-selected room.
        private void check(String text) {
            if (!peers.contains(this)) return;
            var tick = TICK.matcher(text);
            long now = System.nanoTime();
            if (!tick.matches() || next > 60 || Integer.parseInt(tick.group(1)) != next
                    || (next > 1 && now - last < TimeUnit.MILLISECONDS.toNanos(700))
                    || (revision != null && !revision.equals(tick.group(2)))
                    || now - started > TimeUnit.SECONDS.toNanos(65)) {
                close(VIOLATED_POLICY);
                return;
            }
            last = now;
            revision = tick.group(2);
            try {
                if (!sources.stillRecording(viewer, sessionId, revision)) close(VIOLATED_POLICY);
                else if (System.nanoTime() - now >= TimeUnit.MILLISECONDS.toNanos(850)) close(TRY_AGAIN_LATER);
                else send("ok:" + next++);
            } catch (RuntimeException failed) {
                LOG.warn("Microphone permission check failed ({})", failed.getClass().getSimpleName());
                close(UNEXPECTED_CONDITION);
            }
        }

        private void send(String text) {
            if (!peers.contains(this)) return;
            if (!writing.compareAndSet(false, true)) {
                close(TRY_AGAIN_LATER);
                return;
            }
            try {
                socket.getAsyncRemote().sendText(text, result -> {
                    writing.set(false);
                    if (!result.isOK()) close(UNEXPECTED_CONDITION);
                });
            } catch (RuntimeException closed) {
                close(UNEXPECTED_CONDITION);
            }
        }

        void close(CloseReason.CloseCode code) {
            peers.remove(this);
            try {
                if (socket != null && socket.isOpen()) socket.close(new CloseReason(code, ""));
            } catch (IOException | IllegalStateException ignored) { /* already disconnected */ }
        }
    }
}

package com.oneul.shareroom.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

/** Confirms this publication with the meeting server while its browser document is suspended. */
final class NativeScreenLease {
    private final String endpoint, grant;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private ScheduledFuture<?> poll;
    // Only the main looper reads or writes the browser's current set of sinks.
    private Set<String> sinks;
    private long revision;
    private boolean closed;

    NativeScreenLease(String origin, String grant, JSONArray receivers) throws JSONException {
        if (!grant.matches("[A-Za-z0-9_-]{43}")) throw new IllegalArgumentException("Invalid screen grant");
        this.endpoint = origin + "/api/native-screen/lease";
        this.grant = grant;
        receivers(receivers);
    }

    void receivers(JSONArray ids) throws JSONException {
        Set<String> next = ids(ids);
        if (!next.equals(sinks)) {
            sinks = next;
            revision++;
        }
    }

    private static Set<String> ids(JSONArray array) throws JSONException {
        Set<String> result = new HashSet<>();
        for (int i = 0; i < array.length(); i++) result.add(array.getString(i));
        return result;
    }

    boolean started() { return poll != null; }

    void start() {
        if (closed || started()) return;
        schedule(0);
    }

    private void schedule(long delaySeconds) {
        long sentRevision = revision;
        poll = worker.schedule(() -> {
            try {
                Set<String> active = request(false);
                CaptureLink.main.post(() -> {
                    if (closed) return;
                    if (sentRevision != revision) { schedule(0); return; }
                    if (active == null || !active.containsAll(sinks)) { CaptureLink.denied(this); return; }
                    CaptureLink.checked(this);
                    schedule(2);
                });
            } catch (IOException | JSONException error) {
                // Only an authorized reply can reset the native 12-second deadline.
                CaptureLink.main.post(() -> { if (!closed) schedule(1); });
            }
        }, delaySeconds, TimeUnit.SECONDS);
    }

    private Set<String> request(boolean stop) throws IOException, JSONException {
        var url = new URL(stop ? endpoint + "?stop=true" : endpoint);
        var conn = (HttpsURLConnection) url.openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(3500);
            conn.setUseCaches(false);
            conn.setRequestProperty("Authorization", "Bearer " + grant);
            int status = conn.getResponseCode();
            if (status >= 400 && status < 500) return null;
            if (status != 200) throw new IOException("Server unavailable");
            try (InputStream input = conn.getInputStream();
                 var reader = new java.io.BufferedReader(new java.io.InputStreamReader(input, StandardCharsets.UTF_8))) {
                StringBuilder json = new StringBuilder();
                char[] chars = new char[1024];
                int count;
                while ((count = reader.read(chars)) != -1) {
                    json.append(chars, 0, count);
                    if (json.length() > 65536) throw new IOException("Oversized room roster");
                }
                return ids(new JSONArray(json.toString()));
            }
        } finally { conn.disconnect(); }
    }

    void close() {
        if (closed) return;
        closed = true;
        if (poll != null) poll.cancel(false);
        worker.execute(() -> {
            try { request(true); } catch (IOException | JSONException ignored) { }
        });
        worker.shutdown();
    }
}

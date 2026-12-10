package com.oneul.shareroom.mobile;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.browser.customtabs.CustomTabsSession;
import org.json.JSONObject;
import java.util.UUID;

// Accessed on the main looper. A fresh web peer and screen lease are required for every capture.
final class CaptureLink {
    static final Handler main = new Handler(Looper.getMainLooper());
    private static Context app;
    private static CustomTabsSession channel;
    private static String request;
    private static boolean choosing;
    private static NativeScreenLease nativeLease;
    private static long reservedAt;
    private static final Runnable expired = () -> end("회차 연결이 만료되어 공유를 중지했어요.");
    private static final Runnable hello = new Runnable() {
        public void run() {
            if (channel != null) { channel.postMessage("shareroom-capture-v1", null); main.postDelayed(this, 1000); }
        }
    };
    static void attach(Context ctx, CustomTabsSession session) {
        if (channel != null) detach(channel);
        app = ctx.getApplicationContext();
        channel = session;
        hello.run();
    }
    static void detach(CustomTabsSession session) {
        if (channel == null || channel != session) return;
        end("회차 화면을 닫아 공유를 중지했어요.");
        main.removeCallbacks(hello);
        channel = null;
    }
    static boolean active(String id) { return id != null && id.equals(request); }
    static boolean choose(String id) {
        if (!active(id) || choosing || SystemClock.elapsedRealtime() - reservedAt > 60000) return false;
        choosing = true;
        return true;
    }
    static void send(String id, String type, String value) {
        if (!active(id) || channel == null) return;
        try {
            String message = new JSONObject().put("id", id).put("type", type).put("value", value).toString();
            channel.postMessage(message, null);
        } catch (org.json.JSONException ignored) { }
    }
    static void receive(CustomTabsSession session, String message) {
        if (session == null || session != channel || message == null || message.length() > 65536) return;
        if ("ready".equals(message)) { main.removeCallbacks(hello); return; }
        try {
            JSONObject data = new JSONObject(message);
            String id = UUID.fromString(data.getString("id")).toString();
            String type = data.getString("type");
            if ("reserve".equals(type) && request == null) {
                String value = data.optString("value", "");
                if (!value.isEmpty()) {
                    var grant = new JSONObject(value);
                    nativeLease = new NativeScreenLease(app.getString(R.string.meeting_origin),
                            grant.getString("grant"), grant.getJSONArray("receivers"));
                }
                request = id;
                reservedAt = SystemClock.elapsedRealtime();
                renew();
                send(id, "reserved", "");
            } else if (active(id)) {
                if ("lease".equals(type)) {
                    if (nativeLease != null) nativeLease.receivers(new org.json.JSONArray(data.getString("value")));
                    if (nativeLease == null || !nativeLease.started()) renew();
                }
                if ("stop".equals(type)) end("화면 공유를 중지했어요.");
                if ("answer".equals(type)) CaptureService.answer(id, data.getString("value"));
            }
        } catch (org.json.JSONException | IllegalArgumentException ignored) { }
    }
    static void captureStarted() {
        if (nativeLease != null) nativeLease.start();
    }
    static void checked(NativeScreenLease lease) {
        if (nativeLease == lease) renew();
    }
    static void denied(NativeScreenLease lease) {
        if (nativeLease == lease) end("회차 참가자 또는 발표 권한이 바뀌어 공유를 중지했어요.");
    }
    private static void renew() {
        main.removeCallbacks(expired);
        main.postDelayed(expired, 12000);
    }
    static void end(String reason) {
        if (request == null) return;
        send(request, "ended", reason);
        if (nativeLease != null) {
            nativeLease.close();
            nativeLease = null;
        }
        request = null;
        choosing = false;
        main.removeCallbacks(expired);
        if (app != null) app.stopService(new Intent(app, CaptureService.class));
    }
}

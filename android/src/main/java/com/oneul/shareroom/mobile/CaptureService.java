package com.oneul.shareroom.mobile;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.IBinder;
import org.webrtc.*;
import java.util.Collections;

public final class CaptureService extends Service {
    private static CaptureService current;
    private String request;
    private EglBase egl;
    private PeerConnectionFactory factory;
    private SurfaceTextureHelper helper;
    private ScreenCapturerAndroid capturer;
    private VideoSource source;
    private VideoTrack track;
    private PeerConnection pc;
    private boolean started, offered;

    static void answer(String id, String sdp) {
        if (current != null && id.equals(current.request) && current.pc != null)
            current.pc.setRemoteDescription(current.new Sdp(), new SessionDescription(SessionDescription.Type.ANSWER, sdp));
    }
    private void failed() {
        CaptureLink.main.post(() -> { if (CaptureLink.active(request)) CaptureLink.end("앱 영상 연결이 끊겼어요. 다시 공유해 주세요."); });
    }
    private class Sdp implements SdpObserver {
        public void onSetSuccess() {}
        public void onCreateSuccess(SessionDescription d) {}
        public void onCreateFailure(String message) { failed(); }
        public void onSetFailure(String message) { failed(); }
    }
    private void offer() {
        if (offered || pc == null || !CaptureLink.active(request)) return;
        SessionDescription d = pc.getLocalDescription();
        if (d == null) return;
        offered = true;
        CaptureLink.send(request, "offer", d.description);
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (Build.VERSION.SDK_INT < 34 || intent == null || "STOP".equals(intent.getAction())) {
            if (CaptureLink.active(request)) CaptureLink.end("화면 공유를 중지했어요.");
            stopSelf();
            return START_NOT_STICKY;
        }
        String id = intent.getStringExtra("id");
        Intent consent = intent.getParcelableExtra("consent", Intent.class);
        if (!CaptureLink.active(id) || consent == null) { stopSelf(); return START_NOT_STICKY; }
        if (started) return START_NOT_STICKY;
        current = this;
        request = id;
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel("screen", "회차 화면 공유", NotificationManager.IMPORTANCE_LOW));
            PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, CaptureService.class).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE);
            startForeground(104, new Notification.Builder(this, "screen").setSmallIcon(R.drawable.notification_icon)
                    .setContentTitle("회차에 선택한 앱 공유 중").setOngoing(true)
                    .addAction(new Notification.Action.Builder(null, "공유 중지", stop).build()).build(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            startCapture(consent);
        } catch (RuntimeException error) { failed(); }
        return START_NOT_STICKY;
    }
    private void startCapture(Intent consent) {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions());
        egl = EglBase.create();
        factory = PeerConnectionFactory.builder().setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext())).createPeerConnectionFactory();
        helper = SurfaceTextureHelper.create("meeting-screen", egl.getEglBaseContext());
        source = factory.createVideoSource(true);
        track = factory.createVideoTrack("selected-app", source);
        capturer = new ScreenCapturerAndroid(consent, new MediaProjection.Callback() {
            @Override public void onStop() { CaptureLink.main.post(() -> {
                if (CaptureLink.active(request)) CaptureLink.end("시스템에서 화면 공유를 중지했어요.");
            }); }
        });
        capturer.initialize(helper, this, source.getCapturerObserver());
        capturer.startCapture(720, 1280, 15);
        started = true;
        // This peer delivers a screen track to Chrome on this device. Chrome owns the authenticated room peers.
        pc = factory.createPeerConnection(new PeerConnection.RTCConfiguration(Collections.emptyList()), new PeerConnection.Observer() {
            public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) CaptureLink.main.post(() -> offer());
            }
            public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                if (state == PeerConnection.IceConnectionState.FAILED) failed();
            }
            public void onSignalingChange(PeerConnection.SignalingState s) {}
            public void onIceConnectionReceivingChange(boolean receiving) {}
            public void onIceCandidate(IceCandidate c) {}
            public void onIceCandidatesRemoved(IceCandidate[] c) {}
            public void onAddStream(MediaStream s) {}
            public void onRemoveStream(MediaStream s) {}
            public void onDataChannel(DataChannel channel) {}
            public void onRenegotiationNeeded() {}
        });
        if (pc == null) { failed(); return; }
        pc.addTrack(track, Collections.singletonList("screen"));
        pc.createOffer(new Sdp() {
            @Override public void onCreateSuccess(SessionDescription d) {
                CaptureLink.main.post(() -> { if (pc != null) pc.setLocalDescription(new Sdp() {
                    @Override public void onSetSuccess() { CaptureLink.main.postDelayed(() -> offer(), 2500); }
                }, d); });
            }
        }, new MediaConstraints());
    }
    @Override public void onDestroy() {
        if (current == this) current = null;
        if (CaptureLink.active(request)) CaptureLink.end("화면 공유를 중지했어요.");
        if (track != null) track.setEnabled(false);
        if (pc != null) { pc.close(); pc.dispose(); pc = null; }
        if (started) capturer.stopCapture();
        if (capturer != null) capturer.dispose();
        if (track != null) track.dispose();
        if (source != null) source.dispose();
        if (helper != null) helper.dispose();
        if (factory != null) factory.dispose();
        if (egl != null) egl.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}

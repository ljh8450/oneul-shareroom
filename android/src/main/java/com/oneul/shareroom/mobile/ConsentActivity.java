package com.oneul.shareroom.mobile;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;

public final class ConsentActivity extends Activity {
    private String request;
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT < 34) { finish(); return; }
        if (state != null) { request = state.getString("request"); return; }
        request = getIntent().getData() == null ? null : getIntent().getData().getLastPathSegment();
        if (!CaptureLink.choose(request)) { finish(); return; }
        startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), 1);
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("request", request);
    }
    @Override protected void onActivityResult(int code, int result, Intent consent) {
        super.onActivityResult(code, result, consent);
        if (Build.VERSION.SDK_INT >= 34 && code == 1 && CaptureLink.active(request)) {
            if (result == RESULT_OK && consent != null)
                startForegroundService(new Intent(this, CaptureService.class).putExtra("id", request).putExtra("consent", consent));
            else CaptureLink.end("화면 공유 동의를 취소했어요.");
        }
        finish();
    }
}

package com.oneul.shareroom.mobile;

import android.content.ComponentName;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import androidx.browser.customtabs.*;
import androidx.browser.trusted.TrustedWebActivityIntentBuilder;
import com.google.androidbrowserhelper.trusted.LauncherActivity;
import com.google.androidbrowserhelper.trusted.TwaLauncher;
import com.google.androidbrowserhelper.trusted.SharedPreferencesTokenStore;
import com.google.androidbrowserhelper.trusted.TwaProviderPicker;
import com.google.androidbrowserhelper.trusted.splashscreens.SplashScreenStrategy;

public final class MeetingLauncher extends LauncherActivity {
    @Override protected TwaLauncher createTwaLauncher() {
        if (Build.VERSION.SDK_INT < 34 || TwaProviderPicker.pickProvider(getPackageManager()).launchMode
                != TwaProviderPicker.LaunchMode.TRUSTED_WEB_ACTIVITY) return super.createTwaLauncher();
        return new TwaLauncher(this) {
            private CustomTabsServiceConnection connection;
            private CustomTabsSession session;
            private boolean verified, navigated, requested;

            private void requestChannel() {
                if (session != null && verified && navigated && !requested)
                    requested = session.requestPostMessageChannel(origin(), origin(), new Bundle());
            }

            private Uri origin() { return Uri.parse(getString(R.string.meeting_origin)); }

            @Override public void launch(TrustedWebActivityIntentBuilder builder, CustomTabsCallback callback,
                    SplashScreenStrategy splash, Runnable launched, FallbackStrategy fallback) {
                String provider = getProviderPackage();
                if (provider == null) { super.launch(builder, callback, splash, launched, fallback); return; }
                connection = new CustomTabsServiceConnection() {
                    @Override public void onCustomTabsServiceConnected(ComponentName name, CustomTabsClient client) {
                        client.warmup(0);
                        session = client.newSession(new CustomTabsCallback() {
                            @Override public void onRelationshipValidationResult(int relation, Uri url, boolean ok, Bundle extras) {
                                if (relation != CustomTabsService.RELATION_USE_AS_ORIGIN || !origin().equals(url)) return;
                                verified = ok;
                                requestChannel();
                            }
                            @Override public void onNavigationEvent(int event, Bundle extras) {
                                if (event == NAVIGATION_STARTED) {
                                    // An intent link can start navigation and hand off to ConsentActivity
                                    // without replacing the meeting document or its validated port.
                                    navigated = requested = false;
                                } else if (event == NAVIGATION_FINISHED) {
                                    if (!navigated) CaptureLink.detach(session);
                                    navigated = true;
                                    requestChannel();
                                }
                            }
                            @Override public void onMessageChannelReady(Bundle extras) {
                                if (verified && navigated) CaptureLink.attach(MeetingLauncher.this, session);
                            }
                            @Override public void onPostMessage(String message, Bundle extras) {
                                CaptureLink.receive(session, message);
                            }
                        });
                        if (session == null) { fallbackLaunch(builder, callback, splash, launched, fallback); return; }
                        session.validateRelationship(CustomTabsService.RELATION_USE_AS_ORIGIN, origin(), null);
                        new SharedPreferencesTokenStore(MeetingLauncher.this).setVerifiedProvider(provider, getPackageManager());
                        builder.build(session).launchTrustedWebActivity(MeetingLauncher.this);
                        if (launched != null) launched.run();
                    }
                    @Override public void onServiceDisconnected(ComponentName name) { CaptureLink.detach(session); }
                };
                // The browser owns the authenticated room connection while our projection service is active.
                if (!CustomTabsClient.bindCustomTabsServicePreservePriority(MeetingLauncher.this, provider, connection)) {
                    connection = null;
                    fallbackLaunch(builder, callback, splash, launched, fallback);
                }
            }
            private void fallbackLaunch(TrustedWebActivityIntentBuilder builder, CustomTabsCallback callback,
                    SplashScreenStrategy splash, Runnable launched, FallbackStrategy fallback) {
                super.launch(builder, callback, splash, launched, fallback);
            }
            @Override public void destroy() {
                CaptureLink.detach(session);
                if (connection != null) unbindService(connection);
                super.destroy();
            }
        };
    }
}

package jp.tapedeck;

import android.app.Activity;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.view.View;

/**
 * Platform differences between the two builds. This is the Android 4.1 (API 16) side:
 * everything here is the plain old behaviour. The Android 10+ build compiles
 * src-modern/jp/tapedeck/Compat.java instead, with the same methods.
 */
public final class Compat {
    private Compat() {}

    /** True in the Android 10+ build. */
    public static final boolean MODERN = false;

    /** Ask for media / notification permissions (nothing to ask for on 4.1). */
    public static void requestPermissions(Activity a) {}

    /** Keep the deck clear of system bars and display cutouts (4.1 lays out inside them). */
    public static void applyInsets(View root) {}

    public static Notification.Builder notificationBuilder(Context c) { return new Notification.Builder(c); }

    /** Extra PendingIntent flags (FLAG_IMMUTABLE on Android 12+). */
    public static int pendingIntentFlags() { return 0; }

    public static void startForeground(Service s, int id, Notification n) { s.startForeground(id, n); }

    /** startService that never throws because the app is in the background. */
    public static void startService(Context c, Intent i) { c.startService(i); }
}

package jp.tapedeck;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;

import java.util.ArrayList;

/**
 * Android 10+ (API 29+) side of the platform differences: runtime permissions,
 * notification channel, typed media-playback foreground service, immutable
 * PendingIntents, and insets for the edge-to-edge layout Android 15 enforces.
 */
public final class Compat {
    private static final String CHANNEL = "playback";

    private Compat() {}

    public static final boolean MODERN = true;

    public static void requestPermissions(Activity a) {
        ArrayList<String> want = new ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 33) {
            want.add(Manifest.permission.READ_MEDIA_AUDIO);
            want.add(Manifest.permission.READ_MEDIA_VIDEO);
            want.add(Manifest.permission.POST_NOTIFICATIONS);
        } else {
            want.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        ArrayList<String> missing = new ArrayList<String>();
        for (String p : want) if (a.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        if (!missing.isEmpty()) a.requestPermissions(missing.toArray(new String[0]), 1);
    }

    public static void applyInsets(View root) {
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            public WindowInsets onApplyWindowInsets(View v, WindowInsets in) {
                int top = in.getSystemWindowInsetTop(), bottom = in.getSystemWindowInsetBottom();
                int left = in.getSystemWindowInsetLeft(), right = in.getSystemWindowInsetRight();
                DisplayCutout cut = in.getDisplayCutout();
                if (cut != null) {
                    top = Math.max(top, cut.getSafeInsetTop());
                    bottom = Math.max(bottom, cut.getSafeInsetBottom());
                    left = Math.max(left, cut.getSafeInsetLeft());
                    right = Math.max(right, cut.getSafeInsetRight());
                }
                v.setPadding(left, top, right, bottom);
                return in;
            }
        });
        root.requestApplyInsets();
    }

    public static Notification.Builder notificationBuilder(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "再生中", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        return new Notification.Builder(c, CHANNEL);
    }

    public static int pendingIntentFlags() { return PendingIntent.FLAG_IMMUTABLE; }

    public static void startForeground(Service s, int id, Notification n) {
        try {
            s.startForeground(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } catch (RuntimeException e) {
            // not allowed right now (e.g. started from the background): keep playing without it
            Log.w("TapeCompat", "startForeground: " + e);
        }
    }

    public static void startService(Context c, Intent i) {
        try {
            c.startService(i);
        } catch (IllegalStateException e) {
            Log.w("TapeCompat", "startService: " + e);
        }
    }
}

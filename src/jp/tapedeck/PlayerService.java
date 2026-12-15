package jp.tapedeck;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.PowerManager;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.List;

import jp.tapedeck.audio.AudioEngine;
import jp.tapedeck.audio.TapeProcessor;
import jp.tapedeck.net.Net;

/** Keeps the deck running with the screen off; owns the engine and the queue. */
public final class PlayerService extends Service implements AudioEngine.Listener, AudioManager.OnAudioFocusChangeListener {
    public static final String ACTION_TOGGLE = "jp.tapedeck.TOGGLE", ACTION_NEXT = "jp.tapedeck.NEXT",
            ACTION_PREV = "jp.tapedeck.PREV", ACTION_STOP = "jp.tapedeck.STOP";

    public interface UiListener {
        void onTrackChanged(Track t);
        void onReady(Track t, boolean direct);
        void onMessage(String msg);
        void onPlayStateChanged(boolean playing);
    }

    public final class LocalBinder extends Binder {
        public PlayerService service() { return PlayerService.this; }
    }

    private final LocalBinder binder = new LocalBinder();
    public AudioEngine engine;
    public final TapeProcessor.Params params = new TapeProcessor.Params();
    private final ArrayList<Track> queue = new ArrayList<Track>();
    private int index = -1;
    private UiListener ui;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private AudioManager am;
    private ComponentName mediaButtons;
    private boolean foreground;

    @Override public void onCreate() {
        super.onCreate();
        Net.init(this);
        engine = new AudioEngine(this);
        engine.setListener(this);
        loadParams();
        engine.tape.setParams(params);
        engine.start();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tapedeck");
        wake.setReferenceCounted(false);
        WifiManager wm = (WifiManager) getSystemService(WIFI_SERVICE);
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "tapedeck");
        wifi.setReferenceCounted(false);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        mediaButtons = new ComponentName(this, MediaButtonReceiver.class);
        am.registerMediaButtonEventReceiver(mediaButtons);
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String a = intent.getAction();
            if (ACTION_TOGGLE.equals(a)) toggle();
            else if (ACTION_NEXT.equals(a)) next();
            else if (ACTION_PREV.equals(a)) prev();
            else if (ACTION_STOP.equals(a)) stop();
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        am.unregisterMediaButtonEventReceiver(mediaButtons);
        am.abandonAudioFocus(this);
        engine.shutdown();
        wake.release();
        wifi.release();
        super.onDestroy();
    }

    public void setUi(UiListener l) { ui = l; }

    // ------------------------------------------------------------------ params

    private void loadParams() {
        SharedPreferences p = getSharedPreferences(Library.PREFS, 0);
        params.tape = p.getInt("tape", TapeProcessor.TYPE_I);
        params.deck = p.getInt("deck", TapeProcessor.DECK_CONSUMER);
        params.nr = p.getInt("nr", TapeProcessor.NR_B);
        params.bias = p.getFloat("bias", 0f);
        params.recLevel = p.getFloat("rec", 9f);
        params.wowFlutter = p.getFloat("wf", 0.2f);
        params.hiss = p.getFloat("hiss", -60.5f);
        params.dropouts = p.getFloat("drop", 2f);
        params.azimuth = p.getFloat("az", 2f);
        params.enabled = p.getBoolean("fx", true);
    }

    public void applyParams() {
        engine.tape.setParams(params);
        getSharedPreferences(Library.PREFS, 0).edit()
                .putInt("tape", params.tape).putInt("deck", params.deck).putInt("nr", params.nr)
                .putFloat("bias", params.bias).putFloat("rec", params.recLevel).putFloat("wf", params.wowFlutter)
                .putFloat("hiss", params.hiss).putFloat("drop", params.dropouts).putFloat("az", params.azimuth)
                .putBoolean("fx", params.enabled).apply();
    }

    // ------------------------------------------------------------------ queue

    public void playQueue(List<Track> list, int start) {
        queue.clear();
        queue.addAll(list);
        index = start;
        loadCurrent(true);
    }

    public Track current() { return index >= 0 && index < queue.size() ? queue.get(index) : null; }

    private void loadCurrent(boolean autoplay) {
        Track t = current();
        if (t == null) return;
        if (autoplay) gainFocus();
        engine.load(t, autoplay);
        Library.addYtHistory(this, t);
        if (ui != null) ui.onTrackChanged(t);
        if (autoplay) holdLocks(true);
    }

    public void play() {
        if (current() == null) return;
        gainFocus();
        engine.play();
        holdLocks(true);
        if (ui != null) ui.onPlayStateChanged(true);
    }

    public void pause() {
        engine.pause();
        holdLocks(false);
        if (ui != null) ui.onPlayStateChanged(false);
    }

    public void stop() {
        engine.stop();
        holdLocks(false);
        if (ui != null) ui.onPlayStateChanged(false);
    }

    public void toggle() { if (engine.isPlaying()) pause(); else play(); }

    public void next() {
        if (index + 1 < queue.size()) { index++; loadCurrent(engine.isPlaying() || true); }
    }

    public void prev() {
        if (engine.positionMs > 3000 || index <= 0) engine.seekTo(0);
        else { index--; loadCurrent(true); }
    }

    public boolean hasNext() { return index + 1 < queue.size(); }

    private void gainFocus() {
        am.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
    }

    private boolean resumeOnGain;

    @Override public void onAudioFocusChange(int change) {
        if (change == AudioManager.AUDIOFOCUS_LOSS) { resumeOnGain = false; pause(); }
        else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            // a notification or call: pause, and pick up again when it is over
            resumeOnGain = engine.isPlaying();
            if (resumeOnGain) pause();
        } else if (change == AudioManager.AUDIOFOCUS_GAIN && resumeOnGain) {
            resumeOnGain = false;
            play();
        }
    }

    private void holdLocks(boolean on) {
        if (on) {
            wake.acquire();
            wifi.acquire();
            Track t = current();
            Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | Compat.pendingIntentFlags());
            Notification n = Compat.notificationBuilder(this)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(t == null ? "TAPE DECK" : t.title)
                    .setContentText(t == null ? "" : t.artist)
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .getNotification();
            Compat.startService(this, new Intent(this, PlayerService.class));
            Compat.startForeground(this, 1, n);
            foreground = true;
        } else {
            wake.release();
            wifi.release();
            if (foreground) { stopForeground(true); foreground = false; }
        }
    }

    // ------------------------------------------------------------------ engine callbacks

    public void onLoading(Track t) { if (ui != null) ui.onMessage(t.kind == Track.YOUTUBE ? "LOADING TAPE..." : ""); }

    public void onReady(Track t, long durationMs, boolean direct) {
        if (ui != null) { ui.onReady(t, direct); ui.onMessage(direct ? "DIRECT (FX BYPASS)" : ""); }
        if (engine.isPlaying() && ui != null) ui.onPlayStateChanged(true);
    }

    public void onError(Track t, String message) {
        holdLocks(false);
        if (ui != null) { ui.onMessage("ERROR: " + message); ui.onPlayStateChanged(false); }
    }

    public void onEnded(Track t) {
        if (hasNext()) { index++; loadCurrent(true); }
        else {
            holdLocks(false);
            engine.seekTo(0);
            if (ui != null) { ui.onPlayStateChanged(false); ui.onMessage("END OF TAPE"); }
        }
    }

    /** Hardware / headset media keys. */
    public static final class MediaButtonReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            KeyEvent ev = i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            if (ev == null || ev.getAction() != KeyEvent.ACTION_DOWN) return;
            String a;
            switch (ev.getKeyCode()) {
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_HEADSETHOOK:
                case KeyEvent.KEYCODE_MEDIA_PLAY: case KeyEvent.KEYCODE_MEDIA_PAUSE: a = ACTION_TOGGLE; break;
                case KeyEvent.KEYCODE_MEDIA_NEXT: a = ACTION_NEXT; break;
                case KeyEvent.KEYCODE_MEDIA_PREVIOUS: a = ACTION_PREV; break;
                case KeyEvent.KEYCODE_MEDIA_STOP: a = ACTION_STOP; break;
                default: return;
            }
            Compat.startService(c, new Intent(c, PlayerService.class).setAction(a));
            if (isOrderedBroadcast()) abortBroadcast();
        }
    }
}

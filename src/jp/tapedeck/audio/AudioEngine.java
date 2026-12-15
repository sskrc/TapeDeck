package jp.tapedeck.audio;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;

import jp.tapedeck.Track;
import jp.tapedeck.net.StreamDownloader;
import jp.tapedeck.net.YouTube;

/**
 * Playback thread: source -> motor (varispeed for spin-up / spin-down) -> tape
 * simulation -> AudioTrack. Local files the platform cannot demux fall back to
 * MediaPlayer without the tape effect ("DIRECT").
 */
public final class AudioEngine implements Runnable {
    private static final String TAG = "TapeEngine";

    public interface Listener {
        void onLoading(Track t);
        void onReady(Track t, long durationMs, boolean direct);
        void onError(Track t, String message);
        void onEnded(Track t);
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;
    public final TapeProcessor tape = new TapeProcessor();

    // commands
    private final Object lock = new Object();
    private Track loadReq;
    private boolean loadAutoplay;
    private long seekReqUs = -1;
    private volatile boolean wantPlay;
    private volatile boolean quit;

    // state visible to UI
    public volatile Track track;
    public volatile long positionMs, durationMs;
    public volatile float motorSpeed;      // 0..1 (reel animation)
    public volatile boolean loading, direct, buffering;
    public volatile float downloadFraction = -1;
    /** Codec readout for the display ("AAC 44.1k ST 128kbps"). */
    public volatile String codec = "";

    // playback internals (engine thread only)
    private PcmSource src;
    private StreamDownloader dl;
    private MediaPlayer mp;
    private volatile boolean mpDone;
    private AudioTrack at;
    private int atRate;
    private long baseUs;
    private double consumedFrames;
    private boolean srcEnded;
    private float[] fifoL = new float[16384], fifoR = new float[16384];
    private int fifoLen;
    private double fifoPos;
    private final short[] sbuf = new short[8192];
    private static final int BLOCK = 1024;
    private final float[] outL = new float[BLOCK], outR = new float[BLOCK];
    private final short[] outS = new short[BLOCK * 2];
    private int rate = 44100;
    private Thread thread;

    public AudioEngine(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public void setListener(Listener l) { listener = l; }

    public void start() {
        thread = new Thread(this, "tape-engine");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    public void shutdown() {
        quit = true;
        synchronized (lock) { lock.notifyAll(); }
    }

    public void load(Track t, boolean autoplay) {
        synchronized (lock) {
            loadReq = t;
            loadAutoplay = autoplay;
            seekReqUs = -1;
            lock.notifyAll();
        }
    }

    public void play() { wantPlay = true; synchronized (lock) { lock.notifyAll(); } }
    public void pause() { wantPlay = false; }
    /** STOP: the head leaves the tape, so the sound cuts at once (no spin-down). */
    public void stop() { wantPlay = false; stopReq = true; synchronized (lock) { lock.notifyAll(); } }
    private volatile boolean stopReq;
    public boolean isPlaying() { return wantPlay; }

    public void seekTo(long ms) {
        synchronized (lock) {
            seekReqUs = Math.max(0, ms) * 1000L;
            positionMs = Math.max(0, ms);
            lock.notifyAll();
        }
    }

    // ------------------------------------------------------------------ thread

    public void run() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        while (!quit) {
            Track req;
            boolean auto;
            long seek;
            synchronized (lock) {
                req = loadReq; loadReq = null; auto = loadAutoplay;
                seek = seekReqUs; seekReqUs = -1;
            }
            try {
                if (req != null) { open(req, auto); continue; }
                if (seek >= 0) doSeek(seek);
                if (stopReq) {
                    stopReq = false;
                    if (!wantPlay) {
                        motorSpeed = 0;
                        flushOutput();
                        if (mp != null && mp.isPlaying()) mp.pause();
                    }
                }
                if (mp != null) { tickMediaPlayer(); continue; }
                if (src == null || (!wantPlay && motorSpeed == 0f)) {
                    if (at != null && at.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) at.pause();
                    synchronized (lock) {
                        if (loadReq == null && seekReqUs < 0 && (!wantPlay || src == null)) lock.wait(100);
                    }
                    continue;
                }
                renderBlock();
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                Log.e(TAG, "engine", e);
                final Track t = track;
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                closeSource();
                wantPlay = false;
                motorSpeed = 0;
                loading = false;
                post(new Runnable() { public void run() { if (listener != null) listener.onError(t, msg); } });
            }
        }
        closeSource();
        if (at != null) at.release();
    }

    private void post(Runnable r) { main.post(r); }

    private void closeSource() {
        if (src != null) { src.release(); src = null; }
        if (dl != null && !dl.isDone()) dl.cancel();
        dl = null;
        if (mp != null) { mp.release(); mp = null; }
        fifoLen = 0; fifoPos = 0;
        downloadFraction = -1;
        direct = false;
    }

    /** Drop everything still queued for the speaker (the previous tape / position). */
    private void flushOutput() {
        if (at != null) {
            at.pause();
            at.flush();
        }
        tape.reset();
        tape.peakL = tape.peakR = 0;
    }

    private boolean endedNaturally;

    private void open(final Track t, boolean autoplay) throws Exception {
        // after a natural end the queued audio is the last moment of that song: let it play out
        if (!endedNaturally) flushOutput();
        else tape.reset();
        endedNaturally = false;
        closeSource();
        track = t;
        positionMs = 0;
        codec = "";
        durationMs = t.durationMs;
        loading = true;
        wantPlay = false;
        motorSpeed = 0;
        post(new Runnable() { public void run() { if (listener != null) listener.onLoading(t); } });
        if (t.kind == Track.YOUTUBE) openYouTube(t);
        else openLocal(t);
        if (track != t) return;
        loading = false;
        baseUs = 0;
        consumedFrames = 0;
        srcEnded = false;
        if (src != null) {
            long d = src.durationUs() / 1000;
            if (d > 0) durationMs = d;
        }
        codec = describe(t);
        final long dur = durationMs;
        final boolean dir = direct;
        post(new Runnable() { public void run() { if (listener != null) listener.onReady(t, dur, dir); } });
        if (autoplay) wantPlay = true;
    }

    private String describe(Track t) {
        try {
            String f;
            if (mp != null) f = Formats.ext(t.id).length() > 0 ? Formats.ext(t.id) : "SYSTEM";
            else if (src != null) f = src.format();
            else return "";
            long bytes = 0;
            if (t.kind == Track.YOUTUBE) bytes = dl == null ? 0 : dl.total();
            else if (t.id.startsWith("/")) bytes = new File(t.id).length();
            if (bytes > 0 && durationMs > 1000 && !t.video) f += " " + Math.round(bytes * 8.0 / durationMs) + "kbps";
            return f;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void openLocal(Track t) throws IOException {
        try {
            src = new ExtractorSource(ctx, t.id);
            direct = false;
        } catch (Exception e) {
            Log.w(TAG, "extractor failed, MediaPlayer fallback: " + e);
            MediaPlayer m = new MediaPlayer();
            m.setAudioStreamType(AudioManager.STREAM_MUSIC);
            if (t.id.startsWith("/")) m.setDataSource(t.id);
            else m.setDataSource(ctx, android.net.Uri.parse(t.id));
            m.prepare();
            m.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                public void onCompletion(MediaPlayer x) { mpDone = true; }
            });
            mp = m;
            direct = true;
            durationMs = m.getDuration();
        }
    }

    private void openYouTube(Track t) throws Exception {
        File dir = new File(ctx.getCacheDir(), "yt");
        dir.mkdirs();
        File f = new File(dir, t.id + ".m4a");
        File ok = new File(dir, t.id + ".ok");
        long durHintUs = t.durationMs * 1000;
        if (f.exists() && ok.exists()) {
            dl = StreamDownloader.completed(f);
        } else {
            pruneCache(dir);
            YouTube.Stream s = YouTube.resolve(t.id);
            if (s.durationMs > 0) durHintUs = s.durationMs * 1000;
            ok.delete();
            dl = new StreamDownloader(s.url, s.userAgent, s.contentLength, f);
            final String vid = t.id;
            final int itag = s.itag;
            final long len = s.contentLength;
            dl.setRefresher(new StreamDownloader.Refresher() {
                public String[] refresh() throws IOException {
                    YouTube.Stream n = YouTube.refresh(vid, itag, len);
                    Log.i(TAG, "stream URL refreshed");
                    return new String[]{n.url, n.userAgent};
                }
            });
            dl.start();
        }
        buffering = true;
        try {
            src = new Fmp4Source(dl, durHintUs);
        } catch (Fmp4Source.NotFragmentedException e) {
            // progressive mp4 (itag 18 etc.): needs the whole file for the platform extractor
            while (!dl.isDone()) {
                if (dl.error() != null) throw new IOException(dl.error());
                if (track != t || quit) return;
                downloadFraction = dl.total() > 0 ? dl.available() / (float) dl.total() : 0;
                Thread.sleep(200);
            }
            src = new ExtractorSource(ctx, f.getAbsolutePath());
        } finally {
            buffering = false;
        }
    }

    private static void pruneCache(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null || fs.length < 16) return;
        Arrays.sort(fs, new Comparator<File>() {
            public int compare(File a, File b) { return a.lastModified() < b.lastModified() ? -1 : a.lastModified() > b.lastModified() ? 1 : 0; }
        });
        for (int i = 0; i < fs.length - 12; i++) fs[i].delete();
    }

    private void doSeek(long us) throws IOException {
        if (mp != null) { mp.seekTo((int) (us / 1000)); return; }
        if (src == null) return;
        flushOutput();
        src.seekTo(us);
        baseUs = us;
        consumedFrames = 0;
        fifoLen = 0; fifoPos = 0;
        srcEnded = false;
    }

    private void tickMediaPlayer() throws InterruptedException {
        if (mpDone) { mpDone = false; ended(); return; }
        if (wantPlay && !mp.isPlaying()) { mp.start(); motorSpeed = 1; }
        if (!wantPlay && mp.isPlaying()) { mp.pause(); motorSpeed = 0; }
        positionMs = mp.getCurrentPosition();
        tape.peakL = tape.peakR = wantPlay ? 0.3f : 0f;
        synchronized (lock) { lock.wait(60); }
    }

    private void ended() {
        endedNaturally = true;
        final Track t = track;
        wantPlay = false;
        motorSpeed = 0;
        post(new Runnable() { public void run() { if (listener != null) listener.onEnded(t); } });
    }

    private void ensureTrack(int sr) {
        if (at != null && atRate == sr) return;
        if (at != null) at.release();
        int min = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(min * 2, sr / 5 * 4);
        at = new AudioTrack(AudioManager.STREAM_MUSIC, sr, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT, size, AudioTrack.MODE_STREAM);
        atRate = sr;
        tape.setSampleRate(sr);
    }

    /** Pull decoded PCM into the float FIFO until it holds at least {@code need} frames. */
    private boolean fill(int need) throws IOException {
        while (fifoLen - (int) fifoPos < need && !srcEnded) {
            int n = src.read(sbuf);
            if (n < 0) { srcEnded = true; break; }
            if (n == 0) {
                if (dl != null && !dl.isDone()) buffering = true;
                return false;
            }
            buffering = false;
            int ch = Math.max(1, src.channels());
            int frames = n / ch;
            compact(frames);
            for (int i = 0; i < frames; i++) {
                float l = sbuf[i * ch] * (1f / 32768f);
                float r = ch > 1 ? sbuf[i * ch + 1] * (1f / 32768f) : l;
                fifoL[fifoLen] = l;
                fifoR[fifoLen] = r;
                fifoLen++;
            }
        }
        return true;
    }

    private void compact(int incoming) {
        int ip = (int) fifoPos;
        if (ip > 0 && fifoLen + incoming > fifoL.length) {
            System.arraycopy(fifoL, ip, fifoL, 0, fifoLen - ip);
            System.arraycopy(fifoR, ip, fifoR, 0, fifoLen - ip);
            fifoLen -= ip;
            fifoPos -= ip;
        }
        if (fifoLen + incoming > fifoL.length) {
            int m = (fifoLen + incoming) * 2;
            fifoL = Arrays.copyOf(fifoL, m);
            fifoR = Arrays.copyOf(fifoR, m);
        }
    }

    private void renderBlock() throws IOException {
        int sr = src.sampleRate();
        if (sr <= 0) sr = 44100;
        rate = sr;
        ensureTrack(sr);
        if (dl != null) {
            downloadFraction = dl.total() > 0 ? dl.available() / (float) dl.total() : -1;
            if (dl.isDone() && track != null) {
                File ok = new File(dl.file.getParentFile(), track.id + ".ok");
                if (!ok.exists()) try { ok.createNewFile(); } catch (IOException ignored) {}
            }
        }

        // motor: spin up in ~0.25 s, spin down in ~0.45 s
        float target = wantPlay ? 1f : 0f;
        float blockSec = BLOCK / (float) sr;
        float sp = motorSpeed;
        if (sp < target) sp = Math.min(target, sp + blockSec / 0.25f);
        else if (sp > target) sp = Math.max(target, sp - blockSec / 0.45f);

        if (!fill((int) (BLOCK * Math.max(sp, 0.05f)) + 4)) {
            // network underrun: hold the motor, write a little silence
            if (at.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) at.play();
            Arrays.fill(outS, (short) 0);
            at.write(outS, 0, 256);
            return;
        }
        motorSpeed = sp;
        int avail = fifoLen - (int) fifoPos;
        if (srcEnded && avail <= 2) {
            ended();
            return;
        }
        // varispeed read with linear interpolation (gain follows the motor a bit)
        double pos = fifoPos;
        float shaped = sp * sp * (3 - 2 * sp);
        for (int i = 0; i < BLOCK; i++) {
            int ip = (int) pos;
            if (ip + 1 >= fifoLen) {
                outL[i] = outR[i] = 0;
                continue;
            }
            float f = (float) (pos - ip);
            float g = 0.35f + 0.65f * shaped;
            outL[i] = (fifoL[ip] + f * (fifoL[ip + 1] - fifoL[ip])) * g;
            outR[i] = (fifoR[ip] + f * (fifoR[ip + 1] - fifoR[ip])) * g;
            pos += sp;
        }
        consumedFrames += pos - fifoPos;
        fifoPos = pos;
        positionMs = (long) (baseUs / 1000 + consumedFrames * 1000.0 / sr);

        tape.process(outL, outR, BLOCK);

        for (int i = 0; i < BLOCK; i++) {
            float l = outL[i], r = outR[i];
            int a = (int) (l * 32767f), b = (int) (r * 32767f);
            if (a > 32767) a = 32767; else if (a < -32768) a = -32768;
            if (b > 32767) b = 32767; else if (b < -32768) b = -32768;
            outS[2 * i] = (short) a;
            outS[2 * i + 1] = (short) b;
        }
        if (at.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) at.play();
        at.write(outS, 0, BLOCK * 2);
        if (sp == 0f && !wantPlay) {
            // motor has stopped: let the wind-down tail play out (stop() drains a streaming
            // track) instead of pausing with it still queued, which would replay it on resume,
            // and clear the tape model so the restart begins from silence
            tape.peakL = tape.peakR = 0;
            at.stop();
            tape.reset();
        }
    }
}

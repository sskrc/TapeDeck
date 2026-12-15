package jp.tapedeck.ui;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.util.Random;

/**
 * Synthesised mechanism noises: the solenoid "clunk" of the head block engaging or
 * releasing, and the spring-loaded door of the cassette well.
 */
final class DeckSounds {
    static final int ENGAGE = 0, RELEASE = 1, DOOR = 2, KEY = 3;
    private final AudioTrack[] t = new AudioTrack[4];

    DeckSounds() {
        t[ENGAGE] = make(clunk(0.045f, 95f, 0.55f, 0.35f, 11));
        t[RELEASE] = make(clunk(0.035f, 140f, 0.35f, 0.45f, 12));
        t[DOOR] = make(door());
        t[KEY] = make(clunk(0.012f, 900f, 0.05f, 0.30f, 13));
    }

    void play(int which) {
        AudioTrack a = t[which];
        if (a == null) return;
        try {
            if (a.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) a.stop();
            a.reloadStaticData();
            a.play();
        } catch (IllegalStateException ignored) {}
    }

    void release() {
        for (AudioTrack a : t) if (a != null) a.release();
    }

    private static AudioTrack make(short[] pcm) {
        try {
            AudioTrack a = new AudioTrack(AudioManager.STREAM_MUSIC, 44100, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, pcm.length * 2, AudioTrack.MODE_STATIC);
            a.write(pcm, 0, pcm.length);
            return a;
        } catch (Exception e) {
            return null;
        }
    }

    /** Low thump (solenoid/plunger) plus a bright metallic click. */
    private static short[] clunk(float len, float thumpHz, float thump, float click, long seed) {
        int n = (int) (44100 * (len + 0.03f));
        short[] o = new short[n];
        Random r = new Random(seed);
        float hp = 0, prev = 0;
        for (int i = 0; i < n; i++) {
            float tt = i / 44100f;
            float env = (float) Math.exp(-tt / (len * 0.35f));
            float th = (float) Math.sin(2 * Math.PI * thumpHz * tt * (1 - tt * 2)) * thump * env;
            float nz = r.nextFloat() * 2 - 1;
            hp = 0.85f * (hp + nz - prev);
            prev = nz;
            float cl = hp * click * (float) Math.exp(-tt / 0.004f);
            float v = (th + cl) * 0.5f;
            o[i] = (short) Math.max(-32767, Math.min(32767, v * 32767));
        }
        return o;
    }

    /** Hinge creak + latch: filtered noise swell ending in a click. */
    private static short[] door() {
        int n = (int) (44100 * 0.22f);
        short[] o = new short[n];
        Random r = new Random(21);
        float lp = 0;
        for (int i = 0; i < n; i++) {
            float tt = i / 44100f;
            float nz = r.nextFloat() * 2 - 1;
            lp += 0.08f * (nz - lp);
            float swell = (float) Math.sin(Math.PI * Math.min(1, tt / 0.18f)) * 0.18f;
            float latch = tt > 0.18f ? (r.nextFloat() * 2 - 1) * 0.35f * (float) Math.exp(-(tt - 0.18f) / 0.005f) : 0;
            float v = (lp * swell * 3 + latch) * 0.5f;
            o[i] = (short) Math.max(-32767, Math.min(32767, v * 32767));
        }
        return o;
    }
}

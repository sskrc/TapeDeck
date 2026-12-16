package jp.tapedeck.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.Random;

import jp.tapedeck.PlayerService;
import jp.tapedeck.Track;
import jp.tapedeck.audio.AudioEngine;
import jp.tapedeck.audio.TapeProcessor;

/**
 * The deck front panel, drawn on a 320-unit-wide grid and scaled to the screen
 * (480 x 854 px on this Walkman).
 */
public final class DeckView extends View {
    public interface Host {
        PlayerService service();
        void openRack();
    }

    private static final float GW = 320, GH = 569;
    private Host host;
    private float s = 1, ox = 0, oy = 0, extraH = 0;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path path = new Path();
    private final CassetteArt art = new CassetteArt();
    private final Typeface mono = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
    private final Typeface sansB = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD);

    // shaders reused every frame (grid coordinates never change)
    private final Shader lcdGlow = new LinearGradient(0, LCD_Y, 0, LCD_Y + 34, 0x2234ff9a, 0x0034ff9a, Shader.TileMode.CLAMP);
    private final Shader drumShade = new LinearGradient(0, LCD_Y + 5, 0, LCD_Y + 29, new int[]{0xff6a6a6a, 0xff111111, 0xff111111, 0xff6a6a6a},
            new float[]{0, 0.25f, 0.75f, 1}, Shader.TileMode.CLAMP);
    private final Shader vuGlowL = new RadialGradient(12 + 71, VU_Y + 60, 70, 0x30ffcc66, 0x00ffcc66, Shader.TileMode.CLAMP);
    private final Shader vuGlowR = new RadialGradient(166 + 71, VU_Y + 60, 70, 0x30ffcc66, 0x00ffcc66, Shader.TileMode.CLAMP);
    private final Shader keyUp = new LinearGradient(0, KEY_Y, 0, KEY_Y + 56, 0xfff7f8fa, 0xffc6cad0, Shader.TileMode.CLAMP);
    private final Shader keyDown = new LinearGradient(0, KEY_Y, 0, KEY_Y + 56, 0xffb8bcc2, 0xff9ea3aa, Shader.TileMode.CLAMP);
    private final Shader switchKnob = new LinearGradient(0, SW_Y + 12, 0, SW_Y + 28, 0xfff4f5f7, 0xff8c9098, Shader.TileMode.CLAMP);

    private Bitmap panel;          // static front panel
    private Bitmap body;           // cassette body cache
    private String bodyKey = "";

    // animation state
    private long lastFrame;
    private float angleL, angleR, vuL, vuR, insert = 1f;
    private float marquee;
    private Track shownTrack;
    private String message = "";
    private boolean direct;

    // geometry (grid units)
    static final float BAY_X = 10, BAY_Y = 38, BAY_W = 300, BAY_H = 206;
    static final float LCD_Y = 250, VU_Y = 292, SW_Y = 358, KNOB_Y = 422, KEY_Y = 496;

    // knobs: label, min, max, default, format
    static final String[] KNOB = {"REC LEVEL", "BIAS", "WOW/FLUT", "HISS", "DROPOUT", "AZIMUTH"};
    static final float[] KMIN = {-12, -6, 0, -92, 0, -6};
    static final float[] KMAX = {18, 6, 1, -42, 20, 6};
    static final float[] KDEF = {9, 0, 0.2f, -60.5f, 2, 2};
    private int dragKnob = -1;
    private float dragY, dragStart;
    private long lastKnobTap;
    private int lastKnobTapId = -1;

    // keys
    static final int K_EJECT = 0, K_REW = 1, K_PLAY = 2, K_PAUSE = 3, K_STOP = 4, K_FF = 5;
    private int pressedKey = -1;
    private long keyDownAt;
    private int windDir;           // -1 rew, +1 ff while held
    private long lastWindSeek;
    private boolean paused;        // pause key latched
    private boolean active = true; // activity resumed
    // mechanism
    private float headPos;         // 0 = retracted, 1 = engaged in the cassette
    private float doorOpen;        // 0 = closed, 1 = fully tilted open
    private float doorTarget;
    private boolean ejecting;      // door opening on EJECT, then the rack is shown
    private float rollerAngle;
    private DeckSounds sounds;
    private static final long FRAME_MS = 33;

    public DeckView(Context c, Host host) {
        super(c);
        this.host = host;
        setLayerType(LAYER_TYPE_HARDWARE, null);
    }

    public void setTrack(Track t) {
        if (t != shownTrack) {
            shownTrack = t;
            insert = 0f;          // drop the new tape in with the door open ...
            doorOpen = 1f;
            doorTarget = 0f;      // ... then the door swings shut
            bodyKey = "";
        }
        invalidate();
    }

    /** The rack was closed without choosing a tape: shut the door again. */
    public void closeDoor() {
        ejecting = false;
        if (doorTarget != 0f) { doorTarget = 0f; sound(DeckSounds.DOOR); }
        invalidate();
    }

    private void sound(int which) {
        if (sounds == null) sounds = new DeckSounds();
        sounds.play(which);
    }

    @Override protected void onDetachedFromWindow() {
        if (sounds != null) { sounds.release(); sounds = null; }
        super.onDetachedFromWindow();
    }

    public void setMessage(String m) { message = m == null ? "" : m; invalidate(); }
    public void setDirect(boolean d) { direct = d; invalidate(); }
    public void setPaused(boolean pz) { paused = pz; invalidate(); }
    public void setActive(boolean a) { active = a; lastFrame = 0; if (a) invalidate(); }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        s = Math.min(w / GW, h / GH);
        ox = Math.max(0, (w - GW * s) / 2);
        // on tall screens the spare height is shared out between the sections (see secOff)
        oy = 0;
        extraH = Math.max(0, h / s - GH);
        panel = null;
        bodyKey = "";
    }

    // ------------------------------------------------------------------ drawing

    @Override protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float dt = lastFrame == 0 ? 0.016f : Math.min(0.1f, (now - lastFrame) / 1000f);
        lastFrame = now;
        PlayerService svc = host.service();
        AudioEngine eng = svc == null ? null : svc.engine;
        TapeProcessor.Params prm = svc == null ? new TapeProcessor.Params() : svc.params;

        if (panel == null) panel = buildPanel();
        c.drawBitmap(panel, 0, 0, null);
        c.save();
        c.translate(ox, oy);
        c.scale(s, s);

        // ---- motion
        float motor = eng == null ? 0 : eng.motorSpeed;
        float wind = windDir != 0 ? 14f * windDir : 0f;
        float pos = eng == null ? 0 : eng.positionMs, dur = eng == null ? 0 : eng.durationMs;
        float frac = dur > 0 ? Math.max(0, Math.min(1, pos / dur)) : 0f;
        // tape length is proportional to pack area: r^2 = core^2 + share * (full^2 - core^2)
        float rc2 = CassetteArt.CORE_R * CassetteArt.CORE_R, rm2 = CassetteArt.PACK_MAX * CassetteArt.PACK_MAX;
        float packL = (float) Math.sqrt(rc2 + (1 - frac) * (rm2 - rc2));
        float packR = (float) Math.sqrt(rc2 + frac * (rm2 - rc2));
        // constant linear speed (4.76 cm/s = 137.5 units/s): the small pack spins fast, the big one slowly
        float lin = 137.5f * (wind != 0 ? wind : motor);
        // seen from the front with the tape running left -> right along the bottom edge, both
        // reels turn counter-clockwise (negative canvas angle): the right one winds the tape on
        angleL -= (float) Math.toDegrees(lin / packL * dt);
        angleR -= (float) Math.toDegrees(lin / packR * dt);
        rollerAngle += (float) Math.toDegrees(lin / 7f * dt) * (wind != 0 ? 0 : 1);
        if (insert < 1f) insert = Math.min(1f, insert + dt * 3.2f);
        // head block: engaged while PLAY is latched (also in pause), retracted for stop / FF / REW
        boolean loadedClosed = shownTrack != null && insert >= 1f && doorOpen < 0.05f && eng != null;
        boolean engage = loadedClosed && windDir == 0 && (eng.isPlaying() || paused);
        // FF/REW: the head block stops halfway (cue position, the tape is still heard faintly),
        // with the pinch roller clear of the capstan
        float ht = engage ? 1f : loadedClosed && windDir != 0 ? 0.5f : 0f;
        if (headPos < ht) headPos = Math.min(ht, headPos + dt / 0.14f);
        else if (headPos > ht) headPos = Math.max(ht, headPos - dt / 0.12f);
        // door: closes once the tape is seated, opens on eject
        if (insert >= 1f || ejecting) {
            if (doorOpen < doorTarget) doorOpen = Math.min(doorTarget, doorOpen + dt / 0.22f);
            else if (doorOpen > doorTarget) doorOpen = Math.max(doorTarget, doorOpen - dt / 0.28f);
        }
        if (ejecting && doorOpen >= 1f) { ejecting = false; host.openRack(); }

        enter(c, S_BAY); drawBay(c, prm.tape, packL, packR); c.restore();
        enter(c, S_LCD); drawLcd(c, eng, dt); c.restore();
        float pl = eng == null ? 0 : eng.tape.peakL, pr = eng == null ? 0 : eng.tape.peakR;
        vuL += (pl - vuL) * Math.min(1, dt * 7);
        vuR += (pr - vuR) * Math.min(1, dt * 7);
        enter(c, S_VU); drawVu(c, 12, VU_Y, vuL); drawVu(c, 166, VU_Y, vuR); c.restore();
        enter(c, S_SW); drawSwitches(c, prm); c.restore();
        enter(c, S_KNOB); drawKnobs(c, prm); c.restore();
        enter(c, S_KEY); drawKeys(c, eng); c.restore();
        enter(c, S_HEAD); drawFxLamp(c, prm.enabled); c.restore();
        c.restore();

        // wind (FF/REW held): seek in steps
        if (windDir != 0 && eng != null && now - lastWindSeek > 120) {
            lastWindSeek = now;
            long np = eng.positionMs + windDir * 1800L;
            if (dur > 0) np = Math.min(np, (long) dur - 500);
            eng.seekTo(Math.max(0, np));
        }
        boolean animate = motor > 0.001f || windDir != 0 || insert < 1f || vuL > 0.002f || vuR > 0.002f
                || headPos != ht || doorOpen != doorTarget || ejecting
                || (eng != null && (eng.loading || eng.buffering)) || dragKnob >= 0;
        if (animate && active && getWindowVisibility() == VISIBLE) postInvalidateDelayed(FRAME_MS);
        else lastFrame = 0;
    }

    private Bitmap buildPanel() {
        int w = getWidth(), h = getHeight();
        Bitmap b = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        // brushed aluminium
        p.setShader(new LinearGradient(0, 0, 0, h, new int[]{0xffd5d7da, 0xffb9bcc1, 0xffcfd2d6, 0xffa9adb3},
                null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        Random rnd = new Random(7);
        p.setStrokeWidth(1);
        for (int y = 0; y < h; y++) {
            p.setColor(rnd.nextBoolean() ? 0x0dffffff : 0x0c000000);
            float x0 = rnd.nextFloat() * w * 0.3f;
            c.drawLine(x0, y, x0 + w * (0.5f + rnd.nextFloat() * 0.5f), y, p);
        }
        c.save();
        c.translate(ox, oy);
        c.scale(s, s);
        // brand plate
        enter(c, S_HEAD);
        tp.setTypeface(Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC));
        tp.setTextSize(17);
        tp.setColor(0xff26282c);
        tp.setTextAlign(Paint.Align.LEFT);
        c.drawText("TapeDeck", 12, 24, tp);
        tp.setTypeface(sansB);
        tp.setTextSize(6.5f);
        tp.setColor(0xff4a4d52);
        c.drawText("STEREO CASSETTE DECK  TD-416", 96, 23, tp);
        c.drawText("2-HEAD · DOLBY B/C NR · AUTO TAPE SELECT", 96, 31, tp);
        c.restore();
        // bay recess
        enter(c, S_BAY);
        r.set(BAY_X - 2, BAY_Y - 2, BAY_X + BAY_W + 2, BAY_Y + BAY_H + 2);
        p.setColor(0xff8d9096);
        c.drawRoundRect(r, 9, 9, p);
        r.set(BAY_X, BAY_Y, BAY_X + BAY_W, BAY_Y + BAY_H);
        p.setShader(new LinearGradient(0, BAY_Y, 0, BAY_Y + BAY_H, 0xff16171a, 0xff2b2d31, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, 8, 8, p);
        p.setShader(null);
        drawChassis(c);
        c.restore();
        // section labels
        enter(c, S_KNOB);
        tp.setTextSize(6);
        tp.setColor(0xff3a3d42);
        tp.setTextAlign(Paint.Align.RIGHT);
        c.drawText("TAPE CHARACTER", 308, KNOB_Y - 6, tp);
        tp.setTextAlign(Paint.Align.LEFT);
        drawKnobBase(c);
        c.restore();
        enter(c, S_VU);
        drawVuFace(c, 12, VU_Y, "L");
        drawVuFace(c, 166, VU_Y, "R");
        c.restore();
        // key bed
        enter(c, S_KEY);
        r.set(8, KEY_Y - 6, 312, KEY_Y + 66);
        p.setColor(0xff1b1c1f);
        c.drawRoundRect(r, 6, 6, p);
        c.restore();
        c.restore();
        return b;
    }

    // Sections from top to bottom: brand, cassette bay, display, meters, switches, knobs, keys.
    // SEC holds where each begins in the 320x569 grid.
    static final int S_HEAD = 0, S_BAY = 1, S_LCD = 2, S_VU = 3, S_SW = 4, S_KNOB = 5, S_KEY = 6;
    static final float[] SEC = {0, BAY_Y - 4, LCD_Y - 3, VU_Y - 4, SW_Y - 4, KNOB_Y - 14, KEY_Y - 8};

    /** How far section i moves down: equal gaps between sections, half a gap above and below. */
    private float secOff(int i) { return extraH * (i + 0.5f) / SEC.length; }

    private void enter(Canvas c, int i) { c.save(); c.translate(0, secOff(i)); }

    /** Screen grid y back to layout grid y (a touch in a gap goes to the nearer section). */
    private float unshift(float y) {
        for (int i = SEC.length - 1; i > 0; i--) {
            float gapMid = SEC[i] + (secOff(i) + secOff(i - 1)) / 2;
            if (y >= gapMid) return y - secOff(i);
        }
        return y - secOff(0);
    }

    private void drawBay(Canvas c, int type, float packL, float packR) {
        float cx = BAY_X + (BAY_W - CassetteArt.W) / 2, deckY = BAY_Y + 4;
        if (shownTrack == null) {
            drawSpindles(c, cx, deckY);
            drawMechanism(c, cx, deckY);
            r.set(BAY_X + 60, BAY_Y + 114, BAY_X + BAY_W - 60, BAY_Y + 130);
            p.setColor(0xb0101114);
            c.drawRoundRect(r, 4, 4, p);
            tp.setTypeface(sansB);
            tp.setTextSize(8.5f);
            tp.setColor(0xffc4c8ce);
            tp.setTextAlign(Paint.Align.CENTER);
            c.drawText("\u23cf  NO TAPE \u2014 TAP TO OPEN THE RACK", BAY_X + BAY_W / 2, BAY_Y + 125, tp);
            tp.setTextAlign(Paint.Align.LEFT);
            drawLowerBezel(c);
            drawDoor(c);
            return;
        }
        float ease = 1 - (1 - insert) * (1 - insert) * (1 - insert);
        // seated tape sits 4 units below the bay top; on eject it pops up a little with the door
        float cy = deckY - (1 - ease) * 210 - (ejecting ? doorOpen * 6 : 0);
        boolean seated = insert >= 1f && !ejecting;
        String key = type + "|" + shownTrack.id + "|" + Math.round(packL * 3) + "|" + Math.round(packR * 3) + "|" + s;
        if (!key.equals(bodyKey) || body == null) {
            int bw = (int) Math.ceil((CassetteArt.W + 6) * s), bh = (int) Math.ceil((CassetteArt.H + 8) * s);
            if (body == null || body.getWidth() != bw || body.getHeight() != bh) {
                if (body != null) body.recycle();
                body = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            }
            body.eraseColor(0);
            Canvas bc = new Canvas(body);
            bc.scale(s, s);
            art.drawBody(bc, type, shownTrack.title, shownTrack.artist, packL, packR);
            bodyKey = key;
        }
        // back to front: deck spindles (while the tape slides in), head block / capstan / pinch
        // roller, the tape, then the cassette shell, whose openings let the mechanism show
        if (!seated) drawSpindles(c, cx, deckY);
        drawMechanism(c, cx, deckY);
        c.save();
        c.clipRect(BAY_X, BAY_Y, BAY_X + BAY_W, BAY_Y + BAY_H);
        c.translate(cx, cy);
        drawTape(c, type, seated);
        c.scale(1 / s, 1 / s);
        c.drawBitmap(body, 0, 0, null);
        c.scale(s, s);
        art.drawHub(c, type, CassetteArt.HUB_LX, angleL);
        art.drawHub(c, type, CassetteArt.HUB_RX, angleR);
        c.restore();
        // the spindles' drive keys poke through the hubs once the tape is down on them
        if (seated) drawSpindles(c, cx, deckY);
        drawLowerBezel(c);
        drawDoor(c);
    }

    private final Shader bezelMetal = new LinearGradient(0, BAY_Y + BAY_H - 15, 0, BAY_Y + BAY_H,
            new int[]{0xff4a4e54, 0xff2b2e32, 0xff1f2124}, null, Shader.TileMode.CLAMP);

    /** Front plate across the bottom of the bay: the head block retracts behind it. */
    private void drawLowerBezel(Canvas c) {
        float top = BAY_Y + 4 + CassetteArt.H + 2.2f, bot = BAY_Y + BAY_H;
        // square top, rounded bottom corners matching the bay recess (no clipPath: not
        // supported by the hardware renderer on Android 4.1)
        r.set(BAY_X, top, BAY_X + BAY_W, bot);
        bezelClip.reset();
        bezelClip.addRoundRect(r, new float[]{0, 0, 0, 0, 8, 8, 8, 8}, Path.Direction.CW);
        p.setColor(0xff000000);                      // opaque: a shader takes the paint's alpha
        p.setShader(bezelMetal);
        c.drawPath(bezelClip, p);
        p.setShader(null);
        p.setColor(0x66000000);                      // shadow the cassette casts on the plate edge
        c.drawRect(BAY_X, top, BAY_X + BAY_W, top + 1.2f, p);
        p.setColor(0x33ffffff);
        c.drawRect(BAY_X, top + 1.2f, BAY_X + BAY_W, top + 1.8f, p);
    }

    private final Path bezelClip = new Path();
    private final Paint tapeP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tapePath = new Path();

    /** Tape along the bottom edge; pushed up a little by the head and onto the capstan when engaged. */
    private void drawTape(Canvas c, int type, boolean seated) {
        float W = CassetteArt.W, hx = W / 2, y0 = CassetteArt.TAPE_Y;
        float headTop = HEAD_TOP + (1 - headPos) * HEAD_TRAVEL;
        float ty = seated ? Math.min(y0, headTop - 0.9f) : y0;
        tapePath.reset();
        tapePath.moveTo(58, y0);
        tapePath.lineTo(hx - 20, y0);
        tapePath.lineTo(hx - 9, ty);
        tapePath.lineTo(hx + 9, ty);
        tapePath.lineTo(hx + 20, y0);
        // at the capstan the pinch roller lifts the tape onto the shaft
        float qx = CassetteArt.CAPSTAN_X, qb = CassetteArt.CAPSTAN_Y + 2.3f;
        float pinch = Math.max(0, (headPos - 0.7f) / 0.3f);   // roller only touches near full travel
        float cyT = seated ? y0 + (qb - y0) * pinch : y0;
        tapePath.lineTo(qx - 12, y0);
        tapePath.lineTo(qx - 2.5f, cyT);
        tapePath.lineTo(qx + 2.5f, cyT);
        tapePath.lineTo(qx + 12, y0);
        tapePath.lineTo(W - 58, y0);
        tapeP.setStyle(Paint.Style.STROKE);
        tapeP.setStrokeWidth(1.8f);
        tapeP.setColor(art.tapeColor(type));
        c.drawPath(tapePath, tapeP);
    }

    /** Reel-table spindles with their three drive keys, turning with the hubs. */
    private void drawSpindles(Canvas c, float cx, float cy) {
        c.save();
        c.clipRect(BAY_X, BAY_Y, BAY_X + BAY_W, BAY_Y + BAY_H);
        c.translate(cx, cy);
        float[] xs = {CassetteArt.HUB_LX, CassetteArt.HUB_RX};
        float[] an = {angleL, angleR};
        for (int i = 0; i < 2; i++) {
            float x = xs[i], y = CassetteArt.HUB_Y;
            c.save();
            c.rotate(an[i], x, y);
            p.setColor(0xffb8bdc4);
            for (int k = 0; k < 3; k++) {
                c.save();
                c.rotate(k * 120 + 30, x, y);   // between the hub's six teeth
                r.set(x - 1.3f, y - 8.2f, x + 1.3f, y - 2);
                c.drawRoundRect(r, 0.8f, 0.8f, p);
                c.restore();
            }
            p.setShader(spindleMetal);
            c.translate(x, y);
            c.drawCircle(0, 0, 3.6f, p);
            p.setShader(null);
            c.restore();
            p.setColor(0xff2a2d31);
            c.drawCircle(x, y, 1.1f, p);
        }
        c.restore();
    }

    private final Shader spindleMetal = new RadialGradient(-1.2f, -1.2f, 4.5f, 0xfff2f4f6, 0xff7d838b, Shader.TileMode.CLAMP);
    private final Shader headMetal = new LinearGradient(-11, 0, 11, 0,
            new int[]{0xff6f757d, 0xffe9edf1, 0xffffffff, 0xffaab1b9, 0xff656b73}, new float[]{0, 0.3f, 0.45f, 0.75f, 1},
            Shader.TileMode.CLAMP);
    private final Shader rubber = new RadialGradient(-1.5f, -1.5f, 7.5f, 0xff3a3a3a, 0xff0c0c0c, Shader.TileMode.CLAMP);
    static final float HEAD_TOP = 177.2f, HEAD_TRAVEL = 15f;

    /**
     * The deck's own parts, drawn behind the cassette: the sliding head block (erase head,
     * record/play head with tape guides, bracket, azimuth screw, leads), a single capstan on
     * the take-up side, and the pinch roller on a diagonal swing arm (no auto-reverse).
     */
    private void drawMechanism(Canvas c, float cx, float cy) {
        c.save();
        c.clipRect(BAY_X, BAY_Y, BAY_X + BAY_W, BAY_Y + BAY_H);
        c.translate(cx, cy);
        float off = (1 - headPos) * HEAD_TRAVEL;
        float W = CassetteArt.W, hx = W / 2;

        // head base plate sliding on two rails
        p.setColor(0xff141518);
        c.drawRect(hx - 40, 186, hx - 36, 206, p);
        c.drawRect(hx + 36, 186, hx + 40, 206, p);
        r.set(hx - 46, 192 + off, hx + 46, 210 + off);
        p.setShader(plateMetal);
        c.save();
        c.translate(0, off);
        r.offset(0, -off);
        c.drawRoundRect(r, 2, 2, p);
        c.restore();
        p.setShader(null);
        p.setColor(0xff26282c);
        r.set(hx - 39.5f, 196 + off, hx - 36.5f, 204 + off); c.drawRoundRect(r, 1.5f, 1.5f, p);
        r.set(hx + 36.5f, 196 + off, hx + 39.5f, 204 + off); c.drawRoundRect(r, 1.5f, 1.5f, p);

        // lead wires from the head
        int[] wires = {0xffd03a2f, 0xfff2f2f2, 0xff2f62c9, 0xff1a1a1a};
        p.setStrokeWidth(1.1f);
        for (int i = 0; i < 4; i++) {
            p.setColor(wires[i]);
            float wx = hx - 4.5f + i * 3;
            c.drawLine(wx, 196 + off, wx + (i - 1.5f) * 2.5f, 212, p);
        }

        // erase head (enters the small window left of the head window)
        float ex = CassetteArt.ERASE_X;
        c.save();
        c.translate(ex, 0);
        c.scale(0.45f, 1);
        p.setShader(headMetal);
        r.set(-11, HEAD_TOP + 2 + off, 11, 196 + off);
        c.drawRoundRect(r, 8, 4, p);
        p.setShader(null);
        c.restore();
        p.setColor(0xff3b3f45);
        c.drawRect(ex - 1, HEAD_TOP + 2.5f + off, ex + 1, HEAD_TOP + 3.3f + off, p);

        // tape guides either side of the record/play head
        for (float gx : new float[]{hx - 15.5f, hx + 15.5f}) {
            p.setColor(0xffa9afb6);
            c.drawRect(gx - 1.3f, HEAD_TOP + 3 + off, gx + 1.3f, 197 + off, p);
            p.setColor(0xffe4e7ea);
            r.set(gx - 3.6f, HEAD_TOP + 1.6f + off, gx + 3.6f, HEAD_TOP + 3.2f + off);
            c.drawRoundRect(r, 0.8f, 0.8f, p);
            r.set(gx - 3.6f, HEAD_TOP + 5.8f + off, gx + 3.6f, HEAD_TOP + 7.2f + off);
            c.drawRoundRect(r, 0.8f, 0.8f, p);
        }

        // record/play head: shield can with a rounded face, gap, seam and a printed mark
        c.save();
        c.translate(hx, 0);
        p.setShader(headMetal);
        r.set(-10.5f, HEAD_TOP + off, 10.5f, 196 + off);
        c.drawRoundRect(r, 9, 5, p);
        p.setShader(null);
        p.setColor(0x66000000);
        c.drawRect(-10.5f, 186.5f + off, 10.5f, 187.2f + off, p);
        p.setColor(0xff22262b);
        c.drawRect(-0.35f, HEAD_TOP + 0.2f + off, 0.35f, HEAD_TOP + 4.5f + off, p);
        tp.setTypeface(sansB);
        tp.setTextSize(3.6f);
        tp.setColor(0xff4a5058);
        tp.setTextAlign(Paint.Align.CENTER);
        c.drawText("R/P  LC-OFC", 0, 192.5f + off, tp);
        tp.setTextAlign(Paint.Align.LEFT);
        c.restore();
        // mounting bracket with two screws, azimuth screw and its spring
        p.setColor(0xff7a8089);
        r.set(hx - 19, 196 + off, hx + 19, 201 + off);
        c.drawRoundRect(r, 1.2f, 1.2f, p);
        drawTinyScrew(c, hx - 15, 198.5f + off);
        drawTinyScrew(c, hx + 15, 198.5f + off);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(0.7f);
        p.setColor(0xffc7ccd2);
        float sx = hx + 13.5f;
        for (int k = 0; k < 4; k++) c.drawLine(sx - 1.6f, 189 + k * 1.6f + off, sx + 1.6f, 189.8f + k * 1.6f + off, p);
        p.setStyle(Paint.Style.FILL);
        drawTinyScrew(c, sx, 187.6f + off);

        // capstan: steel shaft coming through the deck, always spinning with the capstan motor
        float qx = CassetteArt.CAPSTAN_X, qy = CassetteArt.CAPSTAN_Y;
        p.setColor(0xff0e0f11);
        c.drawCircle(qx, qy, 3.4f, p);
        p.setShader(spindleMetal);
        c.save();
        c.translate(qx, qy);
        c.drawCircle(0, 0, 2.2f, p);
        c.restore();
        p.setShader(null);

        // pinch roller on its arm, pivoting below and to the right; swings up against the capstan
        float pvx = qx + 13, pvy = 192;   // short arm, pivot just below-right of the roller
        float rx0 = qx, ry0 = qy + 2.2f + 0.9f + 6.2f;   // tape squeezed between roller and capstan
        double len = Math.hypot(rx0 - pvx, ry0 - pvy);
        double a = Math.atan2(ry0 - pvy, rx0 - pvx) - Math.toRadians(40) * (1 - Math.max(0, (headPos - 0.7f) / 0.3f));
        float rx = pvx + (float) (Math.cos(a) * len), ry = pvy + (float) (Math.sin(a) * len);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(5.5f);
        p.setColor(0xff4b5057);
        c.drawLine(pvx, pvy, rx, ry, p);
        p.setStrokeWidth(3.2f);
        p.setColor(0xff8c929a);
        c.drawLine(pvx, pvy, rx, ry, p);
        p.setStrokeCap(Paint.Cap.BUTT);
        p.setColor(0xff6b7178);
        c.drawCircle(pvx, pvy, 3.8f, p);
        // torsion spring wound round the pivot, its leg resting on the arm
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(0.7f);
        p.setColor(0xffd9dde2);
        r.set(pvx - 5.2f, pvy - 5.2f, pvx + 5.2f, pvy + 5.2f);
        c.drawArc(r, -20, 250, false, p);
        r.set(pvx - 6.3f, pvy - 6.3f, pvx + 6.3f, pvy + 6.3f);
        c.drawArc(r, -10, 240, false, p);
        p.setStyle(Paint.Style.FILL);
        drawTinyScrew(c, pvx, pvy);
        c.save();
        c.translate(rx, ry);
        p.setShader(rubber);
        c.drawCircle(0, 0, 6.2f, p);
        p.setShader(null);
        p.setColor(0xffa3a9b0);
        c.drawCircle(0, 0, 2.2f, p);
        p.setColor(0xff3d4146);
        c.drawCircle(0, 0, 0.9f, p);
        double ra = Math.toRadians(rollerAngle);
        p.setColor(0xff4a4a4a);
        c.drawCircle((float) Math.cos(ra) * 4.3f, (float) Math.sin(ra) * 4.3f, 0.8f, p);
        c.restore();
        c.restore();
    }

    private final Shader plateMetal = new LinearGradient(0, 192, 0, 210, 0xff6a7078, 0xff33363b, Shader.TileMode.CLAMP);

    private void drawTinyScrew(Canvas c, float x, float y) {
        p.setColor(0xffd4d8dd);
        c.drawCircle(x, y, 1.6f, p);
        p.setColor(0xff4a4f55);
        p.setStrokeWidth(0.5f);
        c.drawLine(x - 1.1f, y, x + 1.1f, y, p);
        c.drawLine(x, y - 1.1f, x, y + 1.1f, p);
    }

    /** Pressed-steel chassis behind the cassette (baked into the panel bitmap). */
    private void drawChassis(Canvas c) {
        float cx = BAY_X + (BAY_W - CassetteArt.W) / 2, cy = BAY_Y + 4, W = CassetteArt.W;
        c.save();
        r.set(BAY_X, BAY_Y, BAY_X + BAY_W, BAY_Y + BAY_H);
        Path clip = new Path();
        clip.addRoundRect(r, 8, 8, Path.Direction.CW);
        c.clipPath(clip);
        p.setShader(new LinearGradient(0, BAY_Y, 0, BAY_Y + BAY_H, new int[]{0xff3b3e43, 0xff2c2f33, 0xff35383d}, null, Shader.TileMode.CLAMP));
        c.drawRect(r, p);
        p.setShader(null);
        // brushed grain
        Random rnd = new Random(11);
        p.setStrokeWidth(0.35f);
        for (float y = BAY_Y; y < BAY_Y + BAY_H; y += 0.7f) {
            p.setColor(rnd.nextBoolean() ? 0x0effffff : 0x10000000);
            float x0 = BAY_X + rnd.nextFloat() * BAY_W * 0.4f;
            c.drawLine(x0, y, x0 + BAY_W * (0.3f + rnd.nextFloat() * 0.6f), y, p);
        }
        c.translate(cx, cy);
        // cassette holder outline and stamped ribs
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1);
        p.setColor(0x30ffffff);
        r.set(-1, -1, W + 1, CassetteArt.H + 1);
        c.drawRoundRect(r, 9, 9, p);
        p.setStyle(Paint.Style.FILL);
        for (float y : new float[]{112, 130}) {
            p.setColor(0x26ffffff); c.drawRect(14, y, W - 14, y + 0.8f, p);
            p.setColor(0x40000000); c.drawRect(14, y + 0.8f, W - 14, y + 2, p);
        }
        // lightening holes in the plate
        for (float[] hp : new float[][]{{W / 2, 36, 9}, {W / 2, 78, 6}, {30, 150, 5}, {W - 30, 150, 5}}) {
            p.setColor(0xff0b0c0d);
            c.drawCircle(hp[0], hp[1], hp[2], p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(0.8f);
            p.setColor(0x40ffffff);
            c.drawCircle(hp[0] + 0.4f, hp[1] + 0.4f, hp[2], p);
            p.setStyle(Paint.Style.FILL);
        }
        // reel tables: brake drum with a rubber ring
        for (float x : new float[]{CassetteArt.HUB_LX, CassetteArt.HUB_RX}) {
            float y = CassetteArt.HUB_Y;
            p.setShader(new RadialGradient(x - 3, y - 3, 20, 0xff6d737b, 0xff2a2d31, Shader.TileMode.CLAMP));
            c.drawCircle(x, y, 17, p);
            p.setShader(null);
            p.setColor(0xff17181a);
            c.drawCircle(x, y, 12.5f, p);
            p.setColor(0xff4a4e54);
            c.drawCircle(x, y, 10.5f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(0.6f);
            p.setColor(0x55ffffff);
            c.drawCircle(x, y, 16.6f, p);
            p.setStyle(Paint.Style.FILL);
        }
        // locating pins
        for (float x : new float[]{CassetteArt.LOC_LX, CassetteArt.LOC_RX}) {
            p.setShader(new RadialGradient(x - 1, CassetteArt.HOLE_Y - 1, 4, 0xffe9d9a8, 0xff8a7134, Shader.TileMode.CLAMP));
            c.drawCircle(x, CassetteArt.HOLE_Y, 2.4f, p);
            p.setShader(null);
        }
        // tape-type and write-protect detector fingers along the top
        p.setColor(0xff9aa0a8);
        for (float x : new float[]{19, 105.5f, 135.5f, 154.5f, 184.5f, W - 19}) {
            r.set(x - 1.6f, -4, x + 1.6f, 3.5f);
            c.drawRoundRect(r, 1, 1, p);
        }
        // screws and stamped markings
        drawTinyScrewBig(c, 10, 120);
        drawTinyScrewBig(c, W - 10, 120);
        drawTinyScrewBig(c, W / 2 - 24, 140);
        drawTinyScrewBig(c, W / 2 + 24, 140);
        tp.setTypeface(sansB);
        tp.setTextSize(4.5f);
        tp.setColor(0x55e6e9ec);
        tp.setTextAlign(Paint.Align.CENTER);
        c.drawText("TD-416 MECHANISM  ·  DC SERVO  ·  2-MOTOR", W / 2, 155, tp);
        tp.setTextAlign(Paint.Align.LEFT);
        c.restore();
    }

    private void drawTinyScrewBig(Canvas c, float x, float y) {
        p.setShader(new RadialGradient(x - 0.8f, y - 0.8f, 3.5f, 0xffe6e8eb, 0xff5d6268, Shader.TileMode.CLAMP));
        c.drawCircle(x, y, 2.6f, p);
        p.setShader(null);
        p.setColor(0xff34373b);
        p.setStrokeWidth(0.7f);
        c.drawLine(x - 1.7f, y, x + 1.7f, y, p);
        c.drawLine(x, y - 1.7f, x, y + 1.7f, p);
    }

    private final Shader doorGlass = new LinearGradient(0, BAY_Y, 0, BAY_Y + BAY_H,
            new int[]{0x6a1a1e24, 0x3a0c0e12, 0x5a14171c}, null, Shader.TileMode.CLAMP);
    private final Shader doorShine = new LinearGradient(BAY_X, BAY_Y, BAY_X + 120, BAY_Y + 120,
            new int[]{0x40ffffff, 0x10ffffff, 0x00ffffff}, new float[]{0, 0.35f, 1}, Shader.TileMode.CLAMP);
    private final Path door = new Path();

    /** Smoked-acrylic cassette door with a metal frame; hinged at the back (top), the front edge lifts towards the viewer. */
    private void drawDoor(Canvas c) {
        float o = doorOpen;
        float top = BAY_Y - 2;
        float spread = o * 14;                      // front edge comes closer -> looks wider
        float x0 = BAY_X - 2, x1 = BAY_X + BAY_W + 2, bot = BAY_Y + BAY_H + 2 - o * BAY_H * 0.82f;
        door.reset();
        door.moveTo(x0, top);
        door.lineTo(x1, top);
        door.lineTo(x1 + spread, bot);
        door.lineTo(x0 - spread, bot);
        door.close();
        // glass
        p.setShader(doorGlass);
        c.drawPath(door, p);
        p.setShader(doorShine);
        c.drawPath(door, p);
        p.setShader(null);
        // frame
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(5);
        p.setColor(0xffa6abb2);
        c.drawPath(door, p);
        p.setStrokeWidth(1);
        p.setColor(0xff5d6168);
        c.drawPath(door, p);
        p.setStyle(Paint.Style.FILL);
        // printing on the glass
        if (o < 0.5f) {
            tp.setTypeface(sansB);
            tp.setTextSize(6);
            tp.setColor(0xccd8dce2);
            tp.setTextAlign(Paint.Align.LEFT);
            c.drawText("⏏ PUSH EJECT", BAY_X + 8, bot - 8, tp);
            tp.setTextAlign(Paint.Align.RIGHT);
            c.drawText("TYPE I · II · IV  AUTO SELECT", BAY_X + BAY_W - 10, top + 11, tp);
            tp.setTextAlign(Paint.Align.LEFT);
        }
    }

    private void drawLcd(Canvas c, AudioEngine eng, float dt) {
        r.set(10, LCD_Y, 226, LCD_Y + 34);
        p.setColor(0xff0b1410);
        c.drawRoundRect(r, 4, 4, p);
        p.setShader(lcdGlow);
        c.drawRoundRect(r, 4, 4, p);
        p.setShader(null);
        tp.setTypeface(mono);
        tp.setTextAlign(Paint.Align.LEFT);
        String line1, line2;
        if (eng != null && eng.loading) { line1 = "LOADING TAPE"; line2 = shownTrack == null ? "" : shownTrack.title; }
        else if (message.length() > 0) { line1 = message; line2 = shownTrack == null ? "" : shownTrack.title; }
        else if (shownTrack == null) { line1 = "INSERT TAPE"; line2 = "⏏ EJECT → RACK"; }
        else {
            line1 = shownTrack.title;
            line2 = (shownTrack.artist.length() > 0 ? shownTrack.artist : "") + (shownTrack.kind == Track.YOUTUBE ? "  [YT]" : shownTrack.video ? "  [VIDEO→AUDIO]" : "");
        }
        if (eng != null && eng.buffering) line2 = "BUFFERING...";
        else if (eng != null && eng.downloadFraction >= 0 && eng.downloadFraction < 0.999f && !eng.loading)
            line2 = String.format("DL %3d%%  ", (int) (eng.downloadFraction * 100)) + line2;
        c.save();
        c.clipRect(14, LCD_Y, 222, LCD_Y + 34);
        tp.setTextSize(11);
        tp.setColor(0xff57ffb0);
        float w1 = tp.measureText(line1);
        float x = 16;
        if (w1 > 204 && eng != null && eng.motorSpeed > 0) {
            marquee += dt * 28;
            float span = w1 + 40;
            x = 16 - (marquee % span);
            c.drawText(line1, x + span, LCD_Y + 15, tp);
        }
        c.drawText(line1, x, LCD_Y + 15, tp);
        tp.setTextSize(9);
        String codec = eng == null || shownTrack == null || eng.loading ? "" : eng.codec;
        float cw = 0;
        if (codec.length() > 0) {
            tp.setTextSize(6.5f);
            cw = tp.measureText(codec) + 6;
            tp.setColor(0xff1d7a50);
            tp.setTextAlign(Paint.Align.RIGHT);
            c.drawText(codec, 220, LCD_Y + 28, tp);
            tp.setTextAlign(Paint.Align.LEFT);
            tp.setTextSize(9);
        }
        tp.setColor(0xff2fbf7c);
        c.drawText(CassetteArt.ellipsize(line2, 204 - cw, tp), 16, LCD_Y + 28, tp);
        c.restore();
        // counter drums
        long ms = eng == null ? 0 : eng.positionMs;
        long sec = ms / 1000;
        String cnt = String.format("%02d%02d", Math.min(99, sec / 60), sec % 60);
        float frac = (ms % 1000) / 1000f;
        r.set(232, LCD_Y, 310, LCD_Y + 34);
        p.setColor(0xff26282c);
        c.drawRoundRect(r, 4, 4, p);
        tp.setTypeface(mono);
        tp.setTextSize(17);
        tp.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < 4; i++) {
            float dx = 238 + i * 17 + (i >= 2 ? 4 : 0);
            r.set(dx, LCD_Y + 5, dx + 14, LCD_Y + 29);
            p.setShader(drumShade);
            c.drawRect(r, p);
            p.setShader(null);
            c.save();
            c.clipRect(r);
            int d = cnt.charAt(i) - '0';
            // last drum rolls smoothly
            float roll = (i == 3 && eng != null && eng.motorSpeed > 0) ? frac * frac * frac * frac : 0;
            tp.setColor(0xfff2f2f2);
            c.drawText(String.valueOf(d), dx + 7, LCD_Y + 23 - roll * 20, tp);
            if (roll > 0) c.drawText(String.valueOf((d + 1) % 10), dx + 7, LCD_Y + 43 - roll * 20, tp);
            c.restore();
        }
        p.setColor(0xfff2f2f2);
        c.drawCircle(272, LCD_Y + 13, 1.2f, p);
        c.drawCircle(272, LCD_Y + 21, 1.2f, p);
        tp.setTextAlign(Paint.Align.LEFT);
    }

    private void drawVuFace(Canvas c, float x, float y, String ch) {
        float w = 142, h = 60;
        r.set(x, y, x + w, y + h);
        p.setColor(0xff1a1a1a);
        c.drawRoundRect(r, 4, 4, p);
        r.set(x + 3, y + 3, x + w - 3, y + h - 3);
        p.setShader(new RadialGradient(x + w / 2, y + h, w * 0.75f, 0xfffff1c8, 0xffe8c983, Shader.TileMode.CLAMP));
        c.drawRect(r, p);
        p.setShader(null);
        float cx = x + w / 2, cy = y + h + 18, rad = 62;
        // scale: deflection is proportional to voltage, like a real VU meter
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.4f);
        p.setColor(0xff2a2a2a);
        r.set(cx - rad, cy - rad, cx + rad, cy + rad);
        c.drawArc(r, -140, 76, false, p);
        p.setColor(0xffc62828);
        p.setStrokeWidth(3);
        c.drawArc(r, -64, 24, false, p);
        p.setStyle(Paint.Style.FILL);
        tp.setTypeface(sansB);
        tp.setTextSize(5.5f);
        tp.setTextAlign(Paint.Align.CENTER);
        int[] marks = {-20, -10, -7, -5, -3, 0, 3};
        for (int db : marks) {
            float a = vuAngle(db);
            double rad1 = Math.toRadians(a);
            float sx = cx + (float) Math.cos(rad1) * rad, sy = cy + (float) Math.sin(rad1) * rad;
            float ex = cx + (float) Math.cos(rad1) * (rad + 4), ey = cy + (float) Math.sin(rad1) * (rad + 4);
            p.setColor(db >= 0 ? 0xffc62828 : 0xff2a2a2a);
            p.setStrokeWidth(1);
            c.drawLine(sx, sy, ex, ey, p);
            tp.setColor(db >= 0 ? 0xffc62828 : 0xff2a2a2a);
            c.drawText(db > 0 ? "+" + db : String.valueOf(Math.abs(db)), cx + (float) Math.cos(rad1) * (rad + 9), cy + (float) Math.sin(rad1) * (rad + 9) + 2, tp);
        }
        tp.setTextSize(9);
        tp.setColor(0xff2a2a2a);
        c.drawText("VU", cx, y + 44, tp);
        tp.setTextSize(6);
        c.drawText(ch, x + 10, y + 12, tp);
        tp.setTextAlign(Paint.Align.LEFT);
    }

    private void drawVu(Canvas c, float x, float y, float peak) {
        float w = 142, h = 60;
        float cx = x + w / 2, cy = y + h + 18, rad = 62;
        // needle: 0 VU = -12 dBFS peak
        float db = peak > 1e-5f ? (float) (20 * Math.log10(peak)) + 12 : -40;
        float a = vuAngle(Math.max(-30, Math.min(5, db)));
        double ra = Math.toRadians(a);
        c.save();
        c.clipRect(x + 3, y + 3, x + w - 3, y + h - 3);
        p.setColor(0xff111111);
        p.setStrokeWidth(1.1f);
        c.drawLine(cx, cy, cx + (float) Math.cos(ra) * (rad + 3), cy + (float) Math.sin(ra) * (rad + 3), p);
        c.restore();
        // pivot cover
        p.setColor(0xff1a1a1a);
        r.set(x + 3, y + h - 9, x + w - 3, y + h - 3);
        c.drawRect(r, p);
        // lamp glow
        p.setShader(x < 100 ? vuGlowL : vuGlowR);
        r.set(x + 3, y + 3, x + w - 3, y + h - 3);
        c.drawRect(r, p);
        p.setShader(null);
        tp.setTextAlign(Paint.Align.LEFT);
    }

    /** VU scale angle (degrees, canvas coordinates) for a dB value. */
    static float vuAngle(float db) {
        float v = (float) Math.pow(10, db / 20) / (float) Math.pow(10, 3 / 20.0); // 0..1 at +3
        return -140 + 76 * Math.max(0, Math.min(1.06f, v));
    }

    // ---- slide switches
    static final String[][] SW_LABELS = {{"NORMAL", "HIGH", "METAL"}, {"OFF", "B", "C"}, {"PORT", "HOME", "HI-FI"}};
    static final String[] SW_TITLES = {"TAPE", "NR", "DECK"};
    static final float[] SW_X = {12, 128, 216};
    static final float[] SW_W = {110, 82, 92};

    private int switchValue(TapeProcessor.Params prm, int i) {
        if (i == 0) return prm.tape;
        if (i == 1) return prm.nr;
        return prm.deck == TapeProcessor.DECK_PORTABLE ? 0 : prm.deck == TapeProcessor.DECK_CONSUMER ? 1 : 2;
    }

    private void drawSwitches(Canvas c, TapeProcessor.Params prm) {
        for (int i = 0; i < 3; i++) {
            float x = SW_X[i], w = SW_W[i], y = SW_Y;
            int v = switchValue(prm, i);
            tp.setTypeface(sansB);
            tp.setTextSize(6.2f);
            tp.setTextAlign(Paint.Align.CENTER);
            for (int k = 0; k < 3; k++) {
                float lx = x + w * (k + 0.5f) / 3;
                boolean on = k == v;
                tp.setColor(on ? (i == 0 ? TAPE_COLORS[k] : 0xff0d47a1) : 0xff4a4d52);
                c.drawText(SW_LABELS[i][k], lx, y + 8, tp);
                if (on) {
                    p.setColor(i == 0 ? TAPE_COLORS[k] : 0xffff5a1f);
                    c.drawCircle(lx, y + 36, 2, p);
                    p.setShader(new RadialGradient(lx, y + 36, 6, 0x88ff7a3a, 0x00ff7a3a, Shader.TileMode.CLAMP));
                    c.drawCircle(lx, y + 36, 6, p);
                    p.setShader(null);
                } else {
                    p.setColor(0xff6a3b2a);
                    c.drawCircle(lx, y + 36, 1.6f, p);
                }
            }
            // slot
            r.set(x + 6, y + 13, x + w - 6, y + 27);
            p.setColor(0xff17181b);
            c.drawRoundRect(r, 3, 3, p);
            // knob
            float kw = (w - 12) / 3;
            float kx = x + 6 + kw * v;
            r.set(kx + 1, y + 12, kx + kw - 1, y + 28);
            p.setShader(switchKnob);
            c.drawRoundRect(r, 2.5f, 2.5f, p);
            p.setShader(null);
            p.setColor(0x55000000);
            for (int g = 0; g < 4; g++) c.drawRect(kx + kw / 2 - 5 + g * 3, y + 15, kx + kw / 2 - 4 + g * 3, y + 25, p);
            tp.setColor(0xff3a3d42);
            tp.setTextSize(5.5f);
            c.drawText(SW_TITLES[i], x + w / 2, y + 47, tp);
        }
        tp.setTextAlign(Paint.Align.LEFT);
    }

    static final int[] TAPE_COLORS = {0xffc0561b, 0xff1f4e9c, 0xff9a7a20};

    // ---- knobs
    private float knobValue(TapeProcessor.Params prm, int i) {
        switch (i) {
            case 0: return prm.recLevel;
            case 1: return prm.bias;
            case 2: return prm.wowFlutter;
            case 3: return prm.hiss;
            case 4: return prm.dropouts;
            default: return prm.azimuth;
        }
    }

    private void setKnob(TapeProcessor.Params prm, int i, float v) {
        v = Math.max(KMIN[i], Math.min(KMAX[i], v));
        switch (i) {
            case 0: prm.recLevel = Math.round(v * 2) / 2f; break;
            case 1: prm.bias = Math.round(v * 4) / 4f; break;
            case 2: prm.wowFlutter = Math.round(v * 100) / 100f; break;
            case 3: prm.hiss = Math.round(v * 2) / 2f; break;
            case 4: prm.dropouts = Math.round(v * 2) / 2f; break;
            default: prm.azimuth = Math.round(v * 4) / 4f; break;
        }
    }

    private String knobText(int i, float v) {
        switch (i) {
            case 0: return String.format("%+.1fdB", v);
            case 1: return String.format("%+.2fdB", v);
            case 2: return String.format("%.2f%%", v);
            case 3: return v <= -92 ? "OFF" : String.format("%.1fdB", v);
            case 4: return v <= 0 ? "OFF" : String.format("%.1f/m", v);
            default: return String.format("%+.2f'", v);
        }
    }

    private void drawKnobs(Canvas c, TapeProcessor.Params prm) {
        for (int i = 0; i < 6; i++) {
            float cx = 32 + i * 51.2f, cy = KNOB_Y + 22;
            float v = knobValue(prm, i);
            float t = (v - KMIN[i]) / (KMAX[i] - KMIN[i]);
            drawKnobPointer(c, i, cx, cy, v, t);
        }
        tp.setTextAlign(Paint.Align.LEFT);
    }

    private void drawKnobBase(Canvas c) {
        for (int i = 0; i < 6; i++) {
            float cx = 32 + i * 51.2f, cy = KNOB_Y + 22;
            // scale dots
            p.setColor(0xff3a3d42);
            for (int k = 0; k <= 10; k++) {
                double a = Math.toRadians(135 + k * 27);
                c.drawCircle(cx + (float) Math.cos(a) * 21, cy + (float) Math.sin(a) * 21, k % 5 == 0 ? 1.1f : 0.6f, p);
            }
            // knurled skirt
            p.setShader(new SweepGradient(cx, cy, new int[]{0xff2b2b2b, 0xff5a5a5a, 0xff1a1a1a, 0xff4a4a4a, 0xff2b2b2b}, null));
            c.drawCircle(cx, cy, 16, p);
            p.setShader(null);
            p.setColor(0xff0e0e0e);
            p.setStrokeWidth(0.6f);
            for (int k = 0; k < 36; k++) {
                double a = Math.toRadians(k * 10);
                c.drawLine(cx + (float) Math.cos(a) * 13.5f, cy + (float) Math.sin(a) * 13.5f, cx + (float) Math.cos(a) * 16, cy + (float) Math.sin(a) * 16, p);
            }
            // aluminium cap
            p.setShader(new SweepGradient(cx, cy, new int[]{0xffdadde2, 0xff9da2aa, 0xfff6f7f9, 0xff9da2aa, 0xffdadde2}, null));
            c.drawCircle(cx, cy, 11.5f, p);
            p.setShader(null);
            tp.setTypeface(sansB);
            tp.setTextSize(5.6f);
            tp.setTextAlign(Paint.Align.CENTER);
            tp.setColor(0xff3a3d42);
            c.drawText(KNOB[i], cx, KNOB_Y + 52, tp);
        }
        tp.setTextAlign(Paint.Align.LEFT);
    }

    private void drawKnobPointer(Canvas c, int i, float cx, float cy, float v, float t) {
        {
            double a = Math.toRadians(135 + t * 270);
            p.setColor(i == dragKnob ? 0xffff5a1f : 0xff1d1d1d);
            p.setStrokeWidth(1.8f);
            c.drawLine(cx + (float) Math.cos(a) * 4, cy + (float) Math.sin(a) * 4, cx + (float) Math.cos(a) * 10.5f, cy + (float) Math.sin(a) * 10.5f, p);
            r.set(cx - 22, KNOB_Y + 55, cx + 22, KNOB_Y + 64);
            p.setColor(0xff0b1410);
            c.drawRoundRect(r, 2, 2, p);
            tp.setTextAlign(Paint.Align.CENTER);
            tp.setTypeface(mono);
            tp.setTextSize(6.6f);
            tp.setColor(i == dragKnob ? 0xffffb74d : 0xff57ffb0);
            c.drawText(knobText(i, v), cx, KNOB_Y + 62, tp);
        }
    }

    // ---- FX on/off lamp switch (top right)
    private void drawFxLamp(Canvas c, boolean on) {
        r.set(262, 8, 310, 30);
        p.setColor(0xff1b1c1f);
        c.drawRoundRect(r, 4, 4, p);
        p.setColor(on ? 0xffff6a2a : 0xff4a2a20);
        c.drawCircle(273, 19, 3.5f, p);
        if (on) {
            p.setShader(new RadialGradient(273, 19, 9, 0x99ff7a3a, 0x00ff7a3a, Shader.TileMode.CLAMP));
            c.drawCircle(273, 19, 9, p);
            p.setShader(null);
        }
        tp.setTypeface(sansB);
        tp.setTextSize(6);
        tp.setColor(0xffe0e0e0);
        tp.setTextAlign(Paint.Align.LEFT);
        c.drawText(direct ? "DIRECT" : "TAPE FX", 280, 17, tp);
        tp.setColor(0xff9a9a9a);
        c.drawText(on && !direct ? "ON" : "OFF", 280, 25, tp);
    }

    // ---- transport keys
    private boolean keyLatched(int k, AudioEngine eng) {
        boolean playing = eng != null && eng.isPlaying();
        if (k == K_PLAY) return playing || paused;
        if (k == K_PAUSE) return paused;
        if (k == K_FF) return windDir > 0;
        if (k == K_REW) return windDir < 0;
        return false;
    }

    private void drawKeys(Canvas c, AudioEngine eng) {
        for (int k = 0; k < 6; k++) {
            float x = 13 + k * 49.5f, y = KEY_Y;
            boolean down = k == pressedKey || keyLatched(k, eng);
            float dy = down ? 3 : 0;
            r.set(x, y + dy, x + 46, y + 56 + dy * 0.3f);
            p.setShader(down ? keyDown : keyUp);
            c.drawRoundRect(r, 3, 3, p);
            p.setShader(null);
            p.setColor(0xff6d7178);
            c.drawRect(x, y + 50 + dy, x + 46, y + 56 + dy * 0.3f, p);
            // key face line
            p.setColor(k == K_PLAY ? 0xff2e7d32 : k == K_EJECT ? 0xff37474f : 0xff212121);
            drawSymbol(c, k, x + 23, y + 26 + dy);
            if (k == K_PLAY && down && eng != null && eng.isPlaying()) {
                p.setColor(0xff4caf50);
                c.drawCircle(x + 39, y + 9 + dy, 2, p);
            }
        }
    }

    private void drawSymbol(Canvas c, int k, float cx, float cy) {
        path.reset();
        switch (k) {
            case K_EJECT:
                path.moveTo(cx - 8, cy + 1); path.lineTo(cx + 8, cy + 1); path.lineTo(cx, cy - 8); path.close();
                c.drawPath(path, p);
                c.drawRect(cx - 8, cy + 4, cx + 8, cy + 7, p);
                break;
            case K_REW:
                path.moveTo(cx, cy - 7); path.lineTo(cx, cy + 7); path.lineTo(cx - 9, cy); path.close();
                path.moveTo(cx + 9, cy - 7); path.lineTo(cx + 9, cy + 7); path.lineTo(cx, cy); path.close();
                c.drawPath(path, p);
                break;
            case K_PLAY:
                path.moveTo(cx - 6, cy - 8); path.lineTo(cx - 6, cy + 8); path.lineTo(cx + 8, cy); path.close();
                c.drawPath(path, p);
                break;
            case K_PAUSE:
                c.drawRect(cx - 7, cy - 7, cx - 2, cy + 7, p);
                c.drawRect(cx + 2, cy - 7, cx + 7, cy + 7, p);
                break;
            case K_STOP:
                c.drawRect(cx - 7, cy - 7, cx + 7, cy + 7, p);
                break;
            case K_FF:
                path.moveTo(cx - 9, cy - 7); path.lineTo(cx - 9, cy + 7); path.lineTo(cx, cy); path.close();
                path.moveTo(cx, cy - 7); path.lineTo(cx, cy + 7); path.lineTo(cx + 9, cy); path.close();
                c.drawPath(path, p);
                break;
        }
    }

    // ------------------------------------------------------------------ touch

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = (e.getX() - ox) / s, y = unshift((e.getY() - oy) / s);
        PlayerService svc = host.service();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                int k = keyAt(x, y);
                if (k >= 0) {
                    pressedKey = k;
                    keyDownAt = SystemClock.uptimeMillis();
                    if ((k == K_FF || k == K_REW) && svc != null && svc.current() != null) {
                        final int key = k;
                        postDelayed(new Runnable() {
                            public void run() {
                                if (pressedKey == key) { windDir = key == K_FF ? 1 : -1; invalidate(); }
                            }
                        }, 350);
                    }
                    performHapticFeedback(0);
                    invalidate();
                    return true;
                }
                int kn = knobAt(x, y);
                if (kn >= 0 && svc != null) {
                    long now = SystemClock.uptimeMillis();
                    if (kn == lastKnobTapId && now - lastKnobTap < 300) {
                        setKnob(svc.params, kn, KDEF[kn]);
                        svc.applyParams();
                    }
                    lastKnobTap = now;
                    lastKnobTapId = kn;
                    dragKnob = kn;
                    dragY = y;
                    dragStart = knobValue(svc.params, kn);
                    getParent().requestDisallowInterceptTouchEvent(true);
                    invalidate();
                    return true;
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (dragKnob >= 0 && svc != null) {
                    float range = KMAX[dragKnob] - KMIN[dragKnob];
                    setKnob(svc.params, dragKnob, dragStart + (dragY - y) / 90f * range);
                    svc.applyParams();
                    invalidate();
                }
                if (pressedKey >= 0 && keyAt(x, y) != pressedKey && windDir == 0) { pressedKey = -1; invalidate(); }
                return true;
            case MotionEvent.ACTION_UP:
                if (pressedKey >= 0) {
                    int k = pressedKey;
                    boolean wasWinding = windDir != 0;
                    pressedKey = -1;
                    windDir = 0;
                    if (!wasWinding) keyAction(k, svc);
                    invalidate();
                    return true;
                }
                if (dragKnob >= 0) { dragKnob = -1; invalidate(); return true; }
                tapAt(x, y, svc);
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressedKey = -1; windDir = 0; dragKnob = -1;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }

    private int keyAt(float x, float y) {
        if (y < KEY_Y - 4 || y > KEY_Y + 62) return -1;
        for (int k = 0; k < 6; k++) {
            float kx = 13 + k * 49.5f;
            if (x >= kx - 2 && x <= kx + 48) return k;
        }
        return -1;
    }

    private int knobAt(float x, float y) {
        if (y < KNOB_Y || y > KNOB_Y + 64) return -1;
        for (int i = 0; i < 6; i++) {
            float cx = 32 + i * 51.2f;
            if (Math.abs(x - cx) < 25) return i;
        }
        return -1;
    }

    private void tapAt(float x, float y, PlayerService svc) {
        if (svc == null) return;
        if (x > BAY_X && x < BAY_X + BAY_W && y > BAY_Y && y < BAY_Y + BAY_H) { eject(svc); return; }
        if (x > 258 && y < 34) {
            svc.params.enabled = !svc.params.enabled;
            svc.applyParams();
            invalidate();
            return;
        }
        if (y > SW_Y && y < SW_Y + 44) {
            for (int i = 0; i < 3; i++) {
                if (x >= SW_X[i] && x <= SW_X[i] + SW_W[i]) {
                    int v = (int) Math.max(0, Math.min(2, (x - SW_X[i]) / SW_W[i] * 3));
                    if (i == 0) { svc.params.tape = v; bodyKey = ""; }
                    else if (i == 1) svc.params.nr = v;
                    else svc.params.deck = v == 0 ? TapeProcessor.DECK_PORTABLE : v == 1 ? TapeProcessor.DECK_CONSUMER : TapeProcessor.DECK_HIFI;
                    svc.applyParams();
                    performHapticFeedback(0);
                    invalidate();
                    return;
                }
            }
        }
    }

    /** EJECT: stop the transport, swing the door open, then show the rack. */
    private void eject(PlayerService svc) {
        if (ejecting) return;
        boolean wasEngaged = headPos > 0.5f;
        if (svc != null && svc.engine.isPlaying()) svc.pause();
        paused = false;
        if (wasEngaged) sound(DeckSounds.RELEASE);
        sound(DeckSounds.DOOR);
        ejecting = true;
        doorTarget = 1f;
        invalidate();
    }

    private void keyAction(int k, PlayerService svc) {
        if (k == K_EJECT) { eject(svc); return; }
        if (svc == null) return;
        boolean engaged = headPos > 0.5f;
        switch (k) {
            case K_PLAY:
                paused = false;
                if (svc.current() == null) { eject(svc); break; }
                if (!engaged) sound(DeckSounds.ENGAGE); else sound(DeckSounds.KEY);
                svc.play();
                break;
            case K_PAUSE:
                if (svc.current() == null) break;
                sound(DeckSounds.KEY);
                if (paused) { paused = false; svc.play(); }
                else { paused = true; svc.pause(); }
                break;
            case K_STOP:
                if (engaged) sound(DeckSounds.RELEASE); else sound(DeckSounds.KEY);
                paused = false;
                svc.stop();
                break;
            case K_FF: sound(DeckSounds.KEY); svc.next(); break;
            case K_REW: sound(DeckSounds.KEY); svc.prev(); break;
        }
        invalidate();
    }
}

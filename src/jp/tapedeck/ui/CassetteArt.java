package jp.tapedeck.ui;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

/**
 * Draws a compact cassette (290 x 184 units) in one of three formulations:
 * Type I NORMAL (beige ferric), Type II HIGH (black chrome), Type IV METAL
 * (clear shell, black-and-gold label). Reels are drawn separately so they can spin.
 */
public final class CassetteArt {
    // Real compact cassette: 100.4 x 63.8 mm (W/H = 1.574), hubs 42.5 mm apart.
    public static final float W = 290, H = 184.3f;
    public static final float HUB_LX = 83.6f, HUB_RX = 206.4f, HUB_Y = 78f;
    /** Visible drive ring inside the hub hole (about 9 mm). */
    public static final float HUB_R = 13f;
    /** Tape is wound on a 22 mm hub ... */
    public static final float CORE_R = 31f;
    /** ... and a full C-60 pack reaches about 21.5 mm radius. */
    public static final float PACK_MAX = 62f;

    /** Top of the raised lower section, and the openings the deck mechanism uses. */
    public static final float TRAP_Y = 148f;
    /** Through-holes in the front face: round capstan holes outside, small locating holes inside. */
    public static final float CAP_HOLE_LX = 77.5f, CAP_HOLE_RX = 212.5f, LOC_LX = 104f, LOC_RX = 186f, HOLE_Y = 173f;
    /** This deck has one capstan, in the right-hand hole (no auto-reverse). */
    public static final float CAPSTAN_X = CAP_HOLE_RX, CAPSTAN_Y = HOLE_Y;
    /** Tape line along the bottom wall (hidden behind the face); erase head position. */
    public static final float TAPE_Y = 181.6f, ERASE_X = 114f;

    static final class Style {
        int shell, shellEdge, label, labelText, band1, band2, tape, hub, hubTeeth, window;
        boolean clear;
        String position, typeName, formula;
    }

    static final Style[] STYLES = new Style[3];
    static {
        Style n = new Style();
        n.shell = 0xffd8d0bf; n.shellEdge = 0xffa89f8c; n.label = 0xfff4ebd3; n.labelText = 0xff3b2a1a;
        n.band1 = 0xffe3772d; n.band2 = 0xffc23a2b; n.tape = 0xff6b3f22; n.hub = 0xfff7f4ee; n.hubTeeth = 0xff8a8070;
        n.window = 0x99251a12; n.position = "NORMAL POSITION"; n.typeName = "TYPE I"; n.formula = "FERRIC  IEC I";
        STYLES[0] = n;
        Style h = new Style();
        h.shell = 0xff1c1c20; h.shellEdge = 0xff3a3a42; h.label = 0xffcfd6dd; h.labelText = 0xff14213d;
        h.band1 = 0xff1f4e9c; h.band2 = 0xff6fa8dc; h.tape = 0xff2f2622; h.hub = 0xffeeeeee; h.hubTeeth = 0xff333333;
        h.window = 0xaa101014; h.position = "HIGH POSITION"; h.typeName = "TYPE II"; h.formula = "CrO₂  IEC II";
        STYLES[1] = h;
        Style m = new Style();
        m.shell = 0x8c9aa8b4; m.shellEdge = 0xffc9a54a; m.label = 0xff121212; m.labelText = 0xffd9b85c;
        m.band1 = 0xffc9a54a; m.band2 = 0xff7a6a3a; m.tape = 0xff19191b; m.hub = 0xffd9b85c; m.hubTeeth = 0xff4a3c18;
        m.window = 0x66000000; m.clear = true; m.position = "METAL POSITION"; m.typeName = "TYPE IV"; m.formula = "PURE METAL  IEC IV";
        STYLES[2] = m;
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final PorterDuffXfermode clear = new PorterDuffXfermode(PorterDuff.Mode.CLEAR);

    public int tapeColor(int type) { return STYLES[type].tape; }
    private final RectF r = new RectF();
    private final Typeface hand = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC);
    private final Typeface sans = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD);

    /** Body, label and window (everything that does not move). */
    public void drawBody(Canvas c, int type, String title, String artist, float packL, float packR) {
        Style s = STYLES[type];
        // drop shadow
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x66000000);
        r.set(3, 5, W + 3, H + 5);
        c.drawRoundRect(r, 8, 8, p);
        // shell
        r.set(0, 0, W, H);
        if (s.clear) {
            p.setShader(new LinearGradient(0, 0, W, H, new int[]{0xb0c9d4dd, 0x7088949e, 0xb0aab6c0}, null, Shader.TileMode.CLAMP));
        } else {
            p.setShader(new LinearGradient(0, 0, 0, H, lighten(s.shell, 0.12f), darken(s.shell, 0.12f), Shader.TileMode.CLAMP));
        }
        c.drawRoundRect(r, 9, 9, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(s.clear ? 2.2f : 1.4f);
        p.setColor(s.shellEdge);
        r.inset(1, 1);
        c.drawRoundRect(r, 8, 8, p);
        p.setStyle(Paint.Style.FILL);

        if (s.clear) drawClearInternals(c, s);

        // detection notches on the top edge: Type II and IV have extra holes
        p.setColor(0xff0c0c0c);
        if (type >= 1) { c.drawRect(102, 0, 109, 5, p); c.drawRect(181, 0, 188, 5, p); }
        if (type == 2) { c.drawRect(132, 0, 139, 5, p); c.drawRect(151, 0, 158, 5, p); }
        // write-protect tabs
        c.drawRect(14, 0, 24, 4, p);
        c.drawRect(W - 24, 0, W - 14, 4, p);

        // label
        r.set(13, 10, W - 13, 122);
        p.setColor(s.label);
        if (type == 1) p.setShader(new LinearGradient(0, 10, 0, 122, 0xffe9eef2, 0xffa9b2bb, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, 5, 5, p);
        p.setShader(null);
        drawLabelDesign(c, type, s);

        // writing area + title
        t.setTypeface(hand);
        t.setColor(type == 2 ? 0xfff3e6c0 : 0xff1d2a6b);
        t.setTextSize(15);
        t.setTextAlign(Paint.Align.LEFT);
        String tt = ellipsize(title == null ? "" : title, 218, t);
        c.drawText(tt, 36, 33, t);
        t.setTextSize(11);
        t.setTypeface(Typeface.create(Typeface.SERIF, Typeface.ITALIC));
        c.drawText(ellipsize(artist == null ? "" : artist, 218, t), 36, 47, t);
        // side letter
        t.setTypeface(sans);
        t.setTextSize(18);
        t.setColor(s.labelText);
        c.drawText("A", 19, 36, t);

        // window
        r.set(52, 58, W - 52, 98);
        p.setColor(0xff0d0d0d);
        c.drawRoundRect(r, 6, 6, p);
        c.save();
        c.clipRect(r);
        // tape packs seen through the window
        drawPack(c, HUB_LX, packL, s);
        drawPack(c, HUB_RX, packR, s);
        p.setColor(s.window);
        c.drawRect(r, p);
        // glass reflection
        p.setShader(new LinearGradient(52, 58, 120, 98, 0x55ffffff, 0x00ffffff, Shader.TileMode.CLAMP));
        c.drawRect(r, p);
        p.setShader(null);
        c.restore();
        // window scale ticks
        p.setColor(s.labelText);
        p.setStrokeWidth(1);
        for (int i = 0; i <= 10; i++) {
            float x = 112 + i * 6.6f;
            c.drawLine(x, 98, x, i % 5 == 0 ? 103 : 101, p);
        }
        // hub holes
        p.setColor(0xff070707);
        c.drawCircle(HUB_LX, HUB_Y, HUB_R + 4f, p);
        c.drawCircle(HUB_RX, HUB_Y, HUB_R + 4f, p);

        // bottom (head opening) trapezoid
        path.reset();
        path.moveTo(44, H); path.lineTo(56, TRAP_Y); path.lineTo(W - 56, TRAP_Y); path.lineTo(W - 44, H); path.close();
        p.setColor(s.clear ? 0x8099a6b2 : darken(s.shell, 0.18f));
        c.drawPath(path, p);
        p.setStyle(Paint.Style.STROKE);
        p.setColor(s.clear ? s.shellEdge : darken(s.shell, 0.35f));
        p.setStrokeWidth(1.2f);
        c.drawPath(path, p);
        p.setStyle(Paint.Style.FILL);
        // the front face is solid: only the two round capstan holes and the two small
        // rectangular locating holes go through it (cut out, so the deck shows behind them).
        // The head and pinch-roller openings are in the bottom wall and can't be seen from here.
        p.setXfermode(clear);
        c.drawCircle(CAP_HOLE_LX, HOLE_Y, 5f, p);
        c.drawCircle(CAP_HOLE_RX, HOLE_Y, 5f, p);
        r.set(LOC_LX - 3f, HOLE_Y - 4.6f, LOC_LX + 3f, HOLE_Y + 4.6f);
        c.drawRoundRect(r, 1, 1, p);
        r.set(LOC_RX - 3f, HOLE_Y - 4.6f, LOC_RX + 3f, HOLE_Y + 4.6f);
        c.drawRoundRect(r, 1, 1, p);
        p.setXfermode(null);
        // moulded rims: shade at the top edge of each hole, light at the bottom
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.1f);
        int shade = s.clear ? 0x80000000 : darken(s.shell, 0.5f), lite = s.clear ? 0x70ffffff : lighten(s.shell, 0.25f);
        for (float hx : new float[]{CAP_HOLE_LX, CAP_HOLE_RX}) {
            r.set(hx - 5f, HOLE_Y - 5f, hx + 5f, HOLE_Y + 5f);
            p.setColor(shade); c.drawArc(r, 180, 180, false, p);
            p.setColor(lite); c.drawArc(r, 0, 180, false, p);
        }
        for (float hx : new float[]{LOC_LX, LOC_RX}) {
            p.setColor(shade); c.drawLine(hx - 3f, HOLE_Y - 4.6f, hx + 3f, HOLE_Y - 4.6f, p);
            p.setColor(lite); c.drawLine(hx - 3f, HOLE_Y + 4.6f, hx + 3f, HOLE_Y + 4.6f, p);
        }
        p.setStyle(Paint.Style.FILL);
        // tape guide rollers inside the shell, either side of the pinch windows
        if (s.clear) {   // only a clear shell lets you see them
            p.setColor(0xffd8dde2);
            c.drawCircle(CAP_HOLE_LX - 12, TAPE_Y - 3.2f, 2.6f, p);
            c.drawCircle(CAP_HOLE_RX + 12, TAPE_Y - 3.2f, 2.6f, p);
        }
        // screws
        drawScrew(c, 9, 9); drawScrew(c, W - 9, 9); drawScrew(c, 9, H - 9); drawScrew(c, W - 9, H - 9);
        drawScrew(c, W / 2, TRAP_Y + 8);
    }

    private void drawClearInternals(Canvas c, Style s) {
        // metal shells show their internal ribs and the gold frame
        p.setColor(0x33ffffff);
        p.setStrokeWidth(1);
        for (int i = 0; i < 6; i++) c.drawLine(20 + i * 50, 122, 30 + i * 50, 180, p);
        p.setStyle(Paint.Style.STROKE);
        p.setColor(0xaac9a54a);
        p.setStrokeWidth(2.5f);
        r.set(6, 6, W - 6, H - 6);
        c.drawRoundRect(r, 7, 7, p);
        p.setStyle(Paint.Style.FILL);
    }

    private void drawLabelDesign(Canvas c, int type, Style s) {
        // writing lines
        p.setColor(type == 2 ? 0x55d9b85c : 0x553b2a1a);
        p.setStrokeWidth(0.8f);
        c.drawLine(34, 36, W - 30, 36, p);
        c.drawLine(34, 50, W - 30, 50, p);
        // formulation band under the window
        float y = 104;
        if (type == 0) {
            p.setColor(s.band1); c.drawRect(13, y, W - 13, y + 5, p);
            p.setColor(s.band2); c.drawRect(13, y + 5, W - 13, y + 9, p);
            p.setColor(0xfff0c419); c.drawRect(13, y + 9, W - 13, y + 11, p);
        } else if (type == 1) {
            p.setColor(s.band1); c.drawRect(13, y, W - 13, y + 7, p);
            p.setColor(s.band2); c.drawRect(13, y + 7, W - 13, y + 10, p);
        } else {
            p.setColor(s.band1); c.drawRect(13, y + 1, W - 13, y + 3, p);
            c.drawRect(13, y + 7, W - 13, y + 9, p);
            // gold side bars
            c.drawRect(13, 14, 17, 100, p);
            c.drawRect(W - 17, 14, W - 13, 100, p);
        }
        t.setTypeface(sans);
        t.setTextSize(7.5f);
        t.setTextAlign(Paint.Align.LEFT);
        t.setColor(type == 1 ? 0xffffffff : s.labelText);
        if (type == 0) t.setColor(0xffffffff);
        c.drawText(s.position, 20, y + 8.2f, t);
        t.setTextAlign(Paint.Align.RIGHT);
        c.drawText(s.typeName + "   " + s.formula, W - 20, y + 8.2f, t);
        // big "C-60"-style mark on the right of the window
        t.setTextAlign(Paint.Align.CENTER);
        t.setTextSize(13);
        t.setColor(s.labelText);
        t.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC));
        c.drawText(type == 0 ? "C-60" : type == 1 ? "C-90" : "C-46", W - 33, 82, t);
        t.setTextSize(8);
        c.drawText(type == 0 ? "LN" : type == 1 ? "CrO₂" : "METAL", 33, 82, t);
        t.setTextAlign(Paint.Align.LEFT);
    }

    private void drawPack(Canvas c, float cx, float radius, Style s) {
        if (radius < CORE_R) radius = CORE_R;
        // tape wound on the hub: core first, then the pack
        p.setShader(new RadialGradient(cx, HUB_Y, radius, new int[]{darken(s.tape, 0.2f), s.tape, lighten(s.tape, 0.08f)},
                new float[]{0.3f, 0.85f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, HUB_Y, radius, p);
        p.setShader(null);
        // pack edge highlight, then the plastic hub the tape is wound on
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(0.8f);
        p.setColor(lighten(s.tape, 0.25f));
        c.drawCircle(cx, HUB_Y, radius - 0.4f, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(darken(s.hub, 0.08f));
        c.drawCircle(cx, HUB_Y, CORE_R, p);
        p.setColor(darken(s.hub, 0.22f));
        c.drawCircle(cx, HUB_Y, CORE_R - 2.5f, p);
        p.setColor(darken(s.hub, 0.05f));
        c.drawCircle(cx, HUB_Y, CORE_R - 4f, p);
    }

    private void drawScrew(Canvas c, float x, float y) {
        p.setShader(new RadialGradient(x - 1, y - 1, 4, 0xffe8e8e8, 0xff6d6d6d, Shader.TileMode.CLAMP));
        c.drawCircle(x, y, 3.2f, p);
        p.setShader(null);
        p.setColor(0xff3a3a3a);
        p.setStrokeWidth(0.9f);
        c.drawLine(x - 2.2f, y, x + 2.2f, y, p);
        c.drawLine(x, y - 2.2f, x, y + 2.2f, p);
    }

    /** Toothed hub at (cx, HUB_Y) rotated by angle (degrees). */
    public void drawHub(Canvas c, int type, float cx, float angle) {
        Style s = STYLES[type];
        c.save();
        c.rotate(angle, cx, HUB_Y);
        p.setColor(s.hub);
        c.drawCircle(cx, HUB_Y, HUB_R, p);
        p.setColor(0xff070707);
        c.drawCircle(cx, HUB_Y, HUB_R - 3.6f, p);
        // six drive teeth
        p.setColor(s.hub);
        for (int i = 0; i < 6; i++) {
            c.save();
            c.rotate(i * 60, cx, HUB_Y);
            c.drawRect(cx - 1.4f, HUB_Y - HUB_R + 2.5f, cx + 1.4f, HUB_Y - HUB_R + 6.5f, p);
            c.restore();
        }
        p.setColor(s.hubTeeth);
        c.drawCircle(cx, HUB_Y + HUB_R - 2, 0.9f, p);
        c.restore();
    }

    static String ellipsize(String s, float max, Paint paint) {
        if (paint.measureText(s) <= max) return s;
        int n = paint.breakText(s, true, max - paint.measureText("…"), null);
        return s.substring(0, Math.max(0, n)) + "…";
    }

    static int darken(int c, float f) {
        return Color.argb(Color.alpha(c), (int) (Color.red(c) * (1 - f)), (int) (Color.green(c) * (1 - f)), (int) (Color.blue(c) * (1 - f)));
    }

    static int lighten(int c, float f) {
        return Color.argb(Color.alpha(c), (int) (Color.red(c) + (255 - Color.red(c)) * f),
                (int) (Color.green(c) + (255 - Color.green(c)) * f), (int) (Color.blue(c) + (255 - Color.blue(c)) * f));
    }
}

package jp.tapedeck.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.OverScroller;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import jp.tapedeck.Track;

/** A wooden rack of cassette cases seen from the spine side. */
public final class RackView extends View {
    public interface Host {
        void onPick(List<Track> list, int index);
        void onTab(int tab);
        void onBack();
        String playingId();
    }

    public static final int TAB_MUSIC = 0, TAB_VIDEO = 1, TAB_YOUTUBE = 2;
    static final String[] TABS = {"MUSIC", "VIDEO", "YouTube"};
    static final float GW = 320, TAB_H = 40, SPINE_H = 52, GAP = 4, PER_SHELF = 6, SHELF_H = 12;

    private final Host host;
    private float s = 1;
    private int tab = TAB_MUSIC;
    private List<Track> items = new ArrayList<Track>();
    private String header = "", empty = "";
    private boolean busy;
    private float listTop = TAB_H + 6;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Typeface sansB = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD);
    private final Typeface hand = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC);
    private final Typeface mono = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
    private Bitmap wood;
    private final ArtLoader art;
    private final Rect src = new Rect();

    private final OverScroller scroller;
    private VelocityTracker vt;
    private float scrollY, downY, downX, lastY;
    private boolean dragging;
    private final int slop, minFling, maxFling;

    // J-card colour schemes: background, stripe, accent, text
    static final int[][] PALETTE = {
        {0xfff4ead2, 0xffe3772d, 0xffc23a2b, 0xff3b2a1a},
        {0xff1c1c20, 0xff1f4e9c, 0xff6fa8dc, 0xffeeeeee},
        {0xffcfd6dd, 0xffc62828, 0xff263238, 0xff1b1b1b},
        {0xff121212, 0xffc9a54a, 0xff7a6a3a, 0xffd9b85c},
        {0xfff7f7f2, 0xff2e7d32, 0xffa5d6a7, 0xff1b3a1d},
        {0xff1a237e, 0xfffbc02d, 0xffffffff, 0xffffffff},
        {0xffb71c1c, 0xffffffff, 0xff212121, 0xffffffff},
        {0xff00695c, 0xfff1e3c4, 0xffe0a96d, 0xfff1e3c4},
        {0xffe9e3f5, 0xff6a1b9a, 0xffff8f00, 0xff2d1240},
    };

    public RackView(Context c, Host host) {
        super(c);
        this.host = host;
        scroller = new OverScroller(c);
        ViewConfiguration vc = ViewConfiguration.get(c);
        slop = vc.getScaledTouchSlop();
        minFling = vc.getScaledMinimumFlingVelocity();
        maxFling = vc.getScaledMaximumFlingVelocity();
        art = new ArtLoader(c, new ArtLoader.Listener() { public void onArt() { invalidate(); } });
        p.setFilterBitmap(true);
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        art.release();
    }

    public void setTab(int t) { tab = t; scrollY = 0; invalidate(); }
    public int tab() { return tab; }
    public void setListTop(float gridUnits) { listTop = gridUnits; invalidate(); }
    public float scale() { return s; }

    public void setItems(List<Track> list, String header, String empty) {
        items = list == null ? new ArrayList<Track>() : list;
        this.header = header == null ? "" : header;
        this.empty = empty == null ? "" : empty;
        busy = false;
        scrollY = 0;
        scroller.forceFinished(true);
        invalidate();
    }

    public void setBusy(boolean b) { busy = b; invalidate(); }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        s = w / GW;
        wood = null;
    }

    private float contentHeight() {
        int n = items.size();
        int shelves = (int) Math.ceil(n / PER_SHELF);
        return (header.length() > 0 ? 18 : 0) + n * (SPINE_H + GAP) + shelves * SHELF_H + 20;
    }

    private float maxScroll() {
        return Math.max(0, contentHeight() - (getHeight() / s - listTop));
    }

    @Override protected void onDraw(Canvas c) {
        if (scroller.computeScrollOffset()) {
            scrollY = scroller.getCurrY();
            postInvalidateDelayed(16);
        }
        if (wood == null) wood = buildWood();
        c.drawBitmap(wood, 0, 0, null);
        c.save();
        c.scale(s, s);
        float viewH = getHeight() / s;

        // ---- list
        c.save();
        c.clipRect(0, listTop, GW, viewH);
        float y = listTop + 6 - scrollY;
        if (header.length() > 0) {
            tp.setTypeface(sansB);
            tp.setTextSize(10);
            tp.setColor(0xfff3e0c0);
            tp.setTextAlign(Paint.Align.LEFT);
            tp.setShadowLayer(1.5f, 0, 1, 0xff000000);
            c.drawText(CassetteArt.ellipsize(header, GW - 32, tp), 16, y + 11, tp);
            tp.clearShadowLayer();
            y += 18;
        }
        String playing = host.playingId();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0 && i % (int) PER_SHELF == 0) { drawShelf(c, y); y += SHELF_H; }
            if (y + SPINE_H >= listTop - 2 && y <= viewH) drawSpine(c, items.get(i), y, playing != null && playing.equals(items.get(i).id));
            y += SPINE_H + GAP;
        }
        if (!items.isEmpty()) drawShelf(c, y);
        c.restore();
        if (busy || (items.isEmpty() && empty.length() > 0)) {
            tp.setTypeface(mono);
            tp.setTextSize(10);
            tp.setColor(0xfff3e0c0);
            tp.setTextAlign(Paint.Align.CENTER);
            c.drawText(busy ? "SEARCHING THE RACK..." : empty, GW / 2, listTop + 80, tp);
        }

        // ---- tab bar
        p.setShader(new LinearGradient(0, 0, 0, TAB_H, 0xff3a2414, 0xff21140b, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, GW, TAB_H, p);
        p.setShader(null);
        r.set(6, 8, 44, 32);
        p.setColor(0xffd5d7da);
        c.drawRoundRect(r, 4, 4, p);
        tp.setTypeface(sansB);
        tp.setTextSize(8);
        tp.setColor(0xff26282c);
        tp.setTextAlign(Paint.Align.CENTER);
        c.drawText("◀ DECK", 25, 23, tp);
        for (int i = 0; i < 3; i++) {
            float x = 52 + i * 88;
            r.set(x, 8, x + 82, 32);
            boolean on = i == tab;
            p.setColor(on ? 0xfff3e0c0 : 0xff5a3a22);
            c.drawRoundRect(r, 4, 4, p);
            tp.setColor(on ? 0xff2a1a0e : 0xfff3e0c0);
            tp.setTextSize(9.5f);
            c.drawText(TABS[i], x + 41, 24, tp);
        }
        p.setColor(0xff120b06);
        c.drawRect(0, TAB_H - 2, GW, TAB_H, p);
        c.restore();
    }

    private Bitmap buildWood() {
        int w = Math.max(1, getWidth()), h = Math.max(1, getHeight());
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(b);
        p.setShader(new LinearGradient(0, 0, w, 0, new int[]{0xff4a2c17, 0xff5e3a1f, 0xff4f2f18, 0xff63401f}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        Random rnd = new Random(3);
        for (int i = 0; i < w; i += 2) {
            p.setColor(rnd.nextBoolean() ? 0x14000000 : 0x0cffd9a0);
            p.setStrokeWidth(1 + rnd.nextInt(2));
            float wob = rnd.nextFloat() * 6;
            c.drawLine(i + wob, 0, i, h, p);
        }
        // rack sides
        p.setColor(0x55000000);
        c.drawRect(0, 0, 8 * s, h, p);
        c.drawRect(w - 8 * s, 0, w, h, p);
        return b;
    }

    private void drawShelf(Canvas c, float y) {
        p.setShader(new LinearGradient(0, y, 0, y + SHELF_H, 0xff8a5a32, 0xff3a2212, Shader.TileMode.CLAMP));
        c.drawRect(4, y + 1, GW - 4, y + SHELF_H - 2, p);
        p.setShader(null);
        p.setColor(0x66000000);
        c.drawRect(4, y + SHELF_H - 2, GW - 4, y + SHELF_H, p);
    }

    private void drawSpine(Canvas c, Track t, float y, boolean playing) {
        int seed = t.seed();
        int[] pal = PALETTE[seed % PALETTE.length];
        float x0 = 12, x1 = GW - 12, h = SPINE_H;
        // clear plastic case
        r.set(x0, y, x1, y + h);
        p.setColor(0x66dfe6ea);
        c.drawRoundRect(r, 3, 3, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(playing ? 2f : 0.8f);
        p.setColor(playing ? 0xffffb74d : 0xaaffffff);
        c.drawRoundRect(r, 3, 3, p);
        p.setStyle(Paint.Style.FILL);

        // cover picture (or a printed placeholder in the J-card colours)
        float ps = h - 8, px0 = x0 + 4, py0 = y + 4;
        r.set(px0, py0, px0 + ps, py0 + ps);
        Bitmap b = art.get(t);
        if (b != null) {
            src.set(0, 0, b.getWidth(), b.getHeight());
            c.drawBitmap(b, src, r, p);
        } else {
            p.setColor(pal[0]);
            c.drawRect(r, p);
            p.setColor(pal[1]);
            c.drawRect(px0, py0 + ps * 0.62f, px0 + ps, py0 + ps * 0.74f, p);
            p.setColor(pal[2]);
            c.drawRect(px0, py0 + ps * 0.74f, px0 + ps, py0 + ps * 0.80f, p);
            tp.setTypeface(sansB);
            tp.setTextAlign(Paint.Align.CENTER);
            tp.setTextSize(9);
            tp.setColor(pal[3]);
            String badge = t.kind == Track.YOUTUBE ? "YT" : t.video ? "VIDEO" : new String[]{"C-46", "C-60", "C-90"}[seed % 3];
            c.drawText(badge, px0 + ps / 2, py0 + ps * 0.45f, tp);
        }
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(0.6f);
        p.setColor(0x55000000);
        c.drawRect(r, p);
        p.setStyle(Paint.Style.FILL);

        // J-card insert: plain light label so the writing reads well
        float lx0 = px0 + ps + 4, lx1 = x1 - 4;
        r.set(lx0, y + 4, lx1, y + h - 4);
        p.setColor(0xfff7f1e3);
        c.drawRect(r, p);
        // the tape's own colour as a stripe along the right edge
        p.setColor(pal[1]);
        c.drawRect(lx1 - 7, y + 4, lx1, y + h - 4, p);
        p.setColor(pal[2]);
        c.drawRect(lx1 - 9, y + 4, lx1 - 7, y + h - 4, p);
        // ruled writing line
        p.setColor(0x30a05030);
        c.drawRect(lx0 + 6, y + 27.5f, lx1 - 14, y + 28, p);

        float tx = lx0 + 7, maxW = lx1 - 16 - tx;
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setTypeface(sansB);
        tp.setTextSize(13);
        tp.setColor(0xff1d1914);
        float titleW = playing ? maxW - 40 : maxW;
        c.drawText(CassetteArt.ellipsize(t.title, titleW, tp), tx, y + 22, tp);
        tp.setTypeface(Typeface.DEFAULT);
        tp.setTextSize(10);
        tp.setColor(0xff5b5046);
        String sub = t.artist;
        String dur = t.durationMs > 0 ? fmt(t.durationMs) : "";
        float durW = dur.length() > 0 ? tp.measureText(dur) + 8 : 0;
        c.drawText(CassetteArt.ellipsize(sub, maxW - durW, tp), tx, y + 41, tp);
        if (dur.length() > 0) {
            tp.setTextAlign(Paint.Align.RIGHT);
            tp.setTypeface(mono);
            tp.setTextSize(9.5f);
            tp.setColor(0xff7a6c5e);
            c.drawText(dur, lx1 - 14, y + 41, tp);
        }
        if (playing) {
            tp.setTypeface(sansB);
            tp.setTextSize(8);
            tp.setTextAlign(Paint.Align.RIGHT);
            tp.setColor(0xffd86a10);
            c.drawText("\u25b6 DECK", lx1 - 14, y + 13, tp);
        }
        tp.setTextAlign(Paint.Align.LEFT);
    }

    static String fmt(long ms) {
        long sec = ms / 1000;
        return String.format("%d:%02d", sec / 60, sec % 60);
    }

    // ------------------------------------------------------------------ touch

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX() / s, y = e.getY() / s;
        if (vt == null) vt = VelocityTracker.obtain();
        vt.addMovement(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                scroller.forceFinished(true);
                downX = x; downY = y; lastY = y;
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!dragging && Math.abs(y - downY) * s > slop && downY > TAB_H) dragging = true;
                if (dragging) {
                    scrollY = Math.max(0, Math.min(maxScroll(), scrollY + (lastY - y)));
                    lastY = y;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    vt.computeCurrentVelocity(1000, maxFling);
                    float v = -vt.getYVelocity() / s;
                    if (Math.abs(v * s) > minFling) {
                        scroller.fling(0, (int) scrollY, 0, (int) v, 0, 0, 0, (int) maxScroll());
                        postInvalidateOnAnimation();
                    }
                } else {
                    tap(x, y);
                }
                vt.recycle();
                vt = null;
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (vt != null) { vt.recycle(); vt = null; }
                return true;
        }
        return super.onTouchEvent(e);
    }

    private void tap(float x, float y) {
        if (y < TAB_H) {
            if (x < 48) { host.onBack(); return; }
            int t = (int) ((x - 52) / 88);
            if (t >= 0 && t < 3) { host.onTab(t); }
            return;
        }
        if (y < listTop) return;
        float cy = listTop + 6 - scrollY + (header.length() > 0 ? 18 : 0);
        for (int i = 0; i < items.size(); i++) {
            if (i > 0 && i % (int) PER_SHELF == 0) cy += SHELF_H;
            if (y >= cy && y < cy + SPINE_H + GAP) {
                host.onPick(items, i);
                return;
            }
            cy += SPINE_H + GAP;
        }
    }
}

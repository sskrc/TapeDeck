package jp.tapedeck;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import jp.tapedeck.net.YouTube;
import jp.tapedeck.ui.DeckView;
import jp.tapedeck.ui.RackView;

public final class MainActivity extends Activity implements DeckView.Host, RackView.Host, PlayerService.UiListener {
    private PlayerService svc;
    private DeckView deck;
    private RackView rack;
    private FrameLayout rackFrame;
    private LinearLayout searchBar;
    private EditText query;
    private TextView modeBtn;
    private boolean searchVideos;
    private final Handler h = new Handler();
    private Intent pendingView;
    private List<Track> ytResults;
    private String ytQuery = "";
    private int searchSeq;
    private LinearLayout suggestBox;
    private int suggestSeq;
    private boolean settingText;
    private final Runnable suggestRun = new Runnable() { public void run() { fetchSuggestions(); } };

    private final ServiceConnection conn = new ServiceConnection() {
        public void onServiceConnected(ComponentName n, IBinder b) {
            svc = ((PlayerService.LocalBinder) b).service();
            svc.setUi(MainActivity.this);
            deck.setTrack(svc.current());
            if (pendingView != null) { handleView(pendingView); pendingView = null; }
            deck.invalidate();
        }
        public void onServiceDisconnected(ComponentName n) { svc = null; }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff202124);
        deck = new DeckView(this, this);
        root.addView(deck, new FrameLayout.LayoutParams(-1, -1));

        rackFrame = new FrameLayout(this);
        rack = new RackView(this, this);
        rackFrame.addView(rack, new FrameLayout.LayoutParams(-1, -1));
        searchBar = buildSearchBar();
        rackFrame.addView(searchBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        searchBar.setVisibility(View.GONE);
        suggestBox = new LinearLayout(this);
        suggestBox.setOrientation(LinearLayout.VERTICAL);
        suggestBox.setBackgroundDrawable(bg(0xf2140c06, 0xff8a5a32));
        suggestBox.setVisibility(View.GONE);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        slp.leftMargin = px(8); slp.rightMargin = px(8);
        rackFrame.addView(suggestBox, slp);
        rackFrame.setVisibility(View.GONE);
        root.addView(rackFrame, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        Compat.applyInsets(root);
        Compat.requestPermissions(this);

        startService(new Intent(this, PlayerService.class));
        bindService(new Intent(this, PlayerService.class), conn, Context.BIND_AUTO_CREATE);
        if (Intent.ACTION_VIEW.equals(getIntent().getAction())) pendingView = getIntent();
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (Intent.ACTION_VIEW.equals(i.getAction())) {
            if (svc != null) handleView(i); else pendingView = i;
        }
    }

    private void handleView(Intent i) {
        Uri u = i.getData();
        if (u == null) return;
        ArrayList<Track> one = new ArrayList<Track>();
        String host = u.getHost() == null ? "" : u.getHost();
        String vid = null;
        if (host.endsWith("youtube.com")) vid = u.getQueryParameter("v");
        else if (host.equals("youtu.be") && u.getPath() != null && u.getPath().length() > 1) vid = u.getPath().substring(1);
        if (vid != null && vid.length() == 11) one.add(new Track(Track.YOUTUBE, vid, "YouTube " + vid, "", 0, false));
        else one.add(Library.fromUri(this, u, i.getType()));
        svc.playQueue(one, 0);
        showDeck();
    }

    /** Android 6+ permission answer: reload the rack so the newly visible files appear. */
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (rackFrame.getVisibility() == View.VISIBLE) onTab(rack.tab());
    }

    @Override protected void onResume() {
        super.onResume();
        deck.setActive(true);
    }

    @Override protected void onPause() {
        deck.setActive(false);
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (svc != null) {
            svc.setUi(null);
            boolean playing = svc.engine.isPlaying();
            unbindService(conn);
            if (!playing) stopService(new Intent(this, PlayerService.class));
        } else {
            unbindService(conn);
        }
        super.onDestroy();
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK && suggestBox.getVisibility() == View.VISIBLE) {
            hideSuggestions();
            return true;
        }
        if (code == KeyEvent.KEYCODE_BACK && rackFrame.getVisibility() == View.VISIBLE) {
            showDeck();
            deck.closeDoor();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    // ------------------------------------------------------------------ search bar

    private int px(float dp) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics());
    }

    private GradientDrawable bg(int color, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(px(4));
        if (stroke != 0) g.setStroke(px(1), stroke);
        return g;
    }

    private LinearLayout buildSearchBar() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setBackgroundColor(0xff21140b);
        l.setPadding(px(8), px(5), px(8), px(6));
        query = new EditText(this);
        query.setSingleLine(true);
        query.setHint("テープを検索 (YouTube Music)");
        query.setHintTextColor(0xff8a7a62);
        query.setTextColor(0xfff3e0c0);
        query.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        query.setInputType(InputType.TYPE_CLASS_TEXT);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        query.setBackgroundDrawable(bg(0xff0f0a06, 0xff8a5a32));
        query.setPadding(px(8), px(6), px(8), px(6));
        query.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int id, KeyEvent ev) { search(); return true; }
        });
        query.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            public void onTextChanged(CharSequence c, int a, int b, int d) {}
            public void afterTextChanged(Editable e) {
                if (settingText) return;
                h.removeCallbacks(suggestRun);
                if (e.toString().trim().length() == 0) { hideSuggestions(); return; }
                h.postDelayed(suggestRun, 250);
            }
        });
        l.addView(query, new LinearLayout.LayoutParams(0, -2, 1));
        modeBtn = button("曲");
        modeBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                searchVideos = !searchVideos;
                modeBtn.setText(searchVideos ? "動画" : "曲");
                if (ytQuery.length() > 0) search();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(48), -2);
        lp.leftMargin = px(5);
        l.addView(modeBtn, lp);
        TextView go = button("検索");
        go.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { search(); } });
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(px(52), -2);
        lp2.leftMargin = px(5);
        l.addView(go, lp2);
        return l;
    }

    private TextView button(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setGravity(Gravity.CENTER);
        t.setTextColor(0xff2a1a0e);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        t.setPadding(0, px(7), 0, px(7));
        t.setBackgroundDrawable(bg(0xfff3e0c0, 0));
        t.setClickable(true);
        return t;
    }

    private void hideSuggestions() {
        suggestSeq++;
        h.removeCallbacks(suggestRun);
        suggestBox.removeAllViews();
        suggestBox.setVisibility(View.GONE);
    }

    private void fetchSuggestions() {
        final String in = query.getText().toString().trim();
        if (in.length() == 0 || searchBar.getVisibility() != View.VISIBLE) return;
        final int seq = ++suggestSeq;
        new Thread(new Runnable() {
            public void run() {
                List<String> r;
                try { r = YouTube.suggest(in); } catch (Exception e) { r = null; }
                final List<String> fr = r;
                h.post(new Runnable() {
                    public void run() {
                        if (seq != suggestSeq || !in.equals(query.getText().toString().trim())) return;
                        showSuggestions(fr);
                    }
                });
            }
        }, "yt-suggest").start();
    }

    private void showSuggestions(List<String> list) {
        suggestBox.removeAllViews();
        if (list == null || list.isEmpty() || searchBar.getVisibility() != View.VISIBLE) {
            suggestBox.setVisibility(View.GONE);
            return;
        }
        int n = Math.min(list.size(), 6);   // stays above the keyboard (adjustNothing)
        for (int i = 0; i < n; i++) {
            final String sgt = list.get(i);
            TextView t = new TextView(this);
            t.setText("\u00bb  " + sgt);
            t.setSingleLine(true);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            t.setTextColor(0xfff3e0c0);
            t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            t.setPadding(px(12), px(9), px(12), px(9));
            t.setClickable(true);
            t.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    settingText = true;
                    query.setText(sgt);
                    query.setSelection(sgt.length());
                    settingText = false;
                    search();
                }
            });
            suggestBox.addView(t, new LinearLayout.LayoutParams(-1, -2));
            if (i < n - 1) {
                View div = new View(this);
                div.setBackgroundColor(0x40f3e0c0);
                suggestBox.addView(div, new LinearLayout.LayoutParams(-1, 1));
            }
        }
        suggestBox.setVisibility(View.VISIBLE);
    }

    private void search() {
        final String q = query.getText().toString().trim();
        hideSuggestions();
        if (q.length() == 0) return;
        ytQuery = q;
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(query.getWindowToken(), 0);
        rack.setBusy(true);
        final boolean videos = searchVideos;
        final int seq = ++searchSeq;
        new Thread(new Runnable() {
            public void run() {
                List<Track> res = null;
                String err = null;
                try { res = YouTube.search(q, videos); } catch (Exception e) { err = e.getMessage(); }
                final List<Track> fr = res;
                final String fe = err;
                h.post(new Runnable() {
                    public void run() {
                        if (seq != searchSeq || rack.tab() != RackView.TAB_YOUTUBE) return;
                        ytResults = fr;
                        if (fr == null) rack.setItems(null, "", "SEARCH FAILED: " + fe);
                        else rack.setItems(fr, "「" + q + "」  " + fr.size() + " TAPES", "NO TAPES FOUND");
                    }
                });
            }
        }, "yt-search").start();
    }

    // ------------------------------------------------------------------ deck host

    public PlayerService service() { return svc; }

    public void openRack() {
        rackFrame.setVisibility(View.VISIBLE);
        onTab(rack.tab());
    }

    private void showDeck() {
        hideSuggestions();
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(query.getWindowToken(), 0);
        rackFrame.setVisibility(View.GONE);
        deck.invalidate();
    }

    // ------------------------------------------------------------------ rack host

    public void onPick(List<Track> list, int index) {
        if (svc == null) return;
        svc.playQueue(new ArrayList<Track>(list), index);
        deck.setPaused(false);
        showDeck();
    }

    public void onTab(final int t) {
        rack.setTab(t);
        boolean yt = t == RackView.TAB_YOUTUBE;
        searchBar.setVisibility(yt ? View.VISIBLE : View.GONE);
        if (!yt) hideSuggestions();
        if (yt) {
            searchBar.measure(View.MeasureSpec.makeMeasureSpec(getWindow().getDecorView().getWidth(), View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
            ((FrameLayout.LayoutParams) searchBar.getLayoutParams()).topMargin = (int) (40 * rack.scale());
            searchBar.requestLayout();
            ((FrameLayout.LayoutParams) suggestBox.getLayoutParams()).topMargin = (int) (40 * rack.scale()) + searchBar.getMeasuredHeight();
            suggestBox.requestLayout();
            rack.setListTop(40 + searchBar.getMeasuredHeight() / Math.max(0.1f, rack.scale()));
            if (ytResults != null) rack.setItems(ytResults, "「" + ytQuery + "」  " + ytResults.size() + " TAPES", "NO TAPES FOUND");
            else {
                List<Track> hist = Library.ytHistory(this);
                rack.setItems(hist, hist.isEmpty() ? "" : "RECENTLY PLAYED", "SEARCH YOUTUBE MUSIC ABOVE");
            }
            return;
        }
        rack.setListTop(46);
        rack.setBusy(true);
        new Thread(new Runnable() {
            public void run() {
                final List<Track> list = t == RackView.TAB_VIDEO ? Library.video(MainActivity.this) : Library.audio(MainActivity.this);
                h.post(new Runnable() {
                    public void run() {
                        if (rack.tab() != t) return;
                        rack.setItems(list, list.size() + (t == RackView.TAB_VIDEO ? " VIDEO TAPES (AUDIO ONLY)" : " TAPES"),
                                "NO TAPES ON THIS WALKMAN");
                    }
                });
            }
        }, "library").start();
    }

    public void onBack() { showDeck(); deck.closeDoor(); }

    public String playingId() {
        Track t = svc == null ? null : svc.current();
        return t == null ? null : t.id;
    }

    // ------------------------------------------------------------------ service ui

    public void onTrackChanged(Track t) { deck.setTrack(t); deck.setMessage(""); }
    public void onReady(Track t, boolean direct) { deck.setDirect(direct); deck.invalidate(); }
    public void onMessage(String msg) { deck.setMessage(msg); }
    public void onPlayStateChanged(boolean playing) { if (playing) deck.setPaused(false); deck.invalidate(); }
}

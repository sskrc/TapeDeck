package jp.tapedeck.net;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import jp.tapedeck.Track;

/**
 * The YouTube-playback part of vivi-music (GPL-3.0, github.com/vivizzz007/vivi-music),
 * ported to plain Java for Android 4.1: InnerTube search on YouTube Music (WEB_REMIX)
 * and stream resolution through the clients vivi-music uses that hand out direct
 * URLs (ANDROID_VR first, then its fallbacks). Only AAC formats are kept, because
 * Android 4.1 has no Opus decoder.
 */
public final class YouTube {
    private static final String TAG = "TapeYT";
    private static final String API = "https://music.youtube.com/youtubei/v1/";
    private static final String ORIGIN = "https://music.youtube.com";
    private static final String UA_WEB = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0";

    public static final String FILTER_SONG = "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D";
    public static final String FILTER_VIDEO = "EgWKAQIQAWoKEAkQChAFEAMQBA%3D%3D";

    private static String visitorData;
    /** Index of the client that last returned a playable stream; tried first next time. */
    private static volatile int preferred = 0;

    /** Client definition, mirroring vivi-music's YouTubeClient. */
    static final class Client {
        final String name, version, id, ua;
        final String osName, osVersion, make, model, sdk;
        final boolean uaInContext;
        Client(String name, String version, String id, String ua, String osName, String osVersion,
               String make, String model, String sdk, boolean uaInContext) {
            this.name = name; this.version = version; this.id = id; this.ua = ua;
            this.osName = osName; this.osVersion = osVersion; this.make = make; this.model = model; this.sdk = sdk;
            this.uaInContext = uaInContext;
        }
    }

    static final Client WEB_REMIX = new Client("WEB_REMIX", "1.20261115.14.00", "67", UA_WEB,
            null, null, null, null, null, false);

    // vivi-music YTPlayerUtils: MAIN_CLIENT = ANDROID_VR_1_43_32, then STREAM_FALLBACK_CLIENTS
    // (only the ones that do not need a PoToken or JS signature deciphering).
    static final Client[] PLAYER_CLIENTS = {
        new Client("ANDROID_VR", "1.43.32", "28",
            "com.google.android.apps.youtube.vr.oculus/1.43.32 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/107.0.5284.2)",
            "Android", "12", "Oculus", "Quest 3", "32", false),
        new Client("IOS", "21.03.1", "5",
            "com.google.ios.youtube/21.03.1 (iPhone16,2; U; CPU iOS 18_2 like Mac OS X;)",
            null, "18.2.22C152", null, null, null, false),
        new Client("VISIONOS", "0.1", "101",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15",
            "visionOS", "1.3.21O771", "Apple", "RealityDevice14,1", null, false),
        new Client("ANDROID_VR", "1.61.48", "28",
            "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
            "Android", "12", "Oculus", "Quest 3", "32", false),
        new Client("ANDROID_VR", "1.61.48", "28",
            "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12; en_US; Oculus Quest 3; Build/SQ3A.220605.009.A1; Cronet/132.0.6808.3)",
            null, null, null, null, null, true),
    };

    /** A resolved playable stream. */
    public static final class Stream {
        public final String url, userAgent, mime;
        public final long contentLength;
        public final int itag;
        public final long durationMs;
        Stream(String url, String ua, String mime, long len, int itag, long durationMs) {
            this.url = url; this.userAgent = ua; this.mime = mime; this.contentLength = len; this.itag = itag;
            this.durationMs = durationMs;
        }
    }

    private YouTube() {}

    private static JSONObject context(Client c) throws JSONException {
        JSONObject cl = new JSONObject();
        cl.put("clientName", c.name);
        cl.put("clientVersion", c.version);
        cl.put("hl", "ja");
        cl.put("gl", "JP");
        if (c.osName != null) cl.put("osName", c.osName);
        if (c.osVersion != null) cl.put("osVersion", c.osVersion);
        if (c.make != null) cl.put("deviceMake", c.make);
        if (c.model != null) cl.put("deviceModel", c.model);
        if (c.sdk != null) cl.put("androidSdkVersion", c.sdk);
        if (c.uaInContext) cl.put("userAgent", c.ua);
        if (visitorData != null) cl.put("visitorData", visitorData);
        JSONObject ctx = new JSONObject();
        ctx.put("client", cl);
        ctx.put("user", new JSONObject());
        return ctx;
    }

    private static Map<String, String> headers(Client c) {
        Map<String, String> h = new HashMap<String, String>();
        h.put("User-Agent", c.ua);
        h.put("Accept", "application/json");
        h.put("Accept-Language", "ja,en-US;q=0.8");
        h.put("X-Goog-Api-Format-Version", "1");
        h.put("X-YouTube-Client-Name", c.id);
        h.put("X-YouTube-Client-Version", c.version);
        h.put("X-Origin", ORIGIN);
        h.put("Referer", ORIGIN + "/");
        if (visitorData != null) h.put("X-Goog-Visitor-Id", visitorData);
        return h;
    }

    /** Same source as vivi-music's YouTube.visitorData(): music.youtube.com/sw.js_data. */
    static synchronized void ensureVisitorData() {
        if (visitorData != null) return;
        try {
            Map<String, String> h = new HashMap<String, String>();
            h.put("User-Agent", UA_WEB);
            String s = Net.get(ORIGIN + "/sw.js_data", h);
            int start = s.indexOf('[');
            JSONArray arr = new JSONArray(s.substring(start)).getJSONArray(0).getJSONArray(2);
            for (int i = 0; i < arr.length(); i++) {
                Object o = arr.opt(i);
                if (o instanceof String && (((String) o).startsWith("Cgt") || ((String) o).startsWith("Cgs"))) {
                    visitorData = (String) o;
                    break;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "visitorData failed: " + e);
        }
    }

    // ------------------------------------------------------------------ search

    public static List<Track> search(String query, boolean videos) throws IOException {
        ensureVisitorData();
        try {
            JSONObject body = new JSONObject();
            body.put("context", context(WEB_REMIX));
            body.put("query", query);
            body.put("params", java.net.URLDecoder.decode(videos ? FILTER_VIDEO : FILTER_SONG, "UTF-8"));
            String resp = Net.postJson(API + "search?prettyPrint=false", headers(WEB_REMIX), body.toString());
            JSONObject root = new JSONObject(resp);
            JSONObject rc = root.optJSONObject("responseContext");
            if (visitorData == null && rc != null && rc.has("visitorData")) visitorData = rc.optString("visitorData");
            ArrayList<JSONObject> items = new ArrayList<JSONObject>();
            collect(root, "musicResponsiveListItemRenderer", items);
            ArrayList<Track> out = new ArrayList<Track>();
            for (JSONObject r : items) {
                Track t = toTrack(r);
                if (t != null) out.add(t);
            }
            return out;
        } catch (JSONException e) {
            throw new IOException("bad search response: " + e.getMessage());
        }
    }

    private static void collect(Object node, String key, List<JSONObject> out) {
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONArray names = o.names();
            if (names == null) return;
            for (int i = 0; i < names.length(); i++) {
                String k = names.optString(i);
                Object v = o.opt(k);
                if (k.equals(key) && v instanceof JSONObject) out.add((JSONObject) v);
                else collect(v, key, out);
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) collect(a.opt(i), key, out);
        }
    }

    private static JSONArray runs(JSONObject r, int col) {
        JSONArray cols = r.optJSONArray("flexColumns");
        if (cols == null || cols.length() <= col) return null;
        JSONObject c = cols.optJSONObject(col);
        if (c == null) return null;
        c = c.optJSONObject("musicResponsiveListItemFlexColumnRenderer");
        if (c == null) return null;
        JSONObject text = c.optJSONObject("text");
        return text == null ? null : text.optJSONArray("runs");
    }

    private static Track toTrack(JSONObject r) {
        String vid = null;
        JSONObject pid = r.optJSONObject("playlistItemData");
        if (pid != null) vid = pid.optString("videoId", null);
        if (vid == null) {
            ArrayList<JSONObject> w = new ArrayList<JSONObject>();
            collect(r.optJSONObject("overlay"), "watchEndpoint", w);
            if (!w.isEmpty()) vid = w.get(0).optString("videoId", null);
        }
        if (vid == null || vid.length() != 11) return null;
        JSONArray t = runs(r, 0);
        if (t == null || t.length() == 0) return null;
        String title = t.optJSONObject(0).optString("text");
        // second line: "Artist • Album • 3:45" (separators are their own runs)
        JSONArray s = runs(r, 1);
        StringBuilder artist = new StringBuilder();
        long dur = 0;
        if (s != null) {
            int part = 0;
            for (int i = 0; i < s.length(); i++) {
                String x = s.optJSONObject(i).optString("text");
                if (x.equals(" • ")) { part++; continue; }
                if (x.matches("\\d+(:\\d\\d)+")) { dur = parseDur(x); continue; }
                if (part == 0 || (artist.length() == 0 && part == 1 && !x.matches("(?i)song|video|曲|動画"))) {
                    if (x.matches("(?i)song|video|曲|動画")) continue;
                    artist.append(x);
                }
            }
        }
        Track tr = new Track(Track.YOUTUBE, vid, title, artist.toString().trim(), dur, false);
        tr.thumb = thumb(r);
        return tr;
    }

    /** Smallest artwork of at least 100px from musicThumbnailRenderer (square album art for songs). */
    private static String thumb(JSONObject r) {
        ArrayList<JSONObject> mt = new ArrayList<JSONObject>();
        collect(r.optJSONObject("thumbnail"), "musicThumbnailRenderer", mt);
        if (mt.isEmpty()) return null;
        JSONObject th = mt.get(0).optJSONObject("thumbnail");
        JSONArray a = th == null ? null : th.optJSONArray("thumbnails");
        if (a == null || a.length() == 0) return null;
        String best = null;
        int bw = Integer.MAX_VALUE;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            int w = o.optInt("width");
            String u = o.optString("url", null);
            if (u == null) continue;
            if (best == null || (w >= 100 && w < bw)) { best = u; bw = w >= 100 ? w : bw; }
        }
        if (best != null && best.startsWith("//")) best = "https:" + best;
        return best;
    }

    /** Live suggestions for what has been typed so far (music/get_search_suggestions). */
    public static List<String> suggest(String input) throws IOException {
        ensureVisitorData();
        try {
            JSONObject body = new JSONObject();
            body.put("context", context(WEB_REMIX));
            body.put("input", input);
            String resp = Net.postJson(API + "music/get_search_suggestions?prettyPrint=false", headers(WEB_REMIX), body.toString());
            ArrayList<JSONObject> items = new ArrayList<JSONObject>();
            collect(new JSONObject(resp), "searchSuggestionRenderer", items);
            ArrayList<String> out = new ArrayList<String>();
            for (JSONObject it : items) {
                JSONObject sug = it.optJSONObject("suggestion");
                JSONArray rs = sug == null ? null : sug.optJSONArray("runs");
                if (rs == null) continue;
                StringBuilder b = new StringBuilder();
                for (int i = 0; i < rs.length(); i++) b.append(rs.optJSONObject(i).optString("text"));
                if (b.length() > 0 && !out.contains(b.toString())) out.add(b.toString());
            }
            return out;
        } catch (JSONException e) {
            throw new IOException("bad suggestion response: " + e.getMessage());
        }
    }

    private static long parseDur(String s) {
        long v = 0;
        for (String p : s.split(":")) v = v * 60 + Long.parseLong(p);
        return v * 1000;
    }

    // ------------------------------------------------------------------ player

    public static Stream resolve(String videoId) throws IOException {
        return resolve(videoId, -1, -1, preferred);
    }

    /**
     * A new URL for the exact same file (same itag and byte length), starting with the
     * client after the one that just failed, so a download can resume where it stopped.
     */
    public static Stream refresh(String videoId, int itag, long length) throws IOException {
        return resolve(videoId, itag, length, (preferred + 1) % PLAYER_CLIENTS.length);
    }

    private static Stream resolve(String videoId, int wantItag, long wantLen, int start) throws IOException {
        ensureVisitorData();
        String lastReason = "no client";
        for (int k = 0; k < PLAYER_CLIENTS.length; k++) {
            int ci = (start + k) % PLAYER_CLIENTS.length;
            Client c = PLAYER_CLIENTS[ci];
            try {
                JSONObject body = new JSONObject();
                body.put("context", context(c));
                body.put("videoId", videoId);
                body.put("contentCheckOk", true);
                body.put("racyCheckOk", true);
                String resp = Net.postJson(API + "player?prettyPrint=false", headers(c), body.toString());
                JSONObject root = new JSONObject(resp);
                JSONObject ps = root.optJSONObject("playabilityStatus");
                String status = ps == null ? "?" : ps.optString("status");
                if (!"OK".equals(status)) {
                    lastReason = c.name + " " + c.version + ": " + status + " " + (ps == null ? "" : ps.optString("reason"));
                    Log.w(TAG, lastReason);
                    continue;
                }
                JSONObject sd = root.optJSONObject("streamingData");
                if (sd == null) { lastReason = c.name + ": no streamingData"; continue; }
                long durMs = 0;
                JSONObject vd = root.optJSONObject("videoDetails");
                if (vd != null) durMs = vd.optLong("lengthSeconds") * 1000;
                Stream best;
                if (wantItag > 0) {
                    best = pick(sd.optJSONArray("adaptiveFormats"), c, durMs, new int[]{wantItag});
                    if (best == null) best = pick(sd.optJSONArray("formats"), c, durMs, new int[]{wantItag});
                    if (best != null && wantLen > 0 && best.contentLength > 0 && best.contentLength != wantLen) best = null;
                } else {
                    best = pick(sd.optJSONArray("adaptiveFormats"), c, durMs, new int[]{140, 139});
                    if (best == null) best = pick(sd.optJSONArray("formats"), c, durMs, new int[]{18});
                    if (best == null) best = pickAnyAac(sd.optJSONArray("adaptiveFormats"), c, durMs);
                }
                if (best != null) {
                    preferred = ci;
                    Log.i(TAG, "stream via " + c.name + " " + c.version + " itag " + best.itag);
                    return best;
                }
                lastReason = c.name + ": no AAC stream with direct URL";
            } catch (JSONException e) {
                lastReason = c.name + ": " + e.getMessage();
            } catch (IOException e) {
                lastReason = c.name + ": " + e.getMessage();
                Log.w(TAG, lastReason);
            }
        }
        throw new IOException(lastReason);
    }

    private static Stream pick(JSONArray fmts, Client c, long durMs, int[] itags) {
        if (fmts == null) return null;
        for (int want : itags) {
            for (int i = 0; i < fmts.length(); i++) {
                JSONObject f = fmts.optJSONObject(i);
                if (f == null || f.optInt("itag") != want) continue;
                String url = f.optString("url", null);
                if (url == null) continue;
                return new Stream(url, c.ua, f.optString("mimeType"), f.optLong("contentLength", -1), want, durMs);
            }
        }
        return null;
    }

    private static Stream pickAnyAac(JSONArray fmts, Client c, long durMs) {
        if (fmts == null) return null;
        for (int i = 0; i < fmts.length(); i++) {
            JSONObject f = fmts.optJSONObject(i);
            if (f == null) continue;
            String mime = f.optString("mimeType");
            String url = f.optString("url", null);
            if (url != null && mime.startsWith("audio/mp4") && mime.contains("mp4a"))
                return new Stream(url, c.ua, mime, f.optLong("contentLength", -1), f.optInt("itag"), durMs);
        }
        return null;
    }
}

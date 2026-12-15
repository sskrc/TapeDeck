package jp.tapedeck;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Local tapes from MediaStore (audio and video), plus YouTube history. */
public final class Library {
    private Library() {}

    // Everything this Walkman's framework can demux; the rest of the list is caught by the scanner anyway.
    static final String[] AUDIO_EXT = {"mp3", "m4a", "aac", "mp4", "3gp", "3ga", "wma", "wav", "flac", "ogg", "oga", "amr", "awb", "mid", "midi", "imy", "ota", "xmf", "rtttl", "mka"};

    public static List<Track> audio(Context ctx) {
        ArrayList<Track> out = new ArrayList<Track>();
        ContentResolver cr = ctx.getContentResolver();
        String[] cols = {MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DURATION};
        Cursor c = null;
        try {
            c = cr.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols, null, null,
                    MediaStore.Audio.Media.ARTIST + " COLLATE NOCASE, " + MediaStore.Audio.Media.ALBUM + " COLLATE NOCASE, " + MediaStore.Audio.Media.TRACK);
            while (c != null && c.moveToNext()) {
                String path = c.getString(0);
                if (path == null) continue;
                String artist = c.getString(2);
                if ("<unknown>".equals(artist)) artist = "";
                out.add(new Track(Track.LOCAL, path, c.getString(1), artist, c.getLong(3), false));
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    public static List<Track> video(Context ctx) {
        ArrayList<Track> out = new ArrayList<Track>();
        String[] cols = {MediaStore.Video.Media.DATA, MediaStore.Video.Media.TITLE, MediaStore.Video.Media.ARTIST,
                MediaStore.Video.Media.DURATION};
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cols, null, null,
                    MediaStore.Video.Media.TITLE + " COLLATE NOCASE");
            while (c != null && c.moveToNext()) {
                String path = c.getString(0);
                if (path == null) continue;
                String artist = c.getString(2);
                if (artist == null || "<unknown>".equals(artist)) artist = "VIDEO";
                out.add(new Track(Track.LOCAL, path, c.getString(1), artist, c.getLong(3), true));
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    /** A track for a file or content URI handed to us by another app. */
    public static Track fromUri(Context ctx, Uri uri, String mime) {
        String id = "file".equals(uri.getScheme()) ? uri.getPath() : uri.toString();
        String name = uri.getLastPathSegment();
        if ("file".equals(uri.getScheme())) name = new File(uri.getPath()).getName();
        boolean video = mime != null && mime.startsWith("video/");
        return new Track(Track.LOCAL, id, name, video ? "VIDEO" : "", 0, video);
    }

    // ------------------------------------------------------------ YouTube history

    static final String PREFS = "deck";

    public static List<Track> ytHistory(Context ctx) {
        ArrayList<Track> out = new ArrayList<Track>();
        try {
            JSONArray a = new JSONArray(ctx.getSharedPreferences(PREFS, 0).getString("yt_history", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Track t = new Track(Track.YOUTUBE, o.getString("id"), o.optString("t"), o.optString("a"), o.optLong("d"), false);
                t.thumb = o.optString("th", null);
                out.add(t);
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static void addYtHistory(Context ctx, Track t) {
        if (t.kind != Track.YOUTUBE) return;
        List<Track> h = ytHistory(ctx);
        JSONArray a = new JSONArray();
        try {
            a.put(new JSONObject().put("id", t.id).put("t", t.title).put("a", t.artist).put("d", t.durationMs).putOpt("th", t.thumb));
            for (Track x : h) {
                if (x.id.equals(t.id)) continue;
                if (a.length() >= 60) break;
                a.put(new JSONObject().put("id", x.id).put("t", x.title).put("a", x.artist).put("d", x.durationMs).putOpt("th", x.thumb));
            }
        } catch (Exception ignored) {}
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, 0).edit();
        e.putString("yt_history", a.toString());
        e.apply();
    }
}

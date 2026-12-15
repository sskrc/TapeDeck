package jp.tapedeck.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;

import jp.tapedeck.Track;
import jp.tapedeck.net.Net;

/**
 * Loads small cover pictures for the rack on one background thread: YouTube artwork over
 * the network, embedded tags or a folder.jpg for local audio, a frame for local video.
 * Most recently requested first, so the rows on screen win over ones flung past.
 */
public final class ArtLoader {
    private static final String TAG = "TapeArt";
    private static final int TARGET = 112;   // px, the spine picture is ~44 units * 2.25
    private static final int MAX_QUEUE = 24;

    public interface Listener { void onArt(); }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getRowBytes() * b.getHeight(); }
    };
    private final HashSet<String> failed = new HashSet<String>();
    private final ArrayDeque<Track> queue = new ArrayDeque<Track>();
    private final HashMap<String, Track> pending = new HashMap<String, Track>();
    private Thread worker;
    private volatile boolean quit;

    public ArtLoader(Context ctx, Listener l) { this.ctx = ctx.getApplicationContext(); this.listener = l; }

    /** The picture if it is ready; otherwise queues it and returns null. */
    public Bitmap get(Track t) {
        String key = t.artKey();
        Bitmap b = cache.get(key);
        if (b != null) return b;
        synchronized (this) {
            if (failed.contains(key)) return null;
            if (pending.containsKey(key)) {           // move to the front
                queue.remove(pending.get(key));
                queue.addFirst(pending.get(key));
                return null;
            }
            pending.put(key, t);
            queue.addFirst(t);
            while (queue.size() > MAX_QUEUE) pending.remove(queue.removeLast().artKey());
            if (worker == null) {
                worker = new Thread(new Runnable() { public void run() { loop(); } }, "rack-art");
                worker.setPriority(Thread.MIN_PRIORITY + 1);
                worker.start();
            }
            notifyAll();
        }
        return null;
    }

    public void release() {
        quit = true;
        synchronized (this) { notifyAll(); }
        cache.evictAll();
    }

    private void loop() {
        while (!quit) {
            Track t;
            synchronized (this) {
                while (queue.isEmpty() && !quit) {
                    try { wait(); } catch (InterruptedException e) { return; }
                }
                if (quit) return;
                t = queue.removeFirst();
            }
            String key = t.artKey();
            Bitmap b = null;
            try { b = load(t); } catch (Throwable e) { Log.w(TAG, "art " + key + ": " + e); }
            synchronized (this) {
                pending.remove(key);
                if (b == null) failed.add(key);
            }
            if (b != null) {
                cache.put(key, b);
                main.post(new Runnable() { public void run() { listener.onArt(); } });
            }
        }
    }

    private Bitmap load(Track t) throws Exception {
        if (t.kind == Track.YOUTUBE) return decode(download(t.artKey()));
        String id = t.id;
        boolean content = id.startsWith("content:");
        if (t.video) {
            if (content) {
                return null;
            }
            Bitmap b = ThumbnailUtils.createVideoThumbnail(id, MediaStore.Images.Thumbnails.MINI_KIND);
            return b == null ? null : square(b);
        }
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        byte[] pic = null;
        try {
            if (content) r.setDataSource(ctx, Uri.parse(id)); else r.setDataSource(id);
            pic = r.getEmbeddedPicture();
        } catch (RuntimeException e) {
            // unreadable tags: fall through to folder art
        } finally {
            r.release();
        }
        if (pic != null) return decode(pic);
        if (!content) {
            File dir = new File(id).getParentFile();
            if (dir != null) {
                for (String n : new String[]{"folder.jpg", "Folder.jpg", "cover.jpg", "Cover.jpg", "AlbumArt.jpg", "front.jpg"}) {
                    File f = new File(dir, n);
                    if (f.isFile()) return decodeFile(f.getPath());
                }
            }
        }
        return null;
    }

    private static byte[] download(String url) throws Exception {
        HashMap<String, String> h = new HashMap<String, String>();
        h.put("User-Agent", "Mozilla/5.0");
        HttpURLConnection c = Net.open(url, h);
        try {
            if (c.getResponseCode() != 200) return null;
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > 2 * 1024 * 1024) return null;
            }
            return bo.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static Bitmap decode(byte[] data) {
        if (data == null) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        o.inSampleSize = sample(o.outWidth, o.outHeight);
        o.inJustDecodeBounds = false;
        Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length, o);
        return b == null ? null : square(b);
    }

    private static Bitmap decodeFile(String path) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, o);
        o.inSampleSize = sample(o.outWidth, o.outHeight);
        o.inJustDecodeBounds = false;
        Bitmap b = BitmapFactory.decodeFile(path, o);
        return b == null ? null : square(b);
    }

    private static int sample(int w, int h) {
        int s = 1;
        while (Math.min(w, h) / (s * 2) >= TARGET) s *= 2;
        return s;
    }

    /** Center-crop to a TARGET square (YouTube video frames are 4:3 or 16:9 with bars). */
    private static Bitmap square(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int side = Math.min(w, h);
        Bitmap c = Bitmap.createBitmap(b, (w - side) / 2, (h - side) / 2, side, side);
        Bitmap out = Bitmap.createScaledBitmap(c, TARGET, TARGET, true);
        if (c != b && c != out) c.recycle();
        if (b != out) b.recycle();
        return out;
    }
}

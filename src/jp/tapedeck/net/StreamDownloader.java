package jp.tapedeck.net;

import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.util.HashMap;
import java.util.Map;

/**
 * Downloads a googlevideo stream into a cache file, exposing how much is on disk
 * so a reader can play while it fills.
 */
public final class StreamDownloader implements Runnable {
    private static final String TAG = "TapeDL";

    /** Supplies a fresh URL for the same bytes when the server starts refusing the current one. */
    public interface Refresher {
        /** Returns {url, userAgent}; throws if no client can hand out the same file again. */
        String[] refresh() throws IOException;
    }

    public final File file;
    private volatile String url, ua;
    private Refresher refresher;
    private int refreshes;
    private volatile long total;
    private volatile long have;
    private volatile boolean cancelled, done;
    private volatile String error;
    private final Object lock = new Object();
    private Thread thread;

    public StreamDownloader(String url, String ua, long contentLength, File file) {
        this.url = url;
        this.ua = ua;
        this.total = contentLength;
        this.file = file;
    }

    /** A file that was fully downloaded earlier (cache hit). */
    public static StreamDownloader completed(File f) {
        StreamDownloader d = new StreamDownloader(null, null, f.length(), f);
        d.have = f.length();
        d.done = true;
        return d;
    }

    public void setRefresher(Refresher r) { refresher = r; }

    public void start() {
        thread = new Thread(this, "yt-download");
        thread.start();
    }

    public long available() { return have; }
    public long total() { return total; }
    public boolean isDone() { return done; }
    public String error() { return error; }

    public void cancel() {
        cancelled = true;
        synchronized (lock) { lock.notifyAll(); }
        if (thread != null) thread.interrupt();
    }

    /** Blocks until at least {@code end} bytes are on disk (or done/failed). Returns false on failure/cancel. */
    public boolean waitFor(long end, long timeoutMs) throws IOException {
        long until = System.currentTimeMillis() + timeoutMs;
        synchronized (lock) {
            while (have < end && !done && error == null && !cancelled) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) return false;
                try { lock.wait(Math.min(left, 250)); } catch (InterruptedException e) { return false; }
            }
        }
        if (error != null && have < end) throw new IOException(error);
        return have >= end || done;
    }

    public void run() {
        RandomAccessFile out = null;
        try {
            out = new RandomAccessFile(file, "rw");
            out.setLength(0);
            byte[] buf = new byte[32768];
            int failures = 0;
            // googlevideo refuses requests that *start* past roughly the first MB unless a PO
            // token is attached, but a single request from byte 0 is served to the end. So the
            // file is fetched in one request; if that breaks, the next one starts at 0 again and
            // the bytes already on disk are read past instead of being asked for with an offset.
            boolean fromZero = false;
            while (!cancelled && (total <= 0 || have < total)) {
                long start = fromZero ? 0 : have;
                Map<String, String> h = new HashMap<String, String>();
                h.put("User-Agent", ua);
                h.put("Range", "bytes=" + start + "-" + (total > 0 ? String.valueOf(total - 1) : ""));
                HttpURLConnection c = null;
                try {
                    c = Net.open(url, h);
                    int code = c.getResponseCode();
                    if (code == 416) break; // past the end
                    if (code == 403 || code == 410) {
                        if (!fromZero && have > 0) {
                            Log.i(TAG, "HTTP " + code + " at " + have + ", restarting from 0");
                            fromZero = true;
                            continue;
                        }
                        if (refresher != null && refreshes < 6) {
                            refreshes++;
                            c.disconnect();
                            c = null;
                            String[] n = refresher.refresh();
                            url = n[0];
                            ua = n[1];
                            continue;
                        }
                    }
                    Log.i(TAG, "GET " + start + "- -> HTTP " + code + " (have " + have + "/" + total + ")");
                    if (code != 200 && code != 206) throw new IOException("HTTP " + code);
                    if (code == 200) start = 0;
                    if (total <= 0) {
                        String cr = c.getHeaderField("Content-Range");
                        if (cr != null && cr.indexOf('/') > 0) {
                            try { total = Long.parseLong(cr.substring(cr.indexOf('/') + 1).trim()); } catch (NumberFormatException ignored) {}
                        } else if (code == 200 && c.getContentLength() > 0) {
                            total = c.getContentLength();
                        }
                    }
                    InputStream in = c.getInputStream();
                    long pos = start;
                    int n;
                    long got = 0;
                    while (!cancelled && (n = in.read(buf)) > 0) {
                        got += n;
                        long end = pos + n;
                        if (end > have) {
                            int off = (int) Math.max(0, have - pos);
                            out.seek(pos + off);
                            out.write(buf, off, n - off);
                            synchronized (lock) { have = end; lock.notifyAll(); }
                        }
                        pos = end;
                    }
                    in.close();
                    Log.i(TAG, "read " + got + " bytes, have " + have + "/" + total);
                    if (got > 0) failures = 0;
                    if (got == 0) break;
                } catch (IOException e) {
                    if (cancelled) break;
                    Log.w(TAG, "download at " + have + ": " + e);
                    if (++failures > 4) throw e;
                    fromZero = have > 0;
                    try { Thread.sleep(600L * failures); } catch (InterruptedException ie) { break; }
                } finally {
                    if (c != null) c.disconnect();
                }
            }
            if (!cancelled) {
                if (total <= 0) total = have;
                done = true;
                Log.i(TAG, "complete " + have + " bytes");
            }
        } catch (IOException e) {
            error = e.getMessage() == null ? e.toString() : e.getMessage();
        } finally {
            try { if (out != null) out.close(); } catch (IOException ignored) {}
            synchronized (lock) { lock.notifyAll(); }
        }
    }
}

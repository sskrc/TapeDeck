package jp.tapedeck.audio;

import android.media.MediaFormat;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.ArrayList;

import jp.tapedeck.net.StreamDownloader;

/**
 * Minimal fragmented-MP4 (DASH, as served for YouTube itag 139/140) AAC demuxer that
 * reads a file while it is still being downloaded. Android 4.1's MPEG4Extractor cannot
 * handle moof/trun fragments, so this feeds MediaCodec directly.
 */
public final class Fmp4Source implements PcmSource {
    public static final class NotFragmentedException extends IOException {
        NotFragmentedException() { super("not a fragmented mp4"); }
    }

    private static final long WAIT_MS = 30000;

    private final StreamDownloader dl;
    private final RandomAccessFile raf;
    private CodecPump pump;
    private long timescale = 44100;
    private long trexDur, trexSize;
    private long durUs;
    private long top;                 // next top-level box offset
    private final ArrayList<long[]> frags = new ArrayList<long[]>(); // {offset, startTimeTs}
    private long sidxBase = -1;
    private long[] segSize, segDur;
    private long sidxEpt;

    // current fragment's samples
    private long[] sOff = new long[0], sSize = new long[0], sTime = new long[0];
    private int sCount, sIdx;
    private long skipBeforeTs = -1;
    private long posUs;
    private byte[] tmp = new byte[8192];
    private volatile boolean released;

    public Fmp4Source(StreamDownloader dl, long durationHintUs) throws IOException {
        this.dl = dl;
        this.durUs = durationHintUs;
        if (!dl.waitFor(8, WAIT_MS)) throw new IOException("stream timeout");
        raf = new RandomAccessFile(dl.file, "r");
        byte[] csd = null;
        int sr = 44100, ch = 2;
        boolean fragmented = false;
        // scan top-level boxes up to the first moof
        long pos = 0;
        while (true) {
            long[] h = header(pos);
            if (h == null) throw new IOException("no moov");
            long size = h[0], type = h[1], hl = h[2];
            if (type == fourcc("moov")) {
                byte[] b = bytes(pos + hl, (int) (size - hl));
                Moov m = new Moov();
                parseMoov(b, 0, b.length, m);
                csd = m.csd;
                if (m.sampleRate > 0) sr = m.sampleRate;
                if (m.channels > 0) ch = m.channels;
                if (m.timescale > 0) timescale = m.timescale;
                trexDur = m.trexDur;
                trexSize = m.trexSize;
                fragmented = m.mvex;
                if (m.durTs > 0 && durUs <= 0) durUs = m.durTs * 1000000L / timescale;
                if (!fragmented) throw new NotFragmentedException();
            } else if (type == fourcc("sidx")) {
                parseSidx(bytes(pos + hl, (int) (size - hl)), pos + size);
            } else if (type == fourcc("moof")) {
                top = pos;
                break;
            }
            pos += size;
        }
        if (csd == null) throw new IOException("no AAC config");
        int[] asc = parseAsc(csd);
        if (asc[0] > 0) sr = asc[0];
        if (asc[1] > 0) ch = asc[1];
        fmtName = Formats.describe("AAC", sr, ch);
        MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", sr, ch);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
        f.setInteger(MediaFormat.KEY_IS_ADTS, 0);
        pump = new CodecPump(f);
        if (segDur != null && durUs <= 0) {
            long t = 0;
            for (long d : segDur) t += d;
            durUs = t * 1000000L / timescale;
        }
    }

    private String fmtName = "AAC";
    public String format() { return fmtName; }
    public int sampleRate() { return pump.sampleRate; }
    public int channels() { return pump.channels; }
    public long durationUs() { return durUs; }
    public long positionUs() { return posUs; }

    private final CodecPump.Feeder feeder = new CodecPump.Feeder() {
        public int next(ByteBuffer dst, long[] t) throws IOException {
            while (true) {
                if (sIdx >= sCount && !nextFragment()) return -1;
                int i = sIdx++;
                if (skipBeforeTs >= 0 && sTime[i] + 1024 < skipBeforeTs) continue;
                skipBeforeTs = -1;
                int size = (int) sSize[i];
                if (!dl.waitFor(sOff[i] + size, WAIT_MS)) throw new IOException("stream stalled");
                if (tmp.length < size) tmp = new byte[size];
                synchronized (raf) {
                    raf.seek(sOff[i]);
                    raf.readFully(tmp, 0, size);
                }
                dst.put(tmp, 0, size);
                t[0] = sTime[i] * 1000000L / timescale;
                return size;
            }
        }
    };

    public int read(short[] buf) throws IOException {
        int n = pump.read(buf, feeder);
        if (n > 0) posUs = pump.lastPtsUs;
        return n;
    }

    public void seekTo(long us) throws IOException {
        long ts = us * timescale / 1000000L;
        long off = -1;
        if (segSize != null) {
            long o = sidxBase, t = sidxEpt;
            for (int i = 0; i < segSize.length; i++) {
                if (t + segDur[i] > ts) { off = o; break; }
                o += segSize[i];
                t += segDur[i];
            }
        }
        if (off < 0) {
            off = frags.isEmpty() ? top : frags.get(0)[0];
            for (long[] f : frags) if (f[1] <= ts) off = f[0];
        }
        top = off;
        sCount = sIdx = 0;
        skipBeforeTs = ts;
        pump.flush();
        posUs = us;
    }

    public void release() {
        released = true;
        if (pump != null) pump.release();
        try { raf.close(); } catch (IOException ignored) {}
    }

    // ------------------------------------------------------------------ boxes

    private boolean nextFragment() throws IOException {
        while (!released) {
            long[] h = header(top);
            if (h == null) return false;
            long size = h[0], type = h[1], hl = h[2];
            long at = top;
            top += size;
            if (type == fourcc("moof")) {
                parseMoof(bytes(at + hl, (int) (size - hl)), at);
                if (sCount > 0) {
                    boolean known = false;
                    for (long[] f : frags) if (f[0] == at) { known = true; break; }
                    if (!known) frags.add(new long[]{at, sTime[0]});
                    return true;
                }
            }
        }
        return false;
    }

    /** {size, type, headerLen} or null at end of file. */
    private long[] header(long pos) throws IOException {
        if (!dl.waitFor(pos + 8, WAIT_MS)) {
            if (dl.isDone() && dl.available() <= pos) return null;
            throw new IOException("stream stalled");
        }
        if (dl.isDone() && pos + 8 > dl.available()) return null;
        byte[] b = bytes(pos, 8);
        long size = u32(b, 0);
        long type = u32(b, 4);
        int hl = 8;
        if (size == 1) {
            byte[] l = bytes(pos + 8, 8);
            size = (u32(l, 0) << 32) | u32(l, 4);
            hl = 16;
        } else if (size == 0) {
            size = Math.max(8, dl.total() - pos);
        }
        if (size < hl) throw new IOException("bad box");
        return new long[]{size, type, hl};
    }

    private byte[] bytes(long pos, int len) throws IOException {
        if (!dl.waitFor(pos + len, WAIT_MS)) throw new IOException("stream stalled");
        byte[] b = new byte[len];
        synchronized (raf) {
            raf.seek(pos);
            raf.readFully(b);
        }
        return b;
    }

    static final class Moov {
        byte[] csd;
        int sampleRate, channels;
        long timescale, durTs, trexDur, trexSize;
        boolean mvex, isSound;
    }

    private void parseMoov(byte[] b, int s, int e, Moov m) {
        int p = s;
        while (p + 8 <= e) {
            int size = (int) u32(b, p);
            long type = u32(b, p + 4);
            if (size < 8 || p + size > e) break;
            int c = p + 8, end = p + size;
            if (type == fourcc("trak") || type == fourcc("mdia") || type == fourcc("minf") || type == fourcc("stbl")) {
                parseMoov(b, c, end, m);
            } else if (type == fourcc("mvex")) {
                m.mvex = true;
                parseMoov(b, c, end, m);
            } else if (type == fourcc("trex")) {
                m.trexDur = u32(b, c + 12);
                m.trexSize = u32(b, c + 16);
            } else if (type == fourcc("mehd")) {
                m.durTs = b[c] == 1 ? (u32(b, c + 4) << 32 | u32(b, c + 8)) : u32(b, c + 4);
            } else if (type == fourcc("mdhd")) {
                if (b[c] == 1) { m.timescale = u32(b, c + 20); if (m.durTs == 0) m.durTs = u32(b, c + 24) << 32 | u32(b, c + 28); }
                else { m.timescale = u32(b, c + 12); if (m.durTs == 0) m.durTs = u32(b, c + 16); }
            } else if (type == fourcc("stsd")) {
                // fullbox(4) + entry_count(4), then sample entries
                parseMoov(b, c + 8, end, m);
            } else if (type == fourcc("mp4a")) {
                m.channels = u16(b, c + 16);
                m.sampleRate = (int) (u32(b, c + 24) >>> 16);
                parseMoov(b, c + 28, end, m);
            } else if (type == fourcc("esds")) {
                m.csd = findDescriptor(b, c + 4, end, 0x05);
            }
            p = end;
        }
    }

    /** Walks ES_Descriptor (3) -> DecoderConfigDescriptor (4) -> DecoderSpecificInfo (5). */
    private static byte[] findDescriptor(byte[] b, int p, int end, int want) {
        while (p < end) {
            int tag = b[p++] & 0xff;
            int len = 0;
            for (int i = 0; i < 4 && p < end; i++) {
                int x = b[p++] & 0xff;
                len = (len << 7) | (x & 0x7f);
                if ((x & 0x80) == 0) break;
            }
            if (tag == want) {
                byte[] r = new byte[Math.min(len, end - p)];
                System.arraycopy(b, p, r, 0, r.length);
                return r;
            }
            if (tag == 0x03) {
                int flags = b[p + 2] & 0xff;
                int q = p + 3;
                if ((flags & 0x80) != 0) q += 2;
                if ((flags & 0x40) != 0) q += 1 + (b[q] & 0xff);
                if ((flags & 0x20) != 0) q += 2;
                byte[] r = findDescriptor(b, q, Math.min(end, p + len), want);
                if (r != null) return r;
            } else if (tag == 0x04) {
                byte[] r = findDescriptor(b, p + 13, Math.min(end, p + len), want);
                if (r != null) return r;
            }
            p += len;
        }
        return null;
    }

    /** {sampleRate, channels} from an AudioSpecificConfig. */
    static int[] parseAsc(byte[] c) {
        if (c.length < 2) return new int[]{0, 0};
        int[] rates = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350};
        int bits = ((c[0] & 0xff) << 8) | (c[1] & 0xff);
        int idx = (bits >> 7) & 0xf;
        int ch = (bits >> 3) & 0xf;
        return new int[]{idx < rates.length ? rates[idx] : 0, ch};
    }

    private void parseSidx(byte[] b, long boxEnd) {
        int v = b[0];
        int p = 4;
        p += 4; // reference_ID
        long ts = u32(b, p); p += 4;
        long ept, first;
        if (v == 0) { ept = u32(b, p); first = u32(b, p + 4); p += 8; }
        else { ept = u32(b, p) << 32 | u32(b, p + 4); first = u32(b, p + 8) << 32 | u32(b, p + 12); p += 16; }
        p += 2;
        int n = u16(b, p); p += 2;
        segSize = new long[n];
        segDur = new long[n];
        for (int i = 0; i < n && p + 12 <= b.length; i++) {
            segSize[i] = u32(b, p) & 0x7fffffffL;
            segDur[i] = u32(b, p + 4);
            p += 12;
        }
        if (ts > 0) timescale = ts;
        sidxEpt = ept;
        sidxBase = boxEnd + first;
    }

    private void parseMoof(byte[] b, long moofStart) {
        sCount = sIdx = 0;
        int p = 0;
        while (p + 8 <= b.length) {
            int size = (int) u32(b, p);
            long type = u32(b, p + 4);
            if (size < 8) break;
            if (type == fourcc("traf")) parseTraf(b, p + 8, Math.min(b.length, p + size), moofStart);
            p += size;
        }
    }

    private void parseTraf(byte[] b, int s, int e, long moofStart) {
        long base = moofStart, defDur = trexDur, defSize = trexSize, decodeTime = 0;
        int p = s;
        while (p + 8 <= e) {
            int size = (int) u32(b, p);
            long type = u32(b, p + 4);
            if (size < 8) break;
            int c = p + 8;
            if (type == fourcc("tfhd")) {
                int flags = (int) (u32(b, c) & 0xffffff);
                int q = c + 8;
                if ((flags & 0x1) != 0) { base = u32(b, q) << 32 | u32(b, q + 4); q += 8; }
                if ((flags & 0x2) != 0) q += 4;
                if ((flags & 0x8) != 0) { defDur = u32(b, q); q += 4; }
                if ((flags & 0x10) != 0) { defSize = u32(b, q); q += 4; }
            } else if (type == fourcc("tfdt")) {
                decodeTime = b[c] == 1 ? (u32(b, c + 4) << 32 | u32(b, c + 8)) : u32(b, c + 4);
            } else if (type == fourcc("trun")) {
                int flags = (int) (u32(b, c) & 0xffffff);
                int n = (int) u32(b, c + 4);
                int q = c + 8;
                long dataOff = 0;
                if ((flags & 0x1) != 0) { dataOff = (int) u32(b, q); q += 4; }
                if ((flags & 0x4) != 0) q += 4;
                ensure(sCount + n);
                long off = base + dataOff, t = decodeTime;
                for (int i = 0; i < n; i++) {
                    long dur = defDur, sz = defSize;
                    if ((flags & 0x100) != 0) { dur = u32(b, q); q += 4; }
                    if ((flags & 0x200) != 0) { sz = u32(b, q); q += 4; }
                    if ((flags & 0x400) != 0) q += 4;
                    if ((flags & 0x800) != 0) q += 4;
                    sOff[sCount] = off; sSize[sCount] = sz; sTime[sCount] = t;
                    sCount++;
                    off += sz; t += dur;
                }
                decodeTime = t;
            }
            p += size;
        }
    }

    private void ensure(int n) {
        if (sOff.length >= n) return;
        int m = Math.max(n, sOff.length * 2 + 64);
        long[] a = new long[m], b2 = new long[m], c = new long[m];
        System.arraycopy(sOff, 0, a, 0, sCount);
        System.arraycopy(sSize, 0, b2, 0, sCount);
        System.arraycopy(sTime, 0, c, 0, sCount);
        sOff = a; sSize = b2; sTime = c;
    }

    static long fourcc(String s) {
        return ((long) s.charAt(0) << 24) | (s.charAt(1) << 16) | (s.charAt(2) << 8) | s.charAt(3);
    }
    static long u32(byte[] b, int p) {
        return ((long) (b[p] & 0xff) << 24) | ((b[p + 1] & 0xff) << 16) | ((b[p + 2] & 0xff) << 8) | (b[p + 3] & 0xff);
    }
    static int u16(byte[] b, int p) { return ((b[p] & 0xff) << 8) | (b[p + 1] & 0xff); }
}

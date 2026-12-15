package jp.tapedeck.audio;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Any file the platform can demux (mp3, m4a/aac, 3gp, ogg, flac, wav, wma/asf,
 * and the audio track of mp4/3gp/wmv/webm videos). Decoded with MediaCodec, or
 * read directly when the extractor already outputs raw PCM (FLAC, WAV on 4.1).
 */
public final class ExtractorSource implements PcmSource {
    private final MediaExtractor ex = new MediaExtractor();
    private CodecPump pump;
    private boolean raw;
    private int rate = 44100, chans = 2;
    private long durUs;
    private String fmtName = "";
    private long posUs;
    private boolean eos;
    private ByteBuffer rawBuf;

    public ExtractorSource(Context ctx, String pathOrUri) throws IOException {
        if (pathOrUri.startsWith("content:") || pathOrUri.startsWith("file:")) ex.setDataSource(ctx, Uri.parse(pathOrUri), null);
        else ex.setDataSource(pathOrUri);
        int track = -1;
        MediaFormat fmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) { track = i; fmt = f; break; }
        }
        if (track < 0) { ex.release(); throw new IOException("no audio track"); }
        ex.selectTrack(track);
        String mime = fmt.getString(MediaFormat.KEY_MIME);
        if (fmt.containsKey(MediaFormat.KEY_DURATION)) durUs = fmt.getLong(MediaFormat.KEY_DURATION);
        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) chans = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        raw = "audio/raw".equals(mime);
        fmtName = Formats.describe(Formats.codec(mime, pathOrUri), rate, chans);
        if (raw) {
            rawBuf = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN);
        } else {
            try {
                pump = new CodecPump(fmt);
            } catch (Exception e) {
                ex.release();
                throw new IOException("no decoder for " + mime);
            }
        }
    }

    public String format() { return fmtName; }
    public int sampleRate() { return raw ? rate : pump.sampleRate; }
    public int channels() { return raw ? chans : pump.channels; }
    public long durationUs() { return durUs; }
    public long positionUs() { return posUs; }

    private final CodecPump.Feeder feeder = new CodecPump.Feeder() {
        public int next(ByteBuffer dst, long[] t) {
            int n = ex.readSampleData(dst, 0);
            if (n < 0) return -1;
            t[0] = ex.getSampleTime();
            ex.advance();
            return n;
        }
    };

    public int read(short[] buf) throws IOException {
        if (eos) return -1;
        if (raw) {
            if (rawBuf.hasRemaining() && rawBuf.position() > 0) {
                // leftover from a previous unit
            } else {
                rawBuf.clear();
                int n = ex.readSampleData(rawBuf, 0);
                if (n < 0) { eos = true; return -1; }
                posUs = ex.getSampleTime();
                ex.advance();
                rawBuf.position(0);
                rawBuf.limit(n);
            }
            int cnt = Math.min(buf.length, rawBuf.remaining() / 2);
            rawBuf.asShortBuffer().get(buf, 0, cnt);
            rawBuf.position(rawBuf.position() + cnt * 2);
            if (!rawBuf.hasRemaining()) rawBuf.position(0).limit(0);
            return cnt;
        }
        int n = pump.read(buf, feeder);
        if (n < 0) { eos = true; return -1; }
        if (n > 0) posUs = pump.lastPtsUs;
        return n;
    }

    public void seekTo(long us) {
        ex.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        if (pump != null) pump.flush();
        if (rawBuf != null) { rawBuf.clear(); rawBuf.limit(0); }
        posUs = us;
        eos = false;
    }

    public void release() {
        if (pump != null) pump.release();
        ex.release();
    }
}

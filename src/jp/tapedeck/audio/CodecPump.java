package jp.tapedeck.audio;

import android.media.MediaCodec;
import android.media.MediaFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * Thin wrapper over the API 16 MediaCodec buffer-array interface: feed compressed
 * access units, drain 16-bit PCM. Shared by the file and the YouTube sources.
 */
final class CodecPump {
    interface Feeder {
        /** Writes one access unit into dst; returns its size, or -1 at end of stream. Sets timeUs[0]. */
        int next(ByteBuffer dst, long[] timeUs) throws java.io.IOException;
    }

    final MediaCodec codec;
    private ByteBuffer[] in, out;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private boolean inputDone, outputDone;
    int sampleRate, channels;
    long lastPtsUs;
    private short[] pbuf = new short[8192];
    private int pPos, pLen;
    private long pendingPts;

    CodecPump(MediaFormat fmt) throws java.io.IOException {
        String mime = fmt.getString(MediaFormat.KEY_MIME);
        codec = MediaCodec.createDecoderByType(mime);
        codec.configure(fmt, null, null, 0);
        codec.start();
        in = codec.getInputBuffers();
        out = codec.getOutputBuffers();
        sampleRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
        channels = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
    }

    /** Returns samples copied into buf, 0 when nothing was ready this round, -1 at end. */
    int read(short[] buf, Feeder feeder) throws java.io.IOException {
        for (int guard = 0; guard < 64; guard++) {
            if (pPos < pLen) {
                int rem = pLen - pPos;
                int n = Math.min(buf.length, rem);
                n -= n % Math.max(1, channels);
                if (n == 0) n = Math.min(buf.length, rem);
                System.arraycopy(pbuf, pPos, buf, 0, n);
                pPos += n;
                lastPtsUs = pendingPts;
                return n;
            }
            if (outputDone) return -1;
            if (!inputDone) {
                int ii = codec.dequeueInputBuffer(5000);
                if (ii >= 0) {
                    ByteBuffer b = in[ii];
                    b.clear();
                    long[] t = new long[1];
                    int size = feeder.next(b, t);
                    if (size < 0) {
                        codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        codec.queueInputBuffer(ii, 0, size, t[0], 0);
                    }
                }
            }
            int oi = codec.dequeueOutputBuffer(info, 5000);
            if (oi >= 0) {
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                if (info.size > 0) {
                    ByteBuffer b = out[oi];
                    b.position(info.offset);
                    b.limit(info.offset + info.size);
                    ShortBuffer sb = b.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                    int cnt = sb.remaining();
                    if (pbuf.length < cnt) pbuf = new short[cnt];
                    sb.get(pbuf, 0, cnt);
                    pPos = 0; pLen = cnt;
                    pendingPts = info.presentationTimeUs;
                }
                codec.releaseOutputBuffer(oi, false);
            } else if (oi == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                out = codec.getOutputBuffers();
            } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = codec.getOutputFormat();
                if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            } else if (oi == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                continue;
            } else if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return 0;
            }
        }
        return 0;
    }

    void flush() {
        codec.flush();
        inputDone = false;
        outputDone = false;
        pPos = pLen = 0;
    }

    void release() {
        try { codec.stop(); } catch (Exception ignored) {}
        try { codec.release(); } catch (Exception ignored) {}
    }
}

package jp.tapedeck.audio;

import java.io.IOException;

/** Something that yields interleaved 16-bit PCM. */
public interface PcmSource {
    /** Valid after the first successful read (or right after open for most sources). */
    /** Short codec description for the display, e.g. "AAC 44.1k ST". */
    String format();
    int sampleRate();
    int channels();
    /** Fills buf with interleaved samples; returns samples written, 0 if none yet, -1 at end. */
    int read(short[] buf) throws IOException;
    /** Presentation time of the next sample to be returned, in microseconds. */
    long positionUs();
    long durationUs();
    void seekTo(long us) throws IOException;
    void release();
}

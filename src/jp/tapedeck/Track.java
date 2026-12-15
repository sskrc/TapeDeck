package jp.tapedeck;

/** One tape in the rack: a local file (audio or video) or a YouTube video id. */
public final class Track {
    public static final int LOCAL = 0, YOUTUBE = 1;

    public final int kind;
    public final String id;      // file path / content uri, or YouTube video id
    public final String title;
    public final String artist;
    public final long durationMs;
    public final boolean video;  // local video file: play audio only
    /** Artwork URL for YouTube tapes (null: derived from the video id). */
    public String thumb;

    public Track(int kind, String id, String title, String artist, long durationMs, boolean video) {
        this.kind = kind;
        this.id = id;
        this.title = title == null || title.length() == 0 ? "NO TITLE" : title;
        this.artist = artist == null ? "" : artist;
        this.durationMs = durationMs;
        this.video = video;
    }

    /** Where the rack loads this tape's picture from: an http URL, or a local path / uri. */
    public String artKey() {
        if (kind == YOUTUBE) return thumb != null ? thumb : "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg";
        return id;
    }

    /** Stable small hash, used to give each spine in the rack its own look. */
    public int seed() {
        int h = id.hashCode();
        h ^= (h >>> 16);
        return h & 0x7fffffff;
    }
}

package jp.tapedeck.audio;

import java.util.Locale;

/** Names for the small codec readout on the deck's display. */
final class Formats {
    private Formats() {}

    static String codec(String mime, String path) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.US);
        if (m.equals("audio/raw")) {
            String e = ext(path);
            return e.equals("FLAC") ? "FLAC" : e.equals("WAV") ? "WAV PCM" : e.length() > 0 ? e + " PCM" : "PCM";
        }
        if (m.contains("mpeg")) return "MP3";
        if (m.contains("mp4a") || m.contains("aac")) return "AAC";
        if (m.contains("vorbis")) return "VORBIS";
        if (m.contains("opus")) return "OPUS";
        if (m.contains("flac")) return "FLAC";
        if (m.contains("amr-wb")) return "AMR-WB";
        if (m.contains("amr") || m.contains("3gpp")) return "AMR-NB";
        if (m.contains("g711") || m.contains("law")) return "G.711";
        if (m.contains("wma")) return "WMA";
        int i = m.indexOf('/');
        return (i >= 0 ? m.substring(i + 1) : m).toUpperCase(Locale.US);
    }

    static String ext(String path) {
        if (path == null) return "";
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int d = path.lastIndexOf('.'), s = path.lastIndexOf('/');
        if (d < 0 || d < s || path.length() - d > 6) return "";
        return path.substring(d + 1).toUpperCase(Locale.US);
    }

    static String describe(String codec, int rate, int ch) {
        StringBuilder b = new StringBuilder(codec);
        if (rate > 0) {
            if (rate % 1000 == 0) b.append(' ').append(rate / 1000).append('k');
            else b.append(' ').append(String.format(Locale.US, "%.1fk", rate / 1000f));
        }
        if (ch == 1) b.append(" MONO");
        else if (ch == 2) b.append(" ST");
        else if (ch > 2) b.append(' ').append(ch).append("CH");
        return b.toString();
    }
}

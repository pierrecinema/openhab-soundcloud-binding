package org.openhab.binding.soundcloud.internal.player;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.jdt.annotation.NonNullByDefault;

/** HLS media playlist that starts at a later segment, used for seeking. */
@NonNullByDefault
public final class HlsPlaylist {

    private static final Pattern URI_ATTRIBUTE = Pattern.compile("URI=\"([^\"]*)\"");

    /** The playlist text. */
    public final String content;
    /** Position of the first segment in seconds, at most one segment before the requested position. */
    public final double startSeconds;

    private HlsPlaylist(String content, double startSeconds) {
        this.content = content;
        this.startSeconds = startSeconds;
    }

    /**
     * Drops all segments that end before {@code fromSeconds}. Relative addresses are made absolute, because the
     * playlist is delivered from another host.
     */
    public static HlsPlaylist startingAt(String playlist, URI source, double fromSeconds) {
        String[] lines = playlist.split("\r?\n");
        double total = 0;
        double last = 0;
        for (String line : lines) {
            if (line.startsWith("#EXTINF:")) {
                last = duration(line);
                total += last;
            }
        }
        // never deliver an empty playlist
        double from = Math.max(0, Math.min(fromSeconds, total - last));

        StringBuilder out = new StringBuilder();
        double position = 0;
        double start = -1;
        boolean skip = false;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#EXT-X-START")) {
                continue;
            }
            if (line.startsWith("#EXTINF:")) {
                double end = position + duration(line);
                // tolerance for rounded segment durations
                skip = start < 0 && end <= from + 0.001 && end < total - 0.001;
                if (!skip && start < 0) {
                    start = position;
                }
                position = end;
            }
            if (line.startsWith("#")) {
                if (!skip || !line.startsWith("#EXTINF:")) {
                    out.append(absoluteAttribute(line, source)).append('\n');
                }
            } else if (!skip) {
                out.append(source.resolve(line)).append('\n');
            }
        }
        return new HlsPlaylist(out.toString(), Math.max(0, start));
    }

    private static String absoluteAttribute(String line, URI source) {
        Matcher m = URI_ATTRIBUTE.matcher(line);
        return m.find()
                ? line.substring(0, m.start(1)) + source.resolve(m.group(1)) + line.substring(m.end(1))
                : line;
    }

    private static double duration(String extinf) {
        String value = extinf.substring("#EXTINF:".length());
        int comma = value.indexOf(',');
        try {
            return Double.parseDouble((comma >= 0 ? value.substring(0, comma) : value).trim());
        } catch (NumberFormatException e) {
            return 10;
        }
    }
}

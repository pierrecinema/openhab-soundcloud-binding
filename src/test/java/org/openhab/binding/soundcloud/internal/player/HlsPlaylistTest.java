package org.openhab.binding.soundcloud.internal.player;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;

import org.junit.jupiter.api.Test;

class HlsPlaylistTest {

    private static final URI SOURCE = URI.create("https://media.example/abc/playlist.m3u8?x=1");
    private static final String PLAYLIST = """
            #EXTM3U
            #EXT-X-TARGETDURATION:10
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:10.0,
            a.m4s
            #EXTINF:10.0,
            https://other.example/b.m4s
            #EXTINF:5.0,
            c.m4s
            #EXT-X-ENDLIST
            """;

    @Test
    void startsAtTheSegmentWithThePosition() {
        HlsPlaylist p = HlsPlaylist.startingAt(PLAYLIST, SOURCE, 14);
        assertEquals(10, p.startSeconds, 0.001);
        assertEquals("""
                #EXTM3U
                #EXT-X-TARGETDURATION:10
                #EXT-X-MAP:URI="https://media.example/abc/init.mp4"
                #EXTINF:10.0,
                https://other.example/b.m4s
                #EXTINF:5.0,
                https://media.example/abc/c.m4s
                #EXT-X-ENDLIST
                """, p.content);
    }

    @Test
    void keepsAllFromTheBeginning() {
        HlsPlaylist p = HlsPlaylist.startingAt(PLAYLIST, SOURCE, 0);
        assertEquals(0, p.startSeconds, 0.001);
        assertTrue(p.content.contains("/a.m4s"));
    }

    @Test
    void neverDeliversAnEmptyPlaylist() {
        for (double from : new double[] { 24.9, 25, 1000 }) {
            HlsPlaylist p = HlsPlaylist.startingAt(PLAYLIST, SOURCE, from);
            assertEquals(20, p.startSeconds, 0.001);
            assertTrue(p.content.contains("/c.m4s"));
            assertFalse(p.content.contains("/b.m4s"));
        }
    }
}

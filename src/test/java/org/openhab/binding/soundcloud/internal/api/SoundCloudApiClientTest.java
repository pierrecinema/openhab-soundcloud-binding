package org.openhab.binding.soundcloud.internal.api;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.openhab.binding.soundcloud.internal.api.SoundCloudApiClient.WebClientIdException;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTrack;

class SoundCloudApiClientTest {

    private static final String OLD_ID = "a".repeat(32);
    private static final String NEW_ID = "b".repeat(32);

    private final Map<String, String> answers = new LinkedHashMap<>();
    private final List<String> requests = new ArrayList<>();
    private final List<String> renewed = new ArrayList<>();
    private String validId = OLD_ID;

    private final SoundCloudApiClient client = new SoundCloudApiClient(OLD_ID, "token", renewed::add) {
        @Override
        protected String send(String url, String token) throws IOException {
            requests.add(url);
            if (url.contains("client_id=") && !url.endsWith("client_id=" + validId)) {
                throw new SoundCloudApiException(401, "HTTP 401");
            }
            assertEquals(url.startsWith("https://api.soundcloud.com/"), token != null, "token only for the official API");
            for (Map.Entry<String, String> e : answers.entrySet()) {
                if (url.startsWith(e.getKey())) {
                    return e.getValue();
                }
            }
            throw new SoundCloudApiException(404, "HTTP 404");
        }
    };

    private static String transcoding(String url, String protocol, String mime) {
        return "{\"url\":\"https://t/" + url + "\",\"format\":{\"protocol\":\"" + protocol + "\",\"mime_type\":\"" + mime
                + "\"}}";
    }

    private static String track(int id, String... transcodings) {
        return "{\"id\":" + id + ",\"title\":\"T" + id + "\",\"artwork_url\":null,\"user\":null,\"media\":{\"transcodings\":["
                + String.join(",", transcodings) + "]}}";
    }

    @Test
    void renewsTheWebClientId() throws Exception {
        validId = NEW_ID;
        answers.put("https://soundcloud.com/", "[{\"hydratable\":\"apiClient\",\"data\":{\"id\":\"" + NEW_ID + "\"}}]");
        answers.put("https://api-v2.soundcloud.com/tracks/5", track(5));
        assertEquals(5, client.getTrack(5).trackId());
        assertEquals(List.of(NEW_ID), renewed);
        requests.clear();
        client.getTrack(5);
        assertEquals(1, requests.size());
    }

    @Test
    void findsTheWebClientIdInTheScripts() throws Exception {
        validId = NEW_ID;
        answers.put("https://soundcloud.com/", "<script src=\"https://a-v2.sndcdn.com/assets/1-x.js\"></script>"
                + "<script src=\"https://a-v2.sndcdn.com/assets/2-x.js\"></script>");
        answers.put("https://a-v2.sndcdn.com/assets/2-x.js", "nothing");
        answers.put("https://a-v2.sndcdn.com/assets/1-x.js", "{client_id:\"" + NEW_ID + "\"}");
        answers.put("https://api-v2.soundcloud.com/tracks/5", track(5));
        client.getTrack(5);
        assertEquals(List.of(NEW_ID), renewed);
    }

    @Test
    void reportsARejectedIdAndDoesNotRetryAtOnce() {
        validId = NEW_ID;
        answers.put("https://soundcloud.com/", "no id");
        assertThrows(WebClientIdException.class, () -> client.getTrack(5));
        requests.clear();
        assertThrows(WebClientIdException.class, () -> client.getTrack(5));
        assertEquals(1, requests.size());
    }

    @Test
    void searchHidesTracksThatCannotBePlayed() throws Exception {
        answers.put("https://api-v2.soundcloud.com/search/tracks?q=a+%26+b&", "{\"collection\":["
                + track(1, transcoding("1", "ctr-encrypted-hls", "x")) + ","
                + track(2, transcoding("2", "hls", "audio/mpeg")) + "," + track(3) + "]}");
        List<SoundCloudTrack> result = client.searchTracks("a & b");
        assertEquals(1, result.size());
        assertEquals(2, result.get(0).trackId());
        assertEquals("", result.get(0).artist());
    }

    @Test
    void skipsUnavailableAndEncryptedStreams() throws Exception {
        answers.put("https://api-v2.soundcloud.com/tracks/5",
                track(5, transcoding("enc", "cbc-encrypted-hls", "audio/mp4"), transcoding("ogg", "hls", "audio/ogg"),
                        transcoding("gone", "hls", "audio/mpegurl"), transcoding("aac", "hls", "audio/mp4")));
        answers.put("https://t/aac", "{\"url\":\"https://cdn/aac.m3u8\"}");
        answers.put("https://t/ogg", "{\"url\":\"https://cdn/ogg.m3u8\"}");
        answers.put("https://t/enc", "{\"url\":\"https://cdn/enc.m3u8\"}");
        assertEquals("https://cdn/aac.m3u8", client.resolveStream(client.getTrack(5)));

        answers.put("https://api-v2.soundcloud.com/tracks/6", track(6, transcoding("enc", "cbc-encrypted-hls", "x")));
        assertNull(client.resolveStream(client.getTrack(6)));
    }

    @Test
    void readsLikesFeedAndPlaylists() throws Exception {
        String t = "{\"urn\":\"soundcloud:tracks:7\",\"title\":\"Seven\",\"user\":{\"username\":\"U\"},\"access\":\"playable\"}";
        answers.put("https://api.soundcloud.com/me/likes/tracks", "{\"collection\":[" + t + "]}");
        answers.put("https://api.soundcloud.com/me/feed/tracks", "{\"collection\":[{\"origin\":" + t + "},{\"origin\":" + t
                + "},{\"origin\":null}]}");
        answers.put("https://api.soundcloud.com/me/playlists",
                "{\"collection\":[{\"urn\":\"soundcloud:playlists:8\",\"title\":\"Eight\",\"track_count\":3}]}");
        assertEquals(7, client.getLikes().get(0).trackId());
        assertEquals(1, client.getFeed().size());
        assertEquals(8, client.getMyPlaylists().get(0).playlistId());
    }

    @Test
    void loadsPrivatePlaylistsWithTheTokenAndCompletesTracks() throws Exception {
        answers.put("https://api.soundcloud.com/playlists/soundcloud:playlists:9",
                "{\"tracks\":[{\"id\":1,\"title\":\"One\"},{\"id\":2},{\"id\":2}]}");
        answers.put("https://api-v2.soundcloud.com/tracks?ids=2&", "[" + track(2) + "]");
        List<SoundCloudTrack> tracks = client.getPlaylistTracks(9);
        assertEquals(3, tracks.size());
        assertEquals("T2", client.completeTracks(tracks).get(0).title());
    }
}

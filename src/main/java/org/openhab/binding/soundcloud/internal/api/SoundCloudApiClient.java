package org.openhab.binding.soundcloud.internal.api;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudFeedItem;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudPlaylist;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudStreamResponse;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTrack;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTrack.Transcoding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;

/**
 * Calls the web API (api-v2, public data and streams, needs the web client ID) and the official API (data of the user,
 * needs the OAuth token).
 */
@NonNullByDefault
public class SoundCloudApiClient {

    private static final String OFFICIAL_API = "https://api.soundcloud.com";
    private static final String WEB_API = "https://api-v2.soundcloud.com";
    private static final String WEB_SITE = "https://soundcloud.com/";
    private static final int SEARCH_LIMIT = 20;
    private static final int LIST_LIMIT = 50;
    private static final int BULK_LIMIT = 50;
    private static final int MAX_QUEUE = 500;
    private static final long RENEW_INTERVAL = Duration.ofMinutes(5).toMillis();

    private static final Pattern PAGE_CLIENT_ID = Pattern
            .compile("\"hydratable\"\\s*:\\s*\"apiClient\"\\s*,\\s*\"data\"\\s*:\\s*\\{\\s*\"id\"\\s*:\\s*\"(\\w{32})\"");
    private static final Pattern SCRIPT = Pattern.compile("https://a-v2\\.sndcdn\\.com/assets/[^\"]+\\.js");
    private static final Pattern SCRIPT_CLIENT_ID = Pattern.compile("client_id[:=]\"?(\\w{32})");

    private static class Collection<T> {
        @Nullable
        List<@Nullable T> collection;

        List<T> items() {
            List<T> result = new ArrayList<>();
            List<@Nullable T> source = collection;
            if (source != null) {
                source.stream().filter(e -> e != null).forEach(result::add);
            }
            return result;
        }
    }

    private static final Type TRACKS = new TypeToken<Collection<SoundCloudTrack>>() {
    }.getType();
    private static final Type PLAYLISTS = new TypeToken<Collection<SoundCloudPlaylist>>() {
    }.getType();
    private static final Type FEED = new TypeToken<Collection<SoundCloudFeedItem>>() {
    }.getType();
    private static final Type TRACK_LIST = new TypeToken<List<SoundCloudTrack>>() {
    }.getType();

    private final Logger logger = LoggerFactory.getLogger(SoundCloudApiClient.class);
    private final Gson gson = new Gson();
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Consumer<String> onWebClientIdRenewed;
    private volatile String webClientId;
    private volatile String oauthToken;
    private long renewedAt = -RENEW_INTERVAL;

    /** @param onWebClientIdRenewed receives a new web client ID when SoundCloud has replaced the previous one */
    public SoundCloudApiClient(String webClientId, String oauthToken, Consumer<String> onWebClientIdRenewed) {
        this.webClientId = webClientId;
        this.oauthToken = oauthToken;
        this.onWebClientIdRenewed = onWebClientIdRenewed;
    }

    public void setOauthToken(String token) {
        this.oauthToken = token;
    }

    // -------------------------------------------------------------------------
    // Public data (web API)
    // -------------------------------------------------------------------------

    public List<SoundCloudTrack> searchTracks(String query) throws IOException, InterruptedException {
        Collection<SoundCloudTrack> result = parse(
                getWeb("/search/tracks?q=" + encode(query) + "&limit=" + SEARCH_LIMIT, true), TRACKS);
        return result.items().stream().filter(SoundCloudTrack::isPlayable).collect(Collectors.toList());
    }

    public List<SoundCloudPlaylist> searchPlaylists(String query) throws IOException, InterruptedException {
        Collection<SoundCloudPlaylist> result = parse(
                getWeb("/search/playlists?q=" + encode(query) + "&limit=" + SEARCH_LIMIT, true), PLAYLISTS);
        return result.items();
    }

    /** Track with all data needed for {@link #resolveStream} and {@link #resolveProgressive}. */
    public SoundCloudTrack getTrack(long trackId) throws IOException, InterruptedException {
        return parse(getWeb("/tracks/" + trackId, false), SoundCloudTrack.class);
    }

    /** Tracks of a playlist. Most of them have an id only, see {@link #completeTracks}. */
    public List<SoundCloudTrack> getPlaylistTracks(long playlistId) throws IOException, InterruptedException {
        SoundCloudPlaylist playlist;
        try {
            playlist = parse(getWeb("/playlists/" + playlistId, false), SoundCloudPlaylist.class);
        } catch (SoundCloudApiException e) {
            if (!e.isObjectUnavailable()) {
                throw e;
            }
            // private playlists of the user are only available with the OAuth token
            playlist = parse(getOfficial("/playlists/soundcloud:playlists:" + playlistId), SoundCloudPlaylist.class);
        }
        List<SoundCloudTrack> tracks = playlist.tracks;
        return tracks == null ? List.of()
                : tracks.stream().filter(t -> t != null && t.trackId() > 0).limit(MAX_QUEUE)
                        .collect(Collectors.toList());
    }

    /** Loads title, artist and cover of the tracks that have an id only. */
    public List<SoundCloudTrack> completeTracks(List<SoundCloudTrack> tracks) throws IOException, InterruptedException {
        List<String> ids = tracks.stream().filter(t -> t.title == null).map(t -> String.valueOf(t.trackId()))
                .distinct().collect(Collectors.toList());
        List<SoundCloudTrack> result = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += BULK_LIMIT) {
            String part = String.join(",", ids.subList(i, Math.min(ids.size(), i + BULK_LIMIT)));
            List<SoundCloudTrack> loaded = parse(getWeb("/tracks?ids=" + encode(part), false), TRACK_LIST);
            result.addAll(loaded);
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // Data of the user (official API)
    // -------------------------------------------------------------------------

    public List<SoundCloudTrack> getLikes() throws IOException, InterruptedException {
        Collection<SoundCloudTrack> result = parse(
                getOfficial("/me/likes/tracks?limit=" + LIST_LIMIT + "&access=playable&linked_partitioning=true"),
                TRACKS);
        return result.items().stream().filter(t -> t.trackId() > 0 && t.isPlayable()).collect(Collectors.toList());
    }

    /** Tracks posted or reposted by the accounts the user follows. */
    public List<SoundCloudTrack> getFeed() throws IOException, InterruptedException {
        Collection<SoundCloudFeedItem> result = parse(
                getOfficial("/me/feed/tracks?limit=" + LIST_LIMIT + "&access=playable"), FEED);
        List<SoundCloudTrack> tracks = new ArrayList<>();
        LinkedHashSet<Long> seen = new LinkedHashSet<>();
        for (SoundCloudFeedItem item : result.items()) {
            SoundCloudTrack track = item.origin;
            // the same track may be posted and reposted
            if (track != null && track.trackId() > 0 && track.isPlayable() && seen.add(track.trackId())) {
                tracks.add(track);
            }
        }
        return tracks;
    }

    public List<SoundCloudPlaylist> getMyPlaylists() throws IOException, InterruptedException {
        Collection<SoundCloudPlaylist> result = parse(
                getOfficial("/me/playlists?limit=" + LIST_LIMIT + "&show_tracks=false&linked_partitioning=true"),
                PLAYLISTS);
        return result.items();
    }

    // -------------------------------------------------------------------------
    // Streams
    // -------------------------------------------------------------------------

    /** Address of a stream the Chromecast can play (HLS preferred), or null if there is none. */
    public @Nullable String resolveStream(SoundCloudTrack track) throws IOException, InterruptedException {
        String url = resolveFirst(track, "hls");
        return url != null ? url : resolveProgressive(track);
    }

    /** Address of the MP3 file, or null if there is none. */
    public @Nullable String resolveProgressive(SoundCloudTrack track) throws IOException, InterruptedException {
        return resolveFirst(track, "progressive");
    }

    private @Nullable String resolveFirst(SoundCloudTrack track, String protocol)
            throws IOException, InterruptedException {
        for (Transcoding transcoding : candidates(track, protocol)) {
            try {
                String url = parse(getWeb(transcoding.url, false), SoundCloudStreamResponse.class).url;
                if (url != null && !url.isEmpty()) {
                    return url;
                }
            } catch (SoundCloudApiException e) {
                if (!e.isObjectUnavailable()) {
                    throw e;
                }
                logger.debug("Stream {} of track {} is not available: {}", transcoding.mimeType(), track.trackId(),
                        e.getMessage());
            }
        }
        return null;
    }

    /** Unencrypted streams, Ogg/Opus last because not every Chromecast plays it with HLS. */
    static List<Transcoding> candidates(SoundCloudTrack track, String protocol) {
        return track.transcodings().stream().filter(t -> t.url != null && protocol.equals(t.protocol()))
                .sorted(Comparator.comparing((Transcoding t) -> t.mimeType().contains("ogg")))
                .collect(Collectors.toList());
    }

    /** Loads a playlist file from the address that {@link #resolveStream} returned. */
    public String getText(String url) throws IOException, InterruptedException {
        return send(url, null);
    }

    // -------------------------------------------------------------------------
    // Web client ID
    // -------------------------------------------------------------------------

    /**
     * Reads the current web client ID from soundcloud.com. SoundCloud replaces it from time to time.
     *
     * @param rejected the ID that does not work any more
     * @return true if there is another ID now
     */
    private synchronized boolean renewWebClientId(String rejected) {
        if (!rejected.equals(webClientId)) {
            return true; // another request has already renewed it
        }
        long now = System.nanoTime() / 1_000_000;
        if (renewedAt >= 0 && now - renewedAt < RENEW_INTERVAL) {
            return false;
        }
        renewedAt = now;
        try {
            String id = findWebClientId();
            if (id == null || id.equals(rejected)) {
                logger.warn("No new web client ID found on soundcloud.com");
                return false;
            }
            webClientId = id;
            onWebClientIdRenewed.accept(id);
            logger.info("SoundCloud has replaced its web client ID, using the new one");
            return true;
        } catch (IOException e) {
            logger.warn("Cannot read the web client ID from soundcloud.com: {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private @Nullable String findWebClientId() throws IOException, InterruptedException {
        String page = send(WEB_SITE, null);
        String id = extract(PAGE_CLIENT_ID, page);
        if (id != null) {
            return id;
        }
        List<String> scripts = new ArrayList<>();
        Matcher m = SCRIPT.matcher(page);
        while (m.find()) {
            scripts.add(0, m.group()); // the ID is in one of the last scripts
        }
        for (String script : scripts) {
            id = extract(SCRIPT_CLIENT_ID, send(script, null));
            if (id != null) {
                return id;
            }
        }
        return null;
    }

    private static @Nullable String extract(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    // -------------------------------------------------------------------------
    // HTTP
    // -------------------------------------------------------------------------

    /**
     * @param path path of the web API or a complete address of it
     * @param general true if HTTP 403 cannot be caused by a single blocked track
     */
    private String getWeb(String path, boolean general) throws IOException, InterruptedException {
        String url = path.startsWith("https:") ? path : WEB_API + path;
        url += (url.contains("?") ? "&" : "?") + "client_id=";
        String id = webClientId;
        if (id.isBlank() && renewWebClientId(id)) {
            id = webClientId;
        }
        try {
            return send(url + encode(id), null);
        } catch (SoundCloudApiException e) {
            boolean rejected = e.isUnauthorized() || general && e.getStatus() == 403;
            if (!rejected) {
                throw e;
            }
            if (!renewWebClientId(id)) {
                throw new WebClientIdException(e.getStatus());
            }
            return send(url + encode(webClientId), null);
        }
    }

    private String getOfficial(String path) throws IOException, InterruptedException {
        return send(OFFICIAL_API + path, oauthToken);
    }

    /** Sends the request. Overridden by tests. */
    protected String send(String url, @Nullable String token) throws IOException, InterruptedException {
        URI uri = URI.create(url);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("Accept",
                "*/*");
        if (token != null) {
            builder.header("Authorization", "OAuth " + token);
        }
        // without the query, it contains IDs and signatures
        String target = uri.getHost() + uri.getPath();
        logger.debug("GET {}", target);
        HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new SoundCloudApiException(response.statusCode(),
                    "HTTP " + response.statusCode() + " from " + target);
        }
        return response.body();
    }

    private <T> T parse(String json, Class<T> type) throws IOException {
        return parse(json, (Type) type);
    }

    private <T> T parse(String json, Type type) throws IOException {
        try {
            T result = gson.fromJson(json, type);
            if (result == null) {
                throw new IOException("Empty answer from SoundCloud");
            }
            return result;
        } catch (JsonParseException e) {
            throw new IOException("Unexpected answer from SoundCloud: " + e.getMessage(), e);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** SoundCloud rejects the web client ID and no new one was found. */
    public static class WebClientIdException extends SoundCloudApiException {
        private static final long serialVersionUID = 1L;

        public WebClientIdException(int status) {
            super(status, "SoundCloud rejects the web client ID (HTTP " + status + ")");
        }

        @Override
        public boolean isObjectUnavailable() {
            return false;
        }
    }
}

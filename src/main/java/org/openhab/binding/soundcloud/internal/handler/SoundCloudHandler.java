package org.openhab.binding.soundcloud.internal.handler;

import static org.openhab.binding.soundcloud.internal.SoundCloudBindingConstants.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.soundcloud.internal.ChromecastRouter;
import org.openhab.binding.soundcloud.internal.SoundCloudServlets;
import org.openhab.binding.soundcloud.internal.api.SoundCloudApiClient;
import org.openhab.binding.soundcloud.internal.api.SoundCloudApiClient.WebClientIdException;
import org.openhab.binding.soundcloud.internal.api.SoundCloudApiException;
import org.openhab.binding.soundcloud.internal.api.SoundCloudOAuthClient;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudPlaylist;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTokenResponse;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTrack;
import org.openhab.binding.soundcloud.internal.config.SoundCloudConfiguration;
import org.openhab.binding.soundcloud.internal.player.CastMonitor;
import org.openhab.binding.soundcloud.internal.player.HlsPlaylist;
import org.openhab.binding.soundcloud.internal.player.PlayQueue;
import org.openhab.binding.soundcloud.internal.player.PlayQueue.Repeat;
import org.openhab.binding.soundcloud.internal.player.PlaybackClock;
import org.openhab.core.events.EventPublisher;
import org.openhab.core.items.events.ItemEventFactory;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.IncreaseDecreaseType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.PercentType;
import org.openhab.core.library.types.PlayPauseType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.net.NetworkAddressService;
import org.openhab.core.storage.Storage;
import org.openhab.core.storage.StorageService;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatus;
import org.openhab.core.thing.ThingStatusDetail;
import org.openhab.core.thing.binding.BaseThingHandler;
import org.openhab.core.types.Command;
import org.openhab.core.types.RefreshType;
import org.openhab.core.types.State;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/** One SoundCloud account: search, queue and playback on the selected Chromecast. */
@NonNullByDefault
public class SoundCloudHandler extends BaseThingHandler {

    private enum Playback {
        STOPPED,
        PLAYING,
        PAUSED
    }

    private static final String STORAGE_ACCESS = "access_token";
    private static final String STORAGE_REFRESH = "refresh_token";
    private static final String STORAGE_EXPIRES_AT = "expires_at"; // Unix time in seconds
    private static final String STORAGE_CC_TARGET = "chromecast_target";
    private static final String STORAGE_REPEAT = "repeat";
    private static final String STORAGE_SHUFFLE = "shuffle";
    private static final String STORAGE_WEB_ID = "web_client_id";
    /** Configured web client ID that was replaced by {@link #STORAGE_WEB_ID}. */
    private static final String STORAGE_WEB_ID_REPLACES = "web_client_id_replaces";

    private static final String SOURCE_LIKES = "LIKES";
    private static final String SOURCE_FEED = "FEED";
    private static final String SOURCE_PLAYLISTS = "PLAYLISTS";
    private static final String SOURCE_SEARCH = "SEARCH";
    private static final String SOURCE_OFF = "OFF";

    private static final int MAX_REFRESH_RETRIES = 3;
    private static final int MAX_QUEUE_ENTRIES = 50;
    private static final int MP3_BYTES_PER_SECOND = 16000; // 128 kbit/s
    private static final int VOLUME_STEP = 5;

    private final Logger logger = LoggerFactory.getLogger(SoundCloudHandler.class);
    private final SoundCloudOAuthClient oauthClient = new SoundCloudOAuthClient();
    private final Storage<String> storage;
    private final EventPublisher eventPublisher;
    private final NetworkAddressService networkAddressService;
    private final ChromecastRouter router;
    private final SoundCloudServlets servlets;
    private final ScheduledExecutorService executor;
    private final LongSupplier millis;

    private SoundCloudConfiguration config = new SoundCloudConfiguration();
    private volatile boolean active;
    private boolean servletsAcquired;
    private @Nullable String authorizationState;
    private volatile @Nullable SoundCloudApiClient apiClient;
    private volatile boolean webClientIdRejected;
    private @Nullable ScheduledFuture<?> tokenRefreshJob;
    private int refreshRetryCount;

    // Playback, guarded by lock
    private final Object lock = new Object();
    private final PlayQueue queue = new PlayQueue();
    private final PlaybackClock clock;
    private final CastMonitor monitor = new CastMonitor();
    private Playback playback = Playback.STOPPED;
    private @Nullable SoundCloudTrack currentTrack;
    private @Nullable String currentStreamUrl;
    private @Nullable String target;
    /** The queue has ended, play starts it again from the beginning. */
    private boolean queueEnded;
    /** The Chromecast has closed our paused stream, play has to load it again. */
    private boolean reloadOnPlay;
    private @Nullable ScheduledFuture<?> tickJob;
    private @Nullable ScheduledFuture<?> castRetryJob;
    private @Nullable ScheduledFuture<?> castSyncJob;
    private @Nullable State lastCastVolume;
    private @Nullable State lastCastMute;

    // Only the latest request of each kind may change something
    private final AtomicInteger playRequest = new AtomicInteger();
    private final AtomicInteger seekRequest = new AtomicInteger();
    private final AtomicInteger searchRequest = new AtomicInteger();
    private final AtomicInteger browseRequest = new AtomicInteger();

    public SoundCloudHandler(Thing thing, StorageService storageService, EventPublisher eventPublisher,
            NetworkAddressService networkAddressService, ChromecastRouter router, SoundCloudServlets servlets) {
        this(thing, storageService, eventPublisher, networkAddressService, router, servlets, null,
                () -> System.nanoTime() / 1_000_000);
    }

    SoundCloudHandler(Thing thing, StorageService storageService, EventPublisher eventPublisher,
            NetworkAddressService networkAddressService, ChromecastRouter router, SoundCloudServlets servlets,
            @Nullable ScheduledExecutorService executor, LongSupplier millis) {
        super(thing);
        this.storage = storageService.getStorage(thing.getUID().toString());
        this.eventPublisher = eventPublisher;
        this.networkAddressService = networkAddressService;
        this.router = router;
        this.servlets = servlets;
        this.executor = executor != null ? executor : scheduler;
        this.millis = millis;
        this.clock = new PlaybackClock(millis);
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    @Override
    public void initialize() {
        config = getConfigAs(SoundCloudConfiguration.class);
        if (config.clientId.isBlank() || config.clientSecret.isBlank() || config.redirectUri.isBlank()) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "Client ID, client secret and redirect URI are required");
            return;
        }
        active = true;
        webClientIdRejected = false;
        refreshRetryCount = 0;
        servlets.acquire();
        servletsAcquired = true;
        restoreSettings();
        updateStatus(ThingStatus.UNKNOWN);
        castSyncJob = executor.scheduleWithFixedDelay(guarded(this::syncFromChromecast), 2, 2, TimeUnit.SECONDS);
        executor.execute(guarded(this::connect));
    }

    private void restoreSettings() {
        synchronized (lock) {
            String storedTarget = storage.get(STORAGE_CC_TARGET);
            target = storedTarget == null || storedTarget.isBlank() ? null : storedTarget;
            String repeat = storage.get(STORAGE_REPEAT);
            if (repeat != null) {
                queue.setRepeat(Repeat.valueOf(repeat));
            }
            queue.setShuffle("ON".equals(storage.get(STORAGE_SHUFFLE)));
        }
    }

    private void connect() {
        String accessToken = storage.get(STORAGE_ACCESS);
        if (accessToken == null || accessToken.isBlank()) {
            requestAuthorization();
        } else {
            apiClient = createApiClient(currentWebClientId(), accessToken);
            updateStatus(ThingStatus.ONLINE);
            String refreshToken = storage.get(STORAGE_REFRESH);
            if (refreshToken != null && !refreshToken.isBlank()) {
                scheduleTokenRefresh(remainingTokenSeconds());
            }
        }
        refreshChannels();
    }

    protected SoundCloudApiClient createApiClient(String webClientId, String accessToken) {
        return new SoundCloudApiClient(webClientId, accessToken, this::webClientIdRenewed);
    }

    /** The configured web client ID, or the one that replaced it. A changed configuration has priority. */
    private String currentWebClientId() {
        String renewed = storage.get(STORAGE_WEB_ID);
        return renewed != null && config.webClientId.equals(storage.get(STORAGE_WEB_ID_REPLACES)) ? renewed
                : config.webClientId;
    }

    private void webClientIdRenewed(String id) {
        storage.put(STORAGE_WEB_ID, id);
        storage.put(STORAGE_WEB_ID_REPLACES, config.webClientId);
    }

    @Override
    public void dispose() {
        active = false;
        playRequest.incrementAndGet();
        cancel(tokenRefreshJob);
        cancel(castSyncJob);
        tokenRefreshJob = null;
        castSyncJob = null;
        cancelAuthorization();
        synchronized (lock) {
            cancelCastRetry();
            stopTicking();
            clock.reset();
            monitor.reset();
            playback = Playback.STOPPED;
            lastCastVolume = null;
            lastCastMute = null;
        }
        if (servletsAcquired) {
            servletsAcquired = false;
            servlets.release();
        }
        apiClient = null;
    }

    private static void cancel(@Nullable ScheduledFuture<?> job) {
        if (job != null) {
            job.cancel(false);
        }
    }

    /** Skips the task after dispose and keeps repeated tasks alive when one run fails. */
    private Runnable guarded(Runnable task) {
        return () -> {
            if (active) {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    logger.warn("Unexpected error: {}", e.getMessage(), e);
                }
            }
        };
    }

    // -------------------------------------------------------------------------
    // Authorization
    // -------------------------------------------------------------------------

    private void requestAuthorization() {
        cancelAuthorization();
        String state = UUID.randomUUID().toString();
        authorizationState = state;
        servlets.expectAuthorization(state, this::authorize);
        String url = oauthClient.buildAuthorizationUrl(config.clientId, config.redirectUri, state);
        logger.info("SoundCloud authorization required, open in a browser: {}", url);
        updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                "Not authorized. Open in a browser: " + url);
    }

    private void cancelAuthorization() {
        String state = authorizationState;
        if (state != null) {
            servlets.cancelAuthorization(state);
            authorizationState = null;
        }
    }

    /** Exchanges the code for tokens. Returns an error message or null. */
    private @Nullable String authorize(String code) {
        try {
            SoundCloudTokenResponse tokens = oauthClient.exchangeCode(config.clientId, config.clientSecret,
                    config.redirectUri, code);
            cancelAuthorization();
            acceptTokens(tokens);
            logger.info("SoundCloud is authorized");
            return null;
        } catch (IOException e) {
            logger.warn("Authorization failed: {}", e.getMessage());
            return "The authorization failed, please try again. Details are in the openHAB log.";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Interrupted, please try again.";
        }
    }

    private void acceptTokens(SoundCloudTokenResponse tokens) throws IOException {
        if (tokens.accessToken == null || tokens.accessToken.isBlank()) {
            throw new IOException("SoundCloud sent no access token");
        }
        storage.put(STORAGE_ACCESS, tokens.accessToken);
        if (tokens.refreshToken != null && !tokens.refreshToken.isBlank()) {
            storage.put(STORAGE_REFRESH, tokens.refreshToken);
        }
        storage.put(STORAGE_EXPIRES_AT, String.valueOf(System.currentTimeMillis() / 1000 + tokens.expiresIn));
        refreshRetryCount = 0;
        SoundCloudApiClient client = apiClient;
        if (client != null) {
            client.setOauthToken(tokens.accessToken);
        } else {
            apiClient = createApiClient(currentWebClientId(), tokens.accessToken);
        }
        if (!webClientIdRejected) {
            updateStatus(ThingStatus.ONLINE);
        }
        scheduleTokenRefresh(tokens.expiresIn - 60);
    }

    private long remainingTokenSeconds() {
        String stored = storage.get(STORAGE_EXPIRES_AT);
        try {
            return stored == null ? 3480 : Long.parseLong(stored) - System.currentTimeMillis() / 1000 - 60;
        } catch (NumberFormatException e) {
            return 3480;
        }
    }

    private void scheduleTokenRefresh(long seconds) {
        cancel(tokenRefreshJob);
        tokenRefreshJob = executor.schedule(guarded(this::refreshAccessToken), Math.max(seconds, 5),
                TimeUnit.SECONDS);
    }

    private void refreshAccessToken() {
        String refreshToken = storage.get(STORAGE_REFRESH);
        if (refreshToken == null) {
            return;
        }
        try {
            acceptTokens(oauthClient.refreshToken(config.clientId, config.clientSecret, refreshToken));
            logger.debug("OAuth token renewed");
        } catch (SoundCloudApiException e) {
            if (e.getStatus() == 400 || e.isUnauthorized()) {
                logger.warn("SoundCloud rejects the refresh token, a new authorization is required: {}",
                        e.getMessage());
                storage.remove(STORAGE_ACCESS);
                storage.remove(STORAGE_REFRESH);
                storage.remove(STORAGE_EXPIRES_AT);
                requestAuthorization();
            } else {
                retryTokenRefresh(e);
            }
        } catch (IOException e) {
            retryTokenRefresh(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void retryTokenRefresh(IOException e) {
        refreshRetryCount++;
        long delay = refreshRetryCount == 1 ? 60 : refreshRetryCount == 2 ? 300 : 900;
        logger.warn("Cannot renew the OAuth token (attempt {}): {}. Next attempt in {} s", refreshRetryCount,
                e.getMessage(), delay);
        if (refreshRetryCount > MAX_REFRESH_RETRIES) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                    "Cannot renew the OAuth token, next attempt in 15 minutes");
        }
        scheduleTokenRefresh(delay);
    }

    // -------------------------------------------------------------------------
    // Commands
    // -------------------------------------------------------------------------

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        if (command instanceof RefreshType) {
            refreshChannels();
            return;
        }
        String text = command.toString().trim();
        switch (channelUID.getId()) {
            case CHANNEL_SEARCH_QUERY:
                search(text);
                break;
            case CHANNEL_BROWSE_PLAYLIST_QUERY:
                searchPlaylists(text);
                break;
            case CHANNEL_BROWSE_SOURCE:
                browse(text.toUpperCase(Locale.ROOT));
                break;
            case CHANNEL_PLAYBACK_STATE:
                handlePlaybackCommand(text.toUpperCase(Locale.ROOT));
                break;
            case CHANNEL_TRACK_ID:
                playTrack(parseLong(text));
                break;
            case CHANNEL_PLAYLIST_ID:
                playPlaylist(text.toUpperCase(Locale.ROOT));
                break;
            case CHANNEL_QUEUE_ADD:
                addToQueue(parseLong(text));
                break;
            case CHANNEL_QUEUE_INDEX:
                BigDecimal position = parseNumber(text);
                if (position != null && queue.get(position.intValue() - 1) != null) {
                    playIndex(position.intValue() - 1, false);
                }
                break;
            case CHANNEL_CHROMECAST_TARGET:
                selectTarget(text);
                break;
            case CHANNEL_VOLUME:
                handleVolume(command);
                break;
            case CHANNEL_MUTE:
                if (command instanceof OnOffType mute) {
                    router.send(target, ChromecastRouter.CC_MUTE, mute);
                    updateState(CHANNEL_MUTE, mute);
                }
                break;
            case CHANNEL_ELAPSED_TIME:
                BigDecimal seconds = parseNumber(text);
                if (seconds != null) {
                    seek(seconds.intValue());
                }
                break;
            case CHANNEL_REPEAT:
                handleRepeat(text.toUpperCase(Locale.ROOT));
                break;
            case CHANNEL_SHUFFLE:
                queue.setShuffle(command == OnOffType.ON);
                storage.put(STORAGE_SHUFFLE, queue.isShuffle() ? "ON" : "OFF");
                updateQueueChannels();
                break;
            default:
                logger.debug("Channel {} accepts no commands", channelUID.getId());
        }
    }

    private void selectTarget(String item) {
        synchronized (lock) {
            if (!item.equals(target)) {
                // the new device plays our stream only after the next load
                cancelCastRetry();
                monitor.reset();
                reloadOnPlay = playback == Playback.PAUSED;
            }
            target = item;
            lastCastVolume = null;
            lastCastMute = null;
        }
        storage.put(STORAGE_CC_TARGET, item);
        updateState(CHANNEL_CHROMECAST_TARGET, new StringType(item));
        syncFromChromecast();
    }

    private void handleVolume(Command command) {
        PercentType volume;
        if (command instanceof PercentType percent) {
            volume = percent;
        } else if (command instanceof DecimalType number) {
            volume = percent(number.intValue());
        } else if (command instanceof IncreaseDecreaseType && lastCastVolume instanceof PercentType current) {
            int step = command == IncreaseDecreaseType.INCREASE ? VOLUME_STEP : -VOLUME_STEP;
            volume = percent(current.intValue() + step);
        } else {
            return;
        }
        router.send(target, ChromecastRouter.CC_VOLUME, volume);
        updateState(CHANNEL_VOLUME, volume);
    }

    private static PercentType percent(int value) {
        return new PercentType(Math.max(0, Math.min(100, value)));
    }

    private void handleRepeat(String mode) {
        try {
            queue.setRepeat(Repeat.valueOf(mode));
        } catch (IllegalArgumentException e) {
            logger.debug("Unknown repeat mode '{}'", mode);
            return;
        }
        storage.put(STORAGE_REPEAT, mode);
        updateQueueChannels();
    }

    private void handlePlaybackCommand(String command) {
        switch (command) {
            case "PLAY":
                play();
                break;
            case "PAUSE":
                synchronized (lock) {
                    if (playback == Playback.PLAYING) {
                        cancelCastRetry();
                        router.send(target, ChromecastRouter.CC_CONTROL, PlayPauseType.PAUSE);
                        monitor.commandSent(millis.getAsLong());
                        setPaused();
                    }
                }
                break;
            case "STOP":
                playRequest.incrementAndGet();
                synchronized (lock) {
                    if (!CastMonitor.isOtherApp(router.snapshot(target))) {
                        router.send(target, ChromecastRouter.CC_STOP, OnOffType.ON);
                    }
                    setStopped();
                }
                break;
            case "NEXT":
                int next = queue.skip();
                if (next != PlayQueue.NONE) {
                    playIndex(next, false);
                }
                break;
            case "PREVIOUS":
                int previous = queue.previous();
                if (previous != PlayQueue.NONE) {
                    playIndex(previous, false);
                }
                break;
            default:
                logger.debug("Unknown playback command '{}'", command);
        }
    }

    private void play() {
        synchronized (lock) {
            if (playback == Playback.PAUSED) {
                if (reloadOnPlay) {
                    seek((int) clock.seconds());
                } else {
                    router.send(target, ChromecastRouter.CC_CONTROL, PlayPauseType.PLAY);
                    monitor.commandSent(millis.getAsLong());
                    setPlaying();
                }
            } else if (playback == Playback.STOPPED && queue.size() > 0) {
                playIndex(queueEnded ? queue.first() : queue.index(), false);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Search and browse
    // -------------------------------------------------------------------------

    private interface ResultLoader {
        JsonArray load(SoundCloudApiClient client) throws IOException, InterruptedException;
    }

    private void search(String query) {
        loadResults(searchRequest, CHANNEL_SEARCH_RESULTS, "search",
                client -> tracksToJson(client.searchTracks(query)));
    }

    private void searchPlaylists(String query) {
        updateState(CHANNEL_BROWSE_SOURCE, new StringType(SOURCE_SEARCH));
        loadResults(browseRequest, CHANNEL_BROWSE_RESULTS, "playlist search",
                client -> playlistsToJson(client.searchPlaylists(query)));
    }

    private void browse(String source) {
        switch (source) {
            case SOURCE_LIKES:
                loadResults(browseRequest, CHANNEL_BROWSE_RESULTS, "likes", client -> tracksToJson(client.getLikes()));
                break;
            case SOURCE_FEED:
                loadResults(browseRequest, CHANNEL_BROWSE_RESULTS, "feed", client -> tracksToJson(client.getFeed()));
                break;
            case SOURCE_PLAYLISTS:
                loadResults(browseRequest, CHANNEL_BROWSE_RESULTS, "playlists",
                        client -> playlistsToJson(client.getMyPlaylists()));
                break;
            case SOURCE_SEARCH: // filled by the playlist search
            case SOURCE_OFF:
                browseRequest.incrementAndGet();
                updateState(CHANNEL_BROWSE_RESULTS, new StringType("[]"));
                break;
            default:
                logger.debug("Unknown source '{}'", source);
                return;
        }
        updateState(CHANNEL_BROWSE_SOURCE, new StringType(source));
    }

    private void loadResults(AtomicInteger counter, String channel, String name, ResultLoader loader) {
        SoundCloudApiClient client = apiClient;
        if (client == null) {
            return;
        }
        int request = counter.incrementAndGet();
        // never show results of a previous request
        updateState(channel, new StringType("[]"));
        executor.execute(guarded(() -> {
            try {
                JsonArray results = loader.load(client);
                apiWorks();
                if (request == counter.get()) {
                    updateState(channel, new StringType(results.toString()));
                }
            } catch (IOException e) {
                apiFailed("Cannot load " + name, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }

    private static JsonArray tracksToJson(List<SoundCloudTrack> tracks) {
        JsonArray result = new JsonArray();
        tracks.forEach(track -> result.add(toJson(track)));
        return result;
    }

    private static JsonObject toJson(SoundCloudTrack track) {
        JsonObject o = new JsonObject();
        o.addProperty("id", track.trackId());
        o.addProperty("title", track.title());
        o.addProperty("artist", track.artist());
        o.addProperty("artwork", hqArtwork(track.artworkUrl));
        o.addProperty("duration", track.durationSeconds());
        return o;
    }

    private static JsonArray playlistsToJson(List<SoundCloudPlaylist> playlists) {
        JsonArray result = new JsonArray();
        for (SoundCloudPlaylist playlist : playlists) {
            JsonObject o = new JsonObject();
            o.addProperty("id", playlist.playlistId());
            o.addProperty("title", playlist.title());
            o.addProperty("artist", playlist.artist());
            o.addProperty("artwork", hqArtwork(playlist.artwork()));
            o.addProperty("duration", playlist.duration / 1000);
            o.addProperty("tracks", playlist.trackCount);
            result.add(o);
        }
        return result;
    }

    private void apiFailed(String action, IOException e) {
        logger.warn("{}: {}", action, e.getMessage());
        if (e instanceof WebClientIdException) {
            webClientIdRejected = true;
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                    "SoundCloud rejects the web client ID and no new one was found. "
                            + "Enter the current one as Web Client ID, see the documentation.");
        }
    }

    private void apiWorks() {
        if (webClientIdRejected) {
            webClientIdRejected = false;
            updateStatus(ThingStatus.ONLINE);
        }
    }

    // -------------------------------------------------------------------------
    // Loading tracks
    // -------------------------------------------------------------------------

    private void playTrack(long trackId) {
        SoundCloudApiClient client = apiClient;
        if (trackId <= 0 || client == null) {
            return;
        }
        int request = playRequest.incrementAndGet();
        executor.execute(guarded(() -> {
            try {
                SoundCloudTrack track = client.getTrack(trackId);
                String url = client.resolveStream(track);
                apiWorks();
                if (url == null) {
                    logger.warn("Track {} ({}) has no stream a Chromecast can play", trackId, track.title());
                    return;
                }
                synchronized (lock) {
                    if (request == playRequest.get()) {
                        queue.set(List.of(track));
                        startTrack(track, url);
                    }
                }
            } catch (IOException e) {
                apiFailed("Cannot load track " + trackId, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }

    /** @param source ID of a playlist, LIKES or FEED */
    private void playPlaylist(String source) {
        SoundCloudApiClient client = apiClient;
        long playlistId = parseLong(source);
        boolean likes = SOURCE_LIKES.equals(source);
        boolean feed = SOURCE_FEED.equals(source);
        if (client == null || !likes && !feed && playlistId <= 0) {
            return;
        }
        int request = playRequest.incrementAndGet();
        executor.execute(guarded(() -> {
            try {
                List<SoundCloudTrack> tracks = likes ? client.getLikes()
                        : feed ? client.getFeed() : client.getPlaylistTracks(playlistId);
                if (tracks.isEmpty()) {
                    logger.info("Playlist {} is empty", source);
                    return;
                }
                synchronized (lock) {
                    if (request != playRequest.get()) {
                        return;
                    }
                    queue.set(tracks);
                }
                loadFromQueue(client, request, queue.index(), false);
                for (SoundCloudTrack track : client.completeTracks(tracks)) {
                    queue.update(track);
                }
                updateQueueChannels();
            } catch (IOException e) {
                apiFailed("Cannot load playlist " + source, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }

    private void addToQueue(long trackId) {
        SoundCloudApiClient client = apiClient;
        if (trackId <= 0 || client == null) {
            return;
        }
        executor.execute(guarded(() -> {
            try {
                SoundCloudTrack track = client.getTrack(trackId);
                apiWorks();
                if (!track.isPlayable()) {
                    logger.warn("Track {} ({}) has no stream a Chromecast can play", trackId, track.title());
                    return;
                }
                synchronized (lock) {
                    queue.append(track);
                    if (queueEnded) {
                        // continue with the new track, not from the beginning
                        queue.jump(queue.size() - 1);
                        queueEnded = false;
                    }
                }
                updateQueueChannels();
            } catch (IOException e) {
                apiFailed("Cannot add track " + trackId, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }

    /** @param automatic true if the previous track has ended, so nothing plays any more */
    private void playIndex(int index, boolean automatic) {
        SoundCloudApiClient client = apiClient;
        if (client == null) {
            return;
        }
        int request = playRequest.incrementAndGet();
        int previous = queue.index();
        queue.jump(index);
        executor.execute(guarded(() -> {
            if (!loadFromQueue(client, request, index, automatic)) {
                synchronized (lock) {
                    if (request == playRequest.get() && playback != Playback.STOPPED) {
                        queue.jump(previous); // the previous track is still playing
                    }
                }
            }
        }));
    }

    /** Plays a track of the queue. Tracks that cannot be played are skipped. */
    private boolean loadFromQueue(SoundCloudApiClient client, int request, int first, boolean automatic) {
        int index = first;
        int attempts = queue.size();
        while (attempts-- > 0 && request == playRequest.get()) {
            SoundCloudTrack entry = queue.get(index);
            if (entry == null) {
                break;
            }
            try {
                SoundCloudTrack track = client.getTrack(entry.trackId());
                String url = client.resolveStream(track);
                apiWorks();
                if (url != null) {
                    synchronized (lock) {
                        if (request == playRequest.get()) {
                            queue.update(track);
                            queue.jump(index);
                            startTrack(track, url);
                        }
                    }
                    return true;
                }
                logger.warn("Skipping track {} ({}): no stream a Chromecast can play", track.trackId(), track.title());
            } catch (SoundCloudApiException e) {
                if (!e.isObjectUnavailable()) {
                    apiFailed("Cannot load track " + entry.trackId(), e);
                    break;
                }
                logger.warn("Skipping track {}: {}", entry.trackId(), e.getMessage());
            } catch (IOException e) {
                apiFailed("Cannot load track " + entry.trackId(), e);
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            synchronized (lock) {
                if (request != playRequest.get()) {
                    return true;
                }
                queue.jump(index);
                index = queue.skip();
            }
        }
        synchronized (lock) {
            if (automatic && request == playRequest.get()) {
                setStopped();
            }
        }
        return false;
    }

    private void startTrack(SoundCloudTrack track, String streamUrl) {
        seekRequest.incrementAndGet();
        currentTrack = track;
        currentStreamUrl = streamUrl;
        queueEnded = false;
        clock.start(0);
        updateTrackChannels(track, streamUrl);
        updateState(CHANNEL_ELAPSED_TIME, DecimalType.ZERO);
        updateQueueChannels();
        setPlaying();
        sendToChromecast(streamUrl, 0);
    }

    // -------------------------------------------------------------------------
    // Playback state, call with lock
    // -------------------------------------------------------------------------

    private void setPlaying() {
        playback = Playback.PLAYING;
        reloadOnPlay = false;
        clock.resume();
        updateState(CHANNEL_PLAYBACK_STATE, new StringType(playback.name()));
        if (tickJob == null) {
            tickJob = executor.scheduleWithFixedDelay(guarded(this::tick), 1, 1, TimeUnit.SECONDS);
        }
    }

    private void setPaused() {
        playback = Playback.PAUSED;
        clock.pause();
        stopTicking();
        updateState(CHANNEL_PLAYBACK_STATE, new StringType(playback.name()));
    }

    /** The track stays selected, play starts it again. */
    private void setStopped() {
        playback = Playback.STOPPED;
        seekRequest.incrementAndGet();
        cancelCastRetry();
        monitor.reset();
        reloadOnPlay = false;
        clock.reset();
        stopTicking();
        updateState(CHANNEL_PLAYBACK_STATE, new StringType(playback.name()));
        updateState(CHANNEL_ELAPSED_TIME, DecimalType.ZERO);
    }

    private void stopTicking() {
        cancel(tickJob);
        tickJob = null;
    }

    private int durationSeconds() {
        SoundCloudTrack track = currentTrack;
        return track == null ? 0 : track.durationSeconds();
    }

    private void tick() {
        synchronized (lock) {
            if (playback != Playback.PLAYING) {
                return;
            }
            int duration = durationSeconds();
            double seconds = clock.seconds();
            updateState(CHANNEL_ELAPSED_TIME,
                    new DecimalType(duration > 0 ? Math.min((int) seconds, duration) : (int) seconds));
            // The device starts some seconds after our clock, unless the clock follows the device
            int grace = monitor.isLoaded() ? monitor.hasPosition() ? 1 : 4 : 0;
            if (duration > 0 && seconds >= duration + grace) {
                trackEnded();
            }
        }
    }

    private void trackEnded() {
        int next = queue.afterEnd();
        stopTicking();
        clock.pause();
        monitor.reset();
        if (next == PlayQueue.NONE) {
            logger.debug("End of the queue");
            queueEnded = true;
            setStopped();
        } else {
            playIndex(next, true);
        }
    }

    // -------------------------------------------------------------------------
    // Chromecast
    // -------------------------------------------------------------------------

    /**
     * Sends a stream to the selected Chromecast. If its media app is not running, the first command may only start the
     * app, so the stream is sent again when the device does not play after 5 seconds.
     */
    private void sendToChromecast(String url, double streamStart) {
        cancelCastRetry();
        String item = target;
        if (item == null) {
            logger.debug("No Chromecast selected, the stream is not sent");
            return;
        }
        if (!config.playUriItem.isBlank()) {
            eventPublisher.post(ItemEventFactory.createCommandEvent(config.playUriItem, new StringType(url)));
            return;
        }
        monitor.loaded(millis.getAsLong(), streamStart, router.snapshot(item));
        router.send(item, ChromecastRouter.CC_PLAYURI, new StringType(url));
        castRetryJob = executor.schedule(guarded(() -> {
            synchronized (lock) {
                CastMonitor.Snapshot state = router.snapshot(item);
                if (playback == Playback.PLAYING && item.equals(target) && !CastMonitor.mayPlay(state)) {
                    logger.debug("The Chromecast does not play yet, sending the stream again");
                    clock.set(streamStart);
                    monitor.loaded(millis.getAsLong(), streamStart, state);
                    router.send(item, ChromecastRouter.CC_PLAYURI, new StringType(url));
                }
            }
        }), 5, TimeUnit.SECONDS);
    }

    private void cancelCastRetry() {
        cancel(castRetryJob);
        castRetryJob = null;
    }

    /** Takes over volume, mute, position and playback state of the selected Chromecast. */
    private void syncFromChromecast() {
        synchronized (lock) {
            State volume = router.state(target, ChromecastRouter.CC_VOLUME);
            if (volume instanceof PercentType && !volume.equals(lastCastVolume)) {
                lastCastVolume = volume;
                updateState(CHANNEL_VOLUME, volume);
            }
            State mute = router.state(target, ChromecastRouter.CC_MUTE);
            if (mute instanceof OnOffType && !mute.equals(lastCastMute)) {
                lastCastMute = mute;
                updateState(CHANNEL_MUTE, mute);
            }
            if (playback != Playback.STOPPED) {
                syncPlayback();
            }
        }
    }

    private void syncPlayback() {
        boolean playing = playback == Playback.PLAYING;
        CastMonitor.Event event = monitor.update(router.snapshot(target), millis.getAsLong(), playing,
                clock.seconds(), durationSeconds());
        Double position = monitor.takePosition();
        if (position != null) {
            clock.set(position);
            updateState(CHANNEL_ELAPSED_TIME, new DecimalType(position.intValue()));
        }
        switch (event) {
            case PAUSED:
                setPaused();
                break;
            case RESUMED:
                setPlaying();
                break;
            case FINISHED:
                trackEnded();
                break;
            case LOST:
                if (playing) {
                    logger.debug("The Chromecast stopped or plays something else");
                    playRequest.incrementAndGet();
                    setStopped();
                } else {
                    reloadOnPlay = true;
                }
                break;
            default:
                break;
        }
    }

    // -------------------------------------------------------------------------
    // Seek
    // -------------------------------------------------------------------------

    private void seek(int seconds) {
        SoundCloudApiClient client = apiClient;
        SoundCloudTrack track;
        double previous;
        int position;
        int request;
        synchronized (lock) {
            track = currentTrack;
            if (track == null || client == null) {
                return;
            }
            position = Math.max(0, Math.min(seconds, Math.max(0, track.durationSeconds() - 1)));
            previous = clock.seconds();
            clock.set(position);
            updateState(CHANNEL_ELAPSED_TIME, new DecimalType(position));
            request = seekRequest.incrementAndGet();
        }
        SoundCloudTrack seekTrack = track;
        executor.execute(guarded(() -> {
            try {
                SeekStream stream = prepareSeek(client, seekTrack.trackId(), position);
                synchronized (lock) {
                    if (request != seekRequest.get()) {
                        return; // another seek, track or stop in the meantime
                    }
                    clock.start(stream.start());
                    setPlaying();
                    sendToChromecast(stream.url(), stream.start());
                }
            } catch (IOException | IllegalArgumentException e) {
                synchronized (lock) {
                    if (request == seekRequest.get()) {
                        clock.set(playback == Playback.STOPPED ? 0 : previous);
                        updateState(CHANNEL_ELAPSED_TIME, new DecimalType((int) clock.seconds()));
                    }
                }
                logger.warn("Cannot seek in track {}: {}", seekTrack.trackId(), e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }

    private record SeekStream(String url, double start) {
    }

    /** Stream addresses expire after some time, so every seek asks for new ones. */
    private SeekStream prepareSeek(SoundCloudApiClient client, long trackId, int position)
            throws IOException, InterruptedException {
        SoundCloudTrack track = client.getTrack(trackId);
        if (position > 0) {
            String mp3 = client.resolveProgressive(track);
            if (mp3 != null) {
                return new SeekStream(
                        proxyOrigin() + servlets.publishMp3(mp3, (long) position * MP3_BYTES_PER_SECOND), position);
            }
        }
        String url = client.resolveStream(track);
        if (url == null) {
            throw new IOException("no stream a Chromecast can play");
        }
        if (position == 0) {
            return new SeekStream(url, 0);
        }
        HlsPlaylist playlist = HlsPlaylist.startingAt(client.getText(url), URI.create(url), position);
        return new SeekStream(proxyOrigin() + servlets.publishPlaylist(playlist.content), playlist.startSeconds);
    }

    /** Address under which the Chromecast reaches openHAB: that of the redirect URI, but never localhost. */
    private String proxyOrigin() {
        String scheme = "http";
        String host = null;
        int port = 8080;
        try {
            URI uri = URI.create(config.redirectUri);
            host = uri.getHost();
            if (host != null) {
                scheme = uri.getScheme();
                port = uri.getPort();
            }
        } catch (IllegalArgumentException e) {
            logger.debug("Redirect URI is no valid address: {}", e.getMessage());
        }
        if (host == null || "localhost".equalsIgnoreCase(host) || host.startsWith("127.")) {
            String ip = networkAddressService.getPrimaryIpv4HostAddress();
            host = ip != null ? ip : "localhost";
        }
        return scheme + "://" + host + (port > 0 ? ":" + port : "");
    }

    // -------------------------------------------------------------------------
    // Channel updates
    // -------------------------------------------------------------------------

    private void updateTrackChannels(SoundCloudTrack track, String streamUrl) {
        updateState(CHANNEL_TRACK_ID, new StringType(String.valueOf(track.trackId())));
        updateState(CHANNEL_TITLE, new StringType(track.title()));
        updateState(CHANNEL_ARTIST, new StringType(track.artist()));
        updateState(CHANNEL_ARTWORK_URL, new StringType(hqArtwork(track.artworkUrl)));
        updateState(CHANNEL_DURATION, new DecimalType(track.durationSeconds()));
        updateState(CHANNEL_STREAM_URL, new StringType(streamUrl));
    }

    private void updateQueueChannels() {
        updateState(CHANNEL_QUEUE_INDEX, new DecimalType(queue.index() + 1));
        updateState(CHANNEL_QUEUE_SIZE, new DecimalType(queue.size()));
        updateState(CHANNEL_REPEAT, new StringType(queue.getRepeat().name()));
        updateState(CHANNEL_SHUFFLE, OnOffType.from(queue.isShuffle()));
        JsonArray entries = new JsonArray();
        for (int index : queue.upcoming(MAX_QUEUE_ENTRIES)) {
            SoundCloudTrack track = queue.get(index);
            if (track != null) {
                JsonObject o = toJson(track);
                o.addProperty("position", index + 1);
                o.addProperty("current", index == queue.index());
                entries.add(o);
            }
        }
        updateState(CHANNEL_QUEUE, new StringType(entries.toString()));
    }

    private void refreshChannels() {
        synchronized (lock) {
            SoundCloudTrack track = currentTrack;
            String streamUrl = currentStreamUrl;
            if (track != null && streamUrl != null) {
                updateTrackChannels(track, streamUrl);
            }
            updateState(CHANNEL_PLAYBACK_STATE, new StringType(playback.name()));
            updateState(CHANNEL_ELAPSED_TIME, new DecimalType((int) clock.seconds()));
            String item = target;
            if (item != null) {
                updateState(CHANNEL_CHROMECAST_TARGET, new StringType(item));
            }
            // send volume and mute again
            lastCastVolume = null;
            lastCastMute = null;
        }
        updateQueueChannels();
        syncFromChromecast();
    }

    private static String hqArtwork(@Nullable String url) {
        return url == null ? "" : url.replace("-large.", "-t500x500.");
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Number of a command, with or without unit ("30", "30.0", "30 s"). */
    private static @Nullable BigDecimal parseNumber(String value) {
        try {
            return new BigDecimal(value.split(" ")[0]);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}

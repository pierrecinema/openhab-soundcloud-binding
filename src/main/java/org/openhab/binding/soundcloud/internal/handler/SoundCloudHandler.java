package org.openhab.binding.soundcloud.internal.handler;

import static org.openhab.binding.soundcloud.internal.SoundCloudBindingConstants.*;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.soundcloud.internal.ChromecastRouter;
import org.openhab.binding.soundcloud.internal.SoundCloudCallbackServlet;
import org.openhab.binding.soundcloud.internal.SoundCloudSeekServlet;
import org.openhab.binding.soundcloud.internal.api.SoundCloudApiClient;
import org.openhab.binding.soundcloud.internal.api.SoundCloudOAuthClient;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudPlaylist;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTokenResponse;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTrack;
import org.openhab.binding.soundcloud.internal.config.SoundCloudConfiguration;
import org.openhab.core.events.EventPublisher;
import org.openhab.core.items.events.ItemEventFactory;
import org.openhab.core.library.types.DecimalType;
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
import org.osgi.service.http.HttpService;
import org.osgi.service.http.NamespaceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

@NonNullByDefault
public class SoundCloudHandler extends BaseThingHandler {

    private static final String CALLBACK_PATH      = "/soundcloud/callback";
    private static final String SEEK_PATH          = "/soundcloud/seek";
    private static final String STORAGE_ACCESS     = "access_token";
    private static final String STORAGE_REFRESH    = "refresh_token";
    private static final String STORAGE_EXPIRES_AT = "expires_at"; // Unix-Timestamp (Sekunden)
    private static final String STORAGE_CC_TARGET  = "chromecast_target";

    private final Logger logger = LoggerFactory.getLogger(SoundCloudHandler.class);
    private final SoundCloudOAuthClient oauthClient = new SoundCloudOAuthClient();
    private final Storage<String> storage;
    private final HttpService httpService;
    private final EventPublisher eventPublisher;
    private final NetworkAddressService networkAddressService;
    private final ChromecastRouter router;
    private @Nullable ScheduledFuture<?> castRetryJob;
    private @Nullable ScheduledFuture<?> castSyncJob;
    private @Nullable State lastCastVolume;
    private @Nullable State lastCastMute;
    private @Nullable SoundCloudApiClient apiClient;
    private @Nullable SoundCloudTrack currentTrack;
    private @Nullable String currentStreamUrl;
    private @Nullable String currentProgressiveUrl;
    private @Nullable ScheduledFuture<?> tokenRefreshJob;
    private @Nullable ScheduledFuture<?> progressJob;
    private boolean servletRegistered = false;
    private boolean seekServletRegistered = false;
    private @Nullable String currentChromecastTarget;
    private String playbackState = "STOPPED";
    private final AtomicInteger searchGeneration = new AtomicInteger(0);
    private int refreshRetryCount = 0;
    private static final int MAX_REFRESH_RETRIES = 3;
    private volatile int elapsedSeconds = 0;
    private int trackDurationSeconds = 0;

    // Queue / playback mode state
    private List<SoundCloudTrack> currentQueue = new ArrayList<>();
    private int currentQueueIndex = -1;
    private boolean shuffleEnabled = false;
    private String repeatMode = "OFF"; // OFF, TRACK, PLAYLIST
    private List<Integer> shuffleOrder = new ArrayList<>();

    public SoundCloudHandler(Thing thing, StorageService storageService, HttpService httpService,
            EventPublisher eventPublisher, NetworkAddressService networkAddressService, ChromecastRouter router) {
        super(thing);
        this.storage = storageService.getStorage(thing.getUID().toString());
        this.httpService = httpService;
        this.eventPublisher = eventPublisher;
        this.networkAddressService = networkAddressService;
        this.router = router;
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    @Override
    public void initialize() {
        SoundCloudConfiguration config = getConfigAs(SoundCloudConfiguration.class);

        if (config.clientId.isBlank() || config.clientSecret.isBlank() || config.redirectUri.isBlank()) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "Client ID, Client Secret und Redirect URI sind erforderlich");
            return;
        }

        String storedTarget = storage.get(STORAGE_CC_TARGET);
        if (storedTarget != null && !storedTarget.isBlank()) {
            currentChromecastTarget = storedTarget;
        }
        registerSeekServlet();
        castSyncJob = scheduler.scheduleWithFixedDelay(this::syncFromChromecast, 2, 2, TimeUnit.SECONDS);
        updateStatus(ThingStatus.UNKNOWN);
        scheduler.execute(() -> initOAuth(config));
    }

    private void initOAuth(SoundCloudConfiguration config) {
        String storedAccess  = storage.get(STORAGE_ACCESS);
        String storedRefresh = storage.get(STORAGE_REFRESH);

        if (storedAccess != null && !storedAccess.isBlank()) {
            logger.debug("Gespeicherten OAuth-Token verwenden");
            startWithToken(config, storedAccess, storedRefresh);
            return;
        }

        // No tokens — register servlet and show auth URL
        registerServlet(config);
    }

    private void registerServlet(SoundCloudConfiguration config) {
        if (servletRegistered) return;
        try {
            httpService.registerServlet(CALLBACK_PATH,
                    new SoundCloudCallbackServlet(code -> onCodeReceived(config, code)),
                    null, null);
            servletRegistered = true;
            String authUrl = oauthClient.buildAuthorizationUrl(config.clientId, config.redirectUri);
            logger.info("SoundCloud Autorisierung erforderlich — öffne im Browser: {}", authUrl);
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "Nicht autorisiert. Öffne im Browser: " + authUrl);
        } catch (NamespaceException e) {
            // Servlet already registered (e.g. from a previous init) — just show URL
            servletRegistered = true;
            String authUrl = oauthClient.buildAuthorizationUrl(config.clientId, config.redirectUri);
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.CONFIGURATION_ERROR,
                    "Nicht autorisiert. Öffne im Browser: " + authUrl);
        } catch (Exception e) {
            updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                    "Servlet-Registrierung fehlgeschlagen: " + e.getMessage());
        }
    }

    private void unregisterServlet() {
        if (servletRegistered) {
            try {
                httpService.unregister(CALLBACK_PATH);
            } catch (Exception e) {
                logger.debug("Servlet-Deregistrierung: {}", e.getMessage());
            }
            servletRegistered = false;
        }
    }

    private void registerSeekServlet() {
        if (seekServletRegistered) return;
        try {
            httpService.registerServlet(SEEK_PATH, new SoundCloudSeekServlet(), null, null);
            seekServletRegistered = true;
            logger.debug("Seek-Servlet registriert unter {}", SEEK_PATH);
        } catch (NamespaceException e) {
            seekServletRegistered = true; // bereits registriert
        } catch (Exception e) {
            logger.warn("Seek-Servlet konnte nicht registriert werden: {}", e.getMessage());
        }
    }

    private void unregisterSeekServlet() {
        if (seekServletRegistered) {
            try {
                httpService.unregister(SEEK_PATH);
            } catch (Exception e) {
                logger.debug("Seek-Servlet-Deregistrierung: {}", e.getMessage());
            }
            seekServletRegistered = false;
        }
    }

    private void onCodeReceived(SoundCloudConfiguration config, String code) {
        unregisterServlet();
        try {
            SoundCloudTokenResponse tokens = oauthClient.exchangeCode(
                    config.clientId, config.clientSecret, config.redirectUri, code);
            saveTokens(tokens);
            apiClient = new SoundCloudApiClient(config.clientId, config.webClientId, tokens.accessToken);
            updateStatus(ThingStatus.ONLINE);
            scheduleTokenRefresh(config, tokens.expiresIn);
            logger.info("SoundCloud erfolgreich autorisiert");
        } catch (Exception e) {
            logger.warn("Token-Austausch fehlgeschlagen: {}", e.getMessage());
            // registerServlet setzt den Status bereits mit der Auth-URL;
            // kein zweites updateStatus, das die URL überschreiben würde.
            registerServlet(config);
        }
    }

    private void startWithToken(SoundCloudConfiguration config, String accessToken,
            @Nullable String refreshToken) {
        apiClient = new SoundCloudApiClient(config.clientId, config.webClientId, accessToken);
        updateStatus(ThingStatus.ONLINE);
        if (refreshToken != null && !refreshToken.isBlank()) {
            scheduleTokenRefresh(config, remainingTokenSeconds());
        }
        logger.debug("Gespeicherten OAuth-Token geladen — Refresh-Planung läuft");
    }

    /** Speichert Access-Token, Refresh-Token und berechneten Ablaufzeitpunkt. */
    private void saveTokens(SoundCloudTokenResponse tokens) {
        storage.put(STORAGE_ACCESS, tokens.accessToken);
        if (tokens.refreshToken != null && !tokens.refreshToken.isBlank()) {
            storage.put(STORAGE_REFRESH, tokens.refreshToken);
        }
        long expiresAt = System.currentTimeMillis() / 1000L + tokens.expiresIn;
        storage.put(STORAGE_EXPIRES_AT, String.valueOf(expiresAt));
        logger.debug("Tokens gespeichert, läuft ab in {}s (um {})", tokens.expiresIn, expiresAt);
    }

    /**
     * Berechnet die verbleibende Gültigkeit des gespeicherten Access-Tokens.
     * Gibt mindestens 60 Sekunden zurück (sofortiger Refresh wenn Token fast/schon abgelaufen).
     */
    private long remainingTokenSeconds() {
        String stored = storage.get(STORAGE_EXPIRES_AT);
        if (stored == null) return 3540; // kein Zeitstempel → konservativ 59 min
        try {
            long expiresAt = Long.parseLong(stored);
            long remaining = expiresAt - System.currentTimeMillis() / 1000L;
            if (remaining <= 120) {
                logger.info("Token läuft in {}s ab — sofortiger Refresh", remaining);
                return 60; // fast abgelaufen → sofort refreshen
            }
            logger.debug("Token läuft in {}s ab — Refresh in {}s geplant", remaining, remaining - 60);
            return remaining - 60; // 60s Puffer vor Ablauf
        } catch (NumberFormatException e) {
            return 3540;
        }
    }

    private void scheduleTokenRefresh(SoundCloudConfiguration config, long expiresIn) {
        ScheduledFuture<?> existing = tokenRefreshJob;
        if (existing != null) existing.cancel(false);
        long delay = Math.max(expiresIn - 60, 60);
        tokenRefreshJob = scheduler.schedule(() -> {
            String stored = storage.get(STORAGE_REFRESH);
            if (stored != null) refreshAccessToken(config, stored);
        }, delay, TimeUnit.SECONDS);
    }

    private void refreshAccessToken(SoundCloudConfiguration config, String refreshToken) {
        try {
            SoundCloudTokenResponse tokens = oauthClient.refreshToken(
                    config.clientId, config.clientSecret, refreshToken);
            saveTokens(tokens);
            refreshRetryCount = 0;
            SoundCloudApiClient client = apiClient;
            if (client != null) {
                client.setOauthToken(tokens.accessToken);
            } else {
                apiClient = new SoundCloudApiClient(config.clientId, config.webClientId, tokens.accessToken);
            }
            updateStatus(ThingStatus.ONLINE);
            scheduleTokenRefresh(config, tokens.expiresIn);
            logger.info("OAuth-Token erfolgreich erneuert");
        } catch (Exception e) {
            boolean isTokenInvalid = e.getMessage() != null && e.getMessage().contains("HTTP 400");

            if (!isTokenInvalid && refreshRetryCount < MAX_REFRESH_RETRIES) {
                // Netzwerkfehler oder temporärer SoundCloud-Fehler → retry mit Backoff
                refreshRetryCount++;
                long retryDelay = refreshRetryCount == 1 ? 60 : refreshRetryCount == 2 ? 300 : 900;
                logger.warn("Token-Refresh fehlgeschlagen (Versuch {}/{}): {} — retry in {}s",
                        refreshRetryCount, MAX_REFRESH_RETRIES, e.getMessage(), retryDelay);
                scheduleTokenRefresh(config, retryDelay);
                return;
            }

            refreshRetryCount = 0;

            if (isTokenInvalid) {
                // HTTP 400 = Refresh-Token wurde von SoundCloud widerrufen → Neu-Autorisierung nötig
                logger.warn("Refresh-Token ungültig (HTTP 400) — Neu-Autorisierung erforderlich");
                storage.remove(STORAGE_ACCESS);
                storage.remove(STORAGE_REFRESH);
                storage.remove(STORAGE_EXPIRES_AT);
                registerServlet(config);
            } else {
                // Alle Retries aufgebraucht, aber kein HTTP 400 → Netzwerkproblem oder temporärer SoundCloud-Fehler
                // Token bleibt erhalten — nächster Versuch in 15 Minuten
                logger.warn("Token-Refresh nach {} Versuchen fehlgeschlagen ({}). "
                        + "Token bleibt gespeichert — nächster Versuch in 15 Minuten",
                        MAX_REFRESH_RETRIES, e.getMessage());
                updateStatus(ThingStatus.OFFLINE, ThingStatusDetail.COMMUNICATION_ERROR,
                        "Token-Refresh fehlgeschlagen — nächster Versuch in 15 Minuten");
                scheduleTokenRefresh(config, 900);
            }
        }
    }

    @Override
    public void dispose() {
        unregisterServlet();
        unregisterSeekServlet();
        ScheduledFuture<?> job = tokenRefreshJob;
        if (job != null) {
            job.cancel(true);
            tokenRefreshJob = null;
        }
        stopProgressTimer();
        ScheduledFuture<?> sync = castSyncJob;
        if (sync != null) {
            sync.cancel(true);
            castSyncJob = null;
        }
        ScheduledFuture<?> retry = castRetryJob;
        if (retry != null) {
            retry.cancel(true);
            castRetryJob = null;
        }
        apiClient = null;
    }

    private void startProgressTimer() {
        stopProgressTimer();
        progressJob = scheduler.scheduleWithFixedDelay(() -> {
            elapsedSeconds++;
            updateState(CHANNEL_ELAPSED_TIME, new DecimalType(elapsedSeconds));
            if (trackDurationSeconds > 0 && elapsedSeconds >= trackDurationSeconds) {
                stopProgressTimer();
                handleNext();
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private void stopProgressTimer() {
        ScheduledFuture<?> job = progressJob;
        if (job != null) {
            job.cancel(false);
            progressJob = null;
        }
    }

    private void resetProgress() {
        stopProgressTimer();
        elapsedSeconds = 0;
        updateState(CHANNEL_ELAPSED_TIME, new DecimalType(0));
    }

    // -------------------------------------------------------------------------
    // Command handling
    // -------------------------------------------------------------------------

    @Override
    public void handleCommand(ChannelUID channelUID, Command command) {
        if (command instanceof RefreshType) {
            refreshChannels();
            return;
        }
        switch (channelUID.getId()) {
            case CHANNEL_SEARCH_QUERY:
                search(command.toString());
                break;
            case CHANNEL_PLAYBACK_STATE:
                handlePlaybackCommand(command.toString().toUpperCase());
                break;
            case CHANNEL_TRACK_ID:
                loadTrack(parseLong(command.toString()));
                break;
            case CHANNEL_PLAYLIST_ID:
                loadPlaylist(parseLong(command.toString()));
                break;
            case CHANNEL_CHROMECAST_TARGET:
                currentChromecastTarget = command.toString();
                storage.put(STORAGE_CC_TARGET, currentChromecastTarget);
                updateState(CHANNEL_CHROMECAST_TARGET, new StringType(command.toString()));
                lastCastVolume = null;
                lastCastMute = null;
                syncFromChromecast();
                break;
            case CHANNEL_VOLUME:
                if (command instanceof PercentType) {
                    router.send(currentChromecastTarget, ChromecastRouter.CC_VOLUME, command);
                    updateState(CHANNEL_VOLUME, (PercentType) command);
                } else if (command instanceof DecimalType) {
                    PercentType pct = new PercentType(((DecimalType) command).toBigDecimal());
                    router.send(currentChromecastTarget, ChromecastRouter.CC_VOLUME, pct);
                    updateState(CHANNEL_VOLUME, pct);
                }
                break;
            case CHANNEL_MUTE:
                if (command instanceof OnOffType) {
                    router.send(currentChromecastTarget, ChromecastRouter.CC_MUTE, command);
                    updateState(CHANNEL_MUTE, (OnOffType) command);
                }
                break;
            case CHANNEL_ELAPSED_TIME:
                handleSeek(command.toString());
                break;
            case CHANNEL_REPEAT:
                handleRepeatCommand(command.toString().toUpperCase());
                break;
            case CHANNEL_SHUFFLE:
                handleShuffleCommand(command.toString().toUpperCase());
                break;
            default:
                logger.debug("Kein Handler für Channel {}", channelUID.getId());
        }
    }

    // -------------------------------------------------------------------------
    // Player actions
    // -------------------------------------------------------------------------

    public void search(String query) {
        SoundCloudApiClient client = apiClient;
        if (client == null) return;
        // Neue Generation: überholt eine eventuell noch laufende ältere Suche
        int gen = searchGeneration.incrementAndGet();
        // Alte Ergebnisse sofort leeren, damit nie veraltete Results stehen bleiben
        updateState(CHANNEL_SEARCH_RESULTS, new StringType("[]"));
        scheduler.submit(() -> {
            try {
                List<SoundCloudTrack> tracks = client.searchTracks(query);
                // Verwerfen falls zwischenzeitlich eine neuere Suche gestartet wurde
                if (gen != searchGeneration.get()) {
                    logger.debug("Suche '{}' überholt durch neuere Anfrage — verworfen", query);
                    return;
                }
                JsonArray arr = new JsonArray();
                for (SoundCloudTrack t : tracks) {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", t.id);
                    o.addProperty("title", t.title != null ? t.title : "");
                    o.addProperty("artist", t.user != null && t.user.username != null ? t.user.username : "");
                    o.addProperty("artwork", hqArtwork(t.artworkUrl));
                    o.addProperty("duration", t.duration / 1000);
                    arr.add(o);
                }
                updateState(CHANNEL_SEARCH_RESULTS, new StringType(arr.toString()));
            } catch (Exception e) {
                logger.warn("Suche '{}' fehlgeschlagen: {}", query, e.getMessage());
                // Ergebnisse wurden bereits geleert — kein Rückfall auf alte Results
            }
        });
    }

    public void loadTrack(long trackId) {
        if (trackId <= 0) return;
        SoundCloudApiClient client = apiClient;
        if (client == null) return;
        scheduler.submit(() -> {
            try {
                SoundCloudTrack track = client.getTrackV2(trackId);
                // Single-Track-Queue aufbauen
                currentQueue = new ArrayList<>();
                currentQueue.add(track);
                currentQueueIndex = 0;
                shuffleOrder.clear();
                playTrackInternal(client, track, 0);
            } catch (Exception e) {
                logger.warn("Track {} konnte nicht geladen werden: {}", trackId, e.getMessage());
            }
        });
    }

    public void loadPlaylist(long playlistId) {
        if (playlistId <= 0) return;
        SoundCloudApiClient client = apiClient;
        if (client == null) return;
        scheduler.submit(() -> {
            try {
                SoundCloudPlaylist playlist = client.getPlaylist(playlistId);
                if (playlist.tracks.isEmpty()) return;
                currentQueue = new ArrayList<>(playlist.tracks);
                currentQueueIndex = 0;
                if (shuffleEnabled) {
                    buildShuffleOrder();
                    loadTrackFromQueue(shuffleOrder.get(0));
                } else {
                    loadTrackFromQueue(0);
                }
                logger.info("Playlist {} geladen: {} Tracks", playlistId, currentQueue.size());
            } catch (Exception e) {
                logger.warn("Playlist {} konnte nicht geladen werden: {}", playlistId, e.getMessage());
            }
        });
    }

    private void loadTrackFromQueue(int index) {
        if (index < 0 || index >= currentQueue.size()) return;
        SoundCloudTrack queueTrack = currentQueue.get(index);
        currentQueueIndex = index;
        SoundCloudApiClient client = apiClient;
        if (client == null) return;
        scheduler.submit(() -> {
            try {
                SoundCloudTrack track = client.getTrackV2(queueTrack.id);
                currentQueue.set(index, track); // aktualisierte Metadaten speichern
                playTrackInternal(client, track, index);
            } catch (Exception e) {
                logger.warn("Queue-Track {} konnte nicht geladen werden: {}", queueTrack.id, e.getMessage());
            }
        });
    }

    private void playTrackInternal(SoundCloudApiClient client, SoundCloudTrack track, int queueIndex) {
        try {
            String streamUrl = client.resolveStreamUrlV2(track);
            if (streamUrl == null) {
                logger.warn("Kein Stream-URL für Track {} ({})", track.id, track.title);
                return;
            }
            currentTrack = track;
            currentStreamUrl = streamUrl;
            currentQueueIndex = queueIndex;
            try {
                currentProgressiveUrl = client.resolveProgressiveUrlV2(track);
            } catch (Exception e) {
                logger.debug("Progressive URL nicht verfügbar: {}", e.getMessage());
                currentProgressiveUrl = null;
            }
            playbackState = "PLAYING";
            trackDurationSeconds = (int) (track.duration / 1000);
            applyTrackToChannels(track, streamUrl);
            updateQueueChannels();
            resetProgress();
            startProgressTimer();
            sendToChromecast(streamUrl);
        } catch (Exception e) {
            logger.warn("playTrackInternal für Track {} fehlgeschlagen: {}", track.id, e.getMessage());
        }
    }

    /**
     * Schickt eine Stream-URL an den gewählten Chromecast. Läuft dort noch keine Cast-App, startet der
     * erste Befehl nur die App und die URL geht verloren — daher nach 5 s prüfen und einmal wiederholen.
     * Ist {@code playUriItem} gesetzt, geht die URL stattdessen an dieses Item (Legacy-Router-Regel).
     */
    private void sendToChromecast(String url) {
        String target = currentChromecastTarget;
        if (target == null || target.isBlank()) {
            logger.debug("Kein Chromecast-Ziel gewählt — Stream wird nicht gesendet");
            return;
        }
        String playUriItem = getConfigAs(SoundCloudConfiguration.class).playUriItem;
        if (!playUriItem.isBlank()) {
            eventPublisher.post(ItemEventFactory.createCommandEvent(playUriItem, new StringType(url)));
            return;
        }
        if (!router.send(target, ChromecastRouter.CC_PLAYURI, new StringType(url))) {
            logger.warn("Chromecast-Ziel '{}' ist kein verlinktes Play-URI-Item", target);
            return;
        }
        ScheduledFuture<?> previous = castRetryJob;
        if (previous != null) {
            previous.cancel(false);
        }
        castRetryJob = scheduler.schedule(() -> {
            State control = router.state(target, ChromecastRouter.CC_CONTROL);
            if (control != null && control != PlayPauseType.PLAY) {
                logger.info("Chromecast spielt nicht — Stream-URL erneut gesendet");
                router.send(target, ChromecastRouter.CC_PLAYURI, new StringType(url));
            }
        }, 5, TimeUnit.SECONDS);
    }

    /** Übernimmt Lautstärke und Stumm des gewählten Chromecasts in die eigenen Channels. */
    private void syncFromChromecast() {
        String target = currentChromecastTarget;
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
    }

    private void handleNext() {
        if (currentQueue.isEmpty()) return;
        if ("TRACK".equals(repeatMode)) {
            loadTrackFromQueue(currentQueueIndex);
            return;
        }
        int nextIndex;
        if (shuffleEnabled && !shuffleOrder.isEmpty()) {
            int currentShufflePos = shuffleOrder.indexOf(currentQueueIndex);
            int nextShufflePos = currentShufflePos + 1;
            if (nextShufflePos >= shuffleOrder.size()) {
                if ("PLAYLIST".equals(repeatMode)) {
                    nextShufflePos = 0;
                } else {
                    logger.debug("Queue-Ende erreicht (Shuffle, kein Repeat)");
                    return;
                }
            }
            nextIndex = shuffleOrder.get(nextShufflePos);
        } else {
            nextIndex = currentQueueIndex + 1;
            if (nextIndex >= currentQueue.size()) {
                if ("PLAYLIST".equals(repeatMode)) {
                    nextIndex = 0;
                } else {
                    logger.debug("Queue-Ende erreicht (kein Repeat)");
                    return;
                }
            }
        }
        logger.info("Nächster Track: Queue-Index {} → {}", currentQueueIndex, nextIndex);
        loadTrackFromQueue(nextIndex);
    }

    private void handlePrevious() {
        if (currentQueue.isEmpty()) return;
        // Mehr als 3 Sekunden gespielt → zum Anfang des aktuellen Tracks
        if (elapsedSeconds > 3 && currentQueue.size() == 1) {
            handleSeek("0");
            return;
        }
        if ("TRACK".equals(repeatMode)) {
            loadTrackFromQueue(currentQueueIndex);
            return;
        }
        int prevIndex;
        if (shuffleEnabled && !shuffleOrder.isEmpty()) {
            int currentShufflePos = shuffleOrder.indexOf(currentQueueIndex);
            int prevShufflePos = currentShufflePos - 1;
            if (prevShufflePos < 0) {
                prevShufflePos = "PLAYLIST".equals(repeatMode) ? shuffleOrder.size() - 1 : 0;
            }
            prevIndex = shuffleOrder.get(prevShufflePos);
        } else {
            prevIndex = currentQueueIndex - 1;
            if (prevIndex < 0) {
                prevIndex = "PLAYLIST".equals(repeatMode) ? currentQueue.size() - 1 : 0;
            }
        }
        logger.info("Vorheriger Track: Queue-Index {} → {}", currentQueueIndex, prevIndex);
        loadTrackFromQueue(prevIndex);
    }

    private void handleRepeatCommand(String mode) {
        if ("OFF".equals(mode) || "TRACK".equals(mode) || "PLAYLIST".equals(mode)) {
            repeatMode = mode;
            updateState(CHANNEL_REPEAT, new StringType(repeatMode));
            logger.info("Repeat-Modus: {}", repeatMode);
        }
    }

    private void handleShuffleCommand(String cmd) {
        boolean newShuffle = "ON".equals(cmd);
        if (newShuffle == shuffleEnabled) return;
        shuffleEnabled = newShuffle;
        if (shuffleEnabled && !currentQueue.isEmpty()) {
            buildShuffleOrder();
        } else {
            shuffleOrder.clear();
        }
        updateState(CHANNEL_SHUFFLE, shuffleEnabled ? OnOffType.ON : OnOffType.OFF);
        logger.info("Shuffle: {}", shuffleEnabled ? "ON" : "OFF");
    }

    private void buildShuffleOrder() {
        shuffleOrder = new ArrayList<>();
        for (int i = 0; i < currentQueue.size(); i++) {
            shuffleOrder.add(i);
        }
        Collections.shuffle(shuffleOrder);
        // Aktuellen Track an Position 0 setzen
        int pos = shuffleOrder.indexOf(currentQueueIndex);
        if (pos > 0) {
            shuffleOrder.remove(pos);
            shuffleOrder.add(0, currentQueueIndex);
        }
    }

    private void updateQueueChannels() {
        updateState(CHANNEL_QUEUE_INDEX, new DecimalType(currentQueueIndex + 1));
        updateState(CHANNEL_QUEUE_SIZE, new DecimalType(currentQueue.size()));
        updateState(CHANNEL_REPEAT, new StringType(repeatMode));
        updateState(CHANNEL_SHUFFLE, shuffleEnabled ? OnOffType.ON : OnOffType.OFF);
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private void handlePlaybackCommand(String cmd) {
        switch (cmd) {
            case "PLAY":
                SoundCloudTrack track = currentTrack;
                SoundCloudApiClient client = apiClient;
                if (track != null && "STOPPED".equals(playbackState) && client != null) {
                    // Nach STOP läuft auf dem Chromecast nichts mehr: Track mit frischer Stream-URL neu starten
                    int index = currentQueueIndex;
                    scheduler.submit(() -> playTrackInternal(client, track, index));
                } else if (track != null) {
                    if ("PAUSED".equals(playbackState)) {
                        router.send(currentChromecastTarget, ChromecastRouter.CC_CONTROL, PlayPauseType.PLAY);
                    }
                    playbackState = "PLAYING";
                    updateState(CHANNEL_PLAYBACK_STATE, new StringType("PLAYING"));
                    startProgressTimer();
                }
                break;
            case "PAUSE":
                if (!"PAUSED".equals(playbackState)) {
                    router.send(currentChromecastTarget, ChromecastRouter.CC_CONTROL, PlayPauseType.PAUSE);
                }
                playbackState = "PAUSED";
                updateState(CHANNEL_PLAYBACK_STATE, new StringType("PAUSED"));
                stopProgressTimer();
                break;
            case "STOP":
                // Track bleibt geladen (Titel, Cover, Warteschlange), damit PLAY ihn wieder starten kann
                router.send(currentChromecastTarget, ChromecastRouter.CC_STOP, OnOffType.ON);
                playbackState = "STOPPED";
                updateState(CHANNEL_PLAYBACK_STATE, new StringType("STOPPED"));
                resetProgress();
                break;
            case "NEXT":
                handleNext();
                break;
            case "PREVIOUS":
                handlePrevious();
                break;
        }
    }

    private void handleSeek(String commandStr) {
        long target;
        try {
            target = Long.parseLong(commandStr.trim());
        } catch (NumberFormatException e) {
            logger.debug("Seek: ungültiger Wert '{}'", commandStr);
            return;
        }

        SoundCloudTrack track = currentTrack;
        SoundCloudApiClient client = apiClient;
        if (track == null || client == null) {
            logger.debug("Seek: kein aktueller Stream");
            return;
        }

        elapsedSeconds = (int) target;
        updateState(CHANNEL_ELAPSED_TIME, new DecimalType(elapsedSeconds));
        scheduler.submit(() -> sendSeek(client, track.id, target));
    }

    private void sendSeek(SoundCloudApiClient client, long trackId, long target) {
        // Die signierten Stream-URLs laufen nach rund einer Stunde ab (SoundCloud antwortet dann mit 403),
        // daher vor jedem Sprung neu auflösen.
        try {
            SoundCloudTrack fresh = client.getTrackV2(trackId);
            String progressiveUrl = null;
            try {
                progressiveUrl = client.resolveProgressiveUrlV2(fresh);
            } catch (Exception e) {
                logger.debug("Progressive URL nicht verfügbar: {}", e.getMessage());
            }
            String streamUrl = client.resolveStreamUrlV2(fresh);
            SoundCloudTrack track = currentTrack;
            if (track == null || track.id != trackId) {
                return; // inzwischen wurde ein anderer Titel gestartet
            }
            currentProgressiveUrl = progressiveUrl;
            if (streamUrl != null) {
                currentStreamUrl = streamUrl;
            }
        } catch (Exception e) {
            logger.warn("Seek: keine neue Stream-URL für Track {}: {}", trackId, e.getMessage());
        }

        String seekUrl = currentProgressiveUrl;
        String seekType = "mp3";
        if (seekUrl == null || seekUrl.isEmpty()) {
            // Fallback auf HLS-Proxy
            seekUrl = currentStreamUrl;
            seekType = "hls";
        }
        if (seekUrl == null || seekUrl.isEmpty()) {
            logger.debug("Seek: kein aktueller Stream");
            return;
        }

        SoundCloudConfiguration config = getConfigAs(SoundCloudConfiguration.class);
        String origin = extractOrigin(config.redirectUri);

        // Dateiendung im Pfad, damit der Chromecast das Format erkennt (Servlet nimmt Unterpfade an)
        String proxyUrl = origin + SEEK_PATH + ("hls".equals(seekType) ? "/seek.m3u8" : "/seek.mp3")
                + "?url=" + URLEncoder.encode(seekUrl, StandardCharsets.UTF_8)
                + "&from=" + target
                + "&type=" + seekType;

        logger.info("Seek: {}s — {}-Proxy", target, seekType);
        sendToChromecast(proxyUrl);
    }

    private String extractOrigin(String uri) {
        try {
            URI u = URI.create(uri);
            int port = u.getPort();
            return u.getScheme() + "://" + u.getHost() + (port > 0 ? ":" + port : "");
        } catch (Exception e) {
            // Redirect-URI unbrauchbar: eigene LAN-Adresse von openHAB verwenden
            String ip = networkAddressService.getPrimaryIpv4HostAddress();
            return "http://" + (ip != null ? ip : "localhost") + ":8080";
        }
    }

    private void applyTrackToChannels(SoundCloudTrack track, String streamUrl) {
        updateState(CHANNEL_TRACK_ID, new StringType(String.valueOf(track.id)));
        updateState(CHANNEL_TITLE, new StringType(track.title != null ? track.title : ""));
        updateState(CHANNEL_ARTIST, new StringType(track.user != null && track.user.username != null ? track.user.username : ""));
        updateState(CHANNEL_ARTWORK_URL, new StringType(hqArtwork(track.artworkUrl)));
        updateState(CHANNEL_DURATION, new DecimalType(track.duration / 1000));
        updateState(CHANNEL_STREAM_URL, new StringType(streamUrl));
        updateState(CHANNEL_PLAYBACK_STATE, new StringType("PLAYING"));
    }

    private void refreshChannels() {
        SoundCloudTrack track = currentTrack;
        String streamUrl = currentStreamUrl;
        if (track != null && streamUrl != null) applyTrackToChannels(track, streamUrl);
        updateState(CHANNEL_PLAYBACK_STATE, new StringType(playbackState));
        // Neu verlinkte Items sollen Lautstärke/Stumm sofort bekommen, nicht erst bei der nächsten Änderung
        lastCastVolume = null;
        lastCastMute = null;
        syncFromChromecast();
    }

    private static String hqArtwork(@Nullable String url) {
        return (url == null || url.isEmpty()) ? "" : url.replace("-large.", "-t500x500.");
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}

package org.openhab.binding.soundcloud.internal.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.openhab.binding.soundcloud.internal.SoundCloudBindingConstants.*;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openhab.binding.soundcloud.internal.ChromecastRouter;
import org.openhab.binding.soundcloud.internal.SoundCloudServlets;
import org.openhab.binding.soundcloud.internal.api.SoundCloudApiClient;
import org.openhab.binding.soundcloud.internal.api.SoundCloudApiException;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTrack;
import org.openhab.core.config.core.Configuration;
import org.openhab.core.events.EventPublisher;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.PlayPauseType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.net.NetworkAddressService;
import org.openhab.core.storage.Storage;
import org.openhab.core.storage.StorageService;
import org.openhab.core.thing.ChannelUID;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingStatusInfo;
import org.openhab.core.thing.ThingUID;
import org.openhab.core.thing.binding.ThingHandlerCallback;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;

class SoundCloudHandlerTest {

    private static final ThingUID THING_UID = new ThingUID(THING_TYPE_ACCOUNT, "test");
    private static final int DURATION = 100;

    private final FakeExecutor time = new FakeExecutor();
    private final Map<String, String> stored = new HashMap<>();
    private final Map<String, State> channels = new HashMap<>();
    private final Map<String, State> cast = new HashMap<>();
    private final List<String> sent = new ArrayList<>();
    private final List<String> status = new ArrayList<>();
    private final Set<Long> unavailable = new HashSet<>();
    private boolean offline;
    private SoundCloudHandler handler;

    @SuppressWarnings("unchecked")
    private static <T> T fake(Class<T> type, java.util.function.BiFunction<String, Object[], Object> answer) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class[] { type }, (p, m, a) -> {
            if ("hashCode".equals(m.getName())) {
                return 1;
            }
            return answer.apply(m.getName(), a);
        });
    }

    private class FakeApi extends SoundCloudApiClient {
        FakeApi() {
            super("id", "token", id -> {
            });
        }

        @Override
        protected String send(String url, String token) throws IOException {
            if (offline) {
                throw new IOException("offline");
            }
            if (url.contains("/playlists/50?")) {
                return "{\"tracks\":[{\"id\":1},{\"id\":2},{\"id\":3}]}";
            }
            if (url.contains("/tracks?ids=")) {
                return "[" + track(1) + "," + track(2) + "," + track(3) + "]";
            }
            if (url.contains("/tracks/")) {
                long id = Long.parseLong(url.replaceAll(".*/tracks/(\\d+).*", "$1"));
                if (unavailable.contains(id)) {
                    throw new SoundCloudApiException(404, "HTTP 404");
                }
                return track(id);
            }
            if (url.startsWith("https://t/")) {
                return "{\"url\":\"https://cdn/" + url.replaceAll("https://t/(\\d+).*", "$1") + "\"}";
            }
            if (url.startsWith("https://cdn/")) {
                return "#EXTM3U\n" + "#EXTINF:10,\nhttps://cdn/seg\n".repeat(DURATION / 10) + "#EXT-X-ENDLIST\n";
            }
            throw new SoundCloudApiException(500, "unexpected " + url);
        }

        private String track(long id) {
            return "{\"id\":" + id + ",\"title\":\"T" + id + "\",\"duration\":" + DURATION * 1000
                    + ",\"media\":{\"transcodings\":[{\"url\":\"https://t/" + id + "\",\"format\":{\"protocol\":\"hls\"}}]}}";
        }
    }

    private class FakeRouter extends ChromecastRouter {
        FakeRouter() {
            super(null, null, null); // all methods that use the registries are overridden
        }

        @Override
        public boolean send(String target, String channel, Command command) {
            sent.add(channel + "=" + command);
            return true;
        }

        @Override
        public State state(String target, String channel) {
            return target == null ? null : cast.get(channel);
        }
    }

    @BeforeEach
    void start() {
        stored.put("access_token", "token");
        stored.put("chromecast_target", "Cast_URI");
        create();
    }

    private void create() {
        Storage<String> storage = fake(Storage.class, (m, a) -> switch (m) {
            case "get" -> stored.get(a[0]);
            case "put" -> stored.put((String) a[0], (String) a[1]);
            default -> stored.remove(a[0]);
        });
        Thing thing = fake(Thing.class, (m, a) -> switch (m) {
            case "getUID" -> THING_UID;
            case "getConfiguration" -> new Configuration(Map.of("clientId", "c", "clientSecret", "s", "redirectUri",
                    "http://localhost:8080/soundcloud/callback"));
            default -> null;
        });
        handler = new SoundCloudHandler(thing, fake(StorageService.class, (m, a) -> storage),
                fake(EventPublisher.class, (m, a) -> null),
                fake(NetworkAddressService.class, (m, a) -> "192.0.2.1"), new FakeRouter(), new SoundCloudServlets(),
                time.service, () -> time.now) {
            @Override
            protected SoundCloudApiClient createApiClient(String webClientId, String accessToken) {
                return new FakeApi();
            }
        };
        handler.setCallback(fake(ThingHandlerCallback.class, (m, a) -> {
            if ("stateUpdated".equals(m)) {
                channels.put(((ChannelUID) a[0]).getId(), (State) a[1]);
            } else if ("statusUpdated".equals(m)) {
                status.add(((ThingStatusInfo) a[1]).getStatus().name());
            }
            return null;
        }));
        handler.initialize();
        time.advance(0);
    }

    private void command(String channel, String command) {
        handler.handleCommand(new ChannelUID(THING_UID, channel), new StringType(command));
        time.advance(0);
    }

    private String channel(String channel) {
        return String.valueOf(channels.get(channel));
    }

    private void castPlays(double seconds) {
        cast.put("control", PlayPauseType.PLAY);
        cast.put("idling", OnOffType.OFF);
        cast.put("appId", new StringType("CC1AD845"));
        cast.put("currentTime", new DecimalType(seconds));
    }

    private void assertPlaying(int track) {
        assertEquals("PLAYING", channel(CHANNEL_PLAYBACK_STATE));
        assertEquals(String.valueOf(track), channel(CHANNEL_TRACK_ID));
        assertEquals("playuri=https://cdn/" + track, sent.get(sent.size() - 1));
    }

    @Test
    void playStartsAgainAfterTheLastTrack() {
        command(CHANNEL_TRACK_ID, "1");
        assertPlaying(1);
        castPlays(1);
        time.advance(DURATION + 10);
        assertEquals("STOPPED", channel(CHANNEL_PLAYBACK_STATE));
        assertEquals(1, sent.size());
        command(CHANNEL_PLAYBACK_STATE, "PLAY");
        assertPlaying(1);
        assertEquals(2, sent.size());
    }

    @Test
    void sendsAgainOnlyIfTheDeviceDoesNotPlay() {
        cast.put("control", PlayPauseType.PAUSE);
        command(CHANNEL_TRACK_ID, "1");
        time.advance(6);
        assertEquals(List.of("playuri=https://cdn/1", "playuri=https://cdn/1"), sent);
        castPlays(1);
        time.advance(20);
        assertEquals(2, sent.size());
    }

    @Test
    void stopAndPauseCancelTheSecondAttempt() {
        for (String stop : List.of("STOP", "PAUSE")) {
            cast.put("control", PlayPauseType.PAUSE);
            command(CHANNEL_TRACK_ID, "1");
            time.advance(2);
            command(CHANNEL_PLAYBACK_STATE, stop);
            sent.clear();
            time.advance(30);
            assertEquals(List.of(), sent, stop);
        }
    }

    @Test
    void playsPlaylistAndSkipsUnavailableTracks() {
        unavailable.add(2L);
        command(CHANNEL_PLAYLIST_ID, "50");
        assertPlaying(1);
        assertEquals("3", channel(CHANNEL_QUEUE_SIZE));
        assertTrue(channel(CHANNEL_QUEUE).contains("\"title\":\"T3\""));
        time.advance(DURATION + 5);
        assertPlaying(3);
        assertEquals("3", channel(CHANNEL_QUEUE_INDEX));
    }

    @Test
    void stopsWhenNothingCanBePlayed() {
        command(CHANNEL_PLAYLIST_ID, "50");
        unavailable.addAll(List.of(1L, 2L, 3L));
        command(CHANNEL_REPEAT, "PLAYLIST");
        time.advance(DURATION + 5);
        assertEquals("STOPPED", channel(CHANNEL_PLAYBACK_STATE));
    }

    @Test
    void networkErrorDoesNotSkipTheWholePlaylist() {
        command(CHANNEL_PLAYLIST_ID, "50");
        offline = true;
        time.advance(DURATION + 5);
        assertEquals("STOPPED", channel(CHANNEL_PLAYBACK_STATE));
        offline = false;
        command(CHANNEL_PLAYBACK_STATE, "PLAY");
        assertPlaying(2);
    }

    @Test
    void doesNotTakeTheDeviceBackFromAnotherApp() {
        command(CHANNEL_PLAYLIST_ID, "50");
        castPlays(1);
        time.advance(20);
        cast.put("appId", new StringType("233637DE"));
        time.advance(4);
        assertEquals("STOPPED", channel(CHANNEL_PLAYBACK_STATE));
        sent.clear();
        time.advance(300);
        command(CHANNEL_PLAYBACK_STATE, "STOP");
        assertEquals(List.of(), sent);
    }

    @Test
    void followsPauseAndPositionOfTheDevice() {
        command(CHANNEL_TRACK_ID, "1");
        time.advance(6);
        castPlays(2);
        time.advance(2);
        assertEquals("2", channel(CHANNEL_ELAPSED_TIME));
        time.advance(10);
        cast.put("control", PlayPauseType.PAUSE);
        time.advance(2);
        assertEquals("PAUSED", channel(CHANNEL_PLAYBACK_STATE));
        time.advance(200);
        assertEquals("PAUSED", channel(CHANNEL_PLAYBACK_STATE));
        cast.put("control", PlayPauseType.PLAY);
        time.advance(2);
        assertEquals("PLAYING", channel(CHANNEL_PLAYBACK_STATE));
        assertEquals(1, sent.size());
    }

    @Test
    void playReloadsAPausedStreamThatTheDeviceHasClosed() {
        command(CHANNEL_TRACK_ID, "1");
        castPlays(1);
        time.advance(45);
        command(CHANNEL_PLAYBACK_STATE, "PAUSE");
        cast.put("control", PlayPauseType.PAUSE);
        cast.put("idling", OnOffType.ON);
        time.advance(600);
        assertEquals("PAUSED", channel(CHANNEL_PLAYBACK_STATE));
        command(CHANNEL_PLAYBACK_STATE, "PLAY");
        assertEquals("PLAYING", channel(CHANNEL_PLAYBACK_STATE));
        assertTrue(sent.get(sent.size() - 1).startsWith("playuri=http://192.0.2.1:8080/soundcloud/seek/"), sent::toString);
    }

    @Test
    void seekWhilePausedPlays() {
        command(CHANNEL_TRACK_ID, "1");
        time.advance(3);
        command(CHANNEL_PLAYBACK_STATE, "PAUSE");
        command(CHANNEL_ELAPSED_TIME, "55.0");
        assertEquals("PLAYING", channel(CHANNEL_PLAYBACK_STATE));
        time.advance(1);
        assertEquals("51", channel(CHANNEL_ELAPSED_TIME)); // the segment starts at 50 s
        time.advance(DURATION);
        assertEquals("STOPPED", channel(CHANNEL_PLAYBACK_STATE));
    }

    @Test
    void queueAddAndJump() {
        command(CHANNEL_TRACK_ID, "1");
        command(CHANNEL_QUEUE_ADD, "2");
        command(CHANNEL_QUEUE_ADD, "3");
        assertPlaying(1);
        assertEquals("3", channel(CHANNEL_QUEUE_SIZE));
        command(CHANNEL_QUEUE_INDEX, "3");
        assertPlaying(3);
        command(CHANNEL_QUEUE_INDEX, "9");
        assertPlaying(3);
    }

    @Test
    void keepsShuffleAndRepeatAfterRestart() {
        handler.handleCommand(new ChannelUID(THING_UID, CHANNEL_SHUFFLE), OnOffType.ON);
        command(CHANNEL_REPEAT, "PLAYLIST");
        handler.dispose();
        channels.clear();
        create();
        assertEquals("ON", channel(CHANNEL_SHUFFLE));
        assertEquals("PLAYLIST", channel(CHANNEL_REPEAT));
        assertEquals("STOPPED", channel(CHANNEL_PLAYBACK_STATE));
    }

    @Test
    void disposeStopsEverything() {
        command(CHANNEL_PLAYLIST_ID, "50");
        handler.dispose();
        sent.clear();
        channels.clear();
        time.advance(500);
        assertEquals(List.of(), sent);
        assertTrue(channels.isEmpty());
        assertFalse(status.isEmpty());
    }
}

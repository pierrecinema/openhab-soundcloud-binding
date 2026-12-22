package org.openhab.binding.soundcloud.internal;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.core.thing.ThingTypeUID;

@NonNullByDefault
public class SoundCloudBindingConstants {

    public static final String BINDING_ID = "soundcloud";

    // Thing type
    public static final ThingTypeUID THING_TYPE_ACCOUNT = new ThingTypeUID(BINDING_ID, "account");

    // Player channel group + channels  (group#channel)
    public static final String CHANNEL_TITLE          = "player#title";
    public static final String CHANNEL_ARTIST         = "player#artist";
    public static final String CHANNEL_ARTWORK_URL    = "player#artwork-url";
    public static final String CHANNEL_DURATION       = "player#duration";
    public static final String CHANNEL_STREAM_URL     = "player#stream-url";
    public static final String CHANNEL_PLAYBACK_STATE = "player#playback-state";
    public static final String CHANNEL_TRACK_ID       = "player#track-id";
    public static final String CHANNEL_PLAYLIST_ID    = "player#playlist-id";
    public static final String CHANNEL_ELAPSED_TIME   = "player#elapsed-time";

    // Search channel group + channels
    public static final String CHANNEL_SEARCH_QUERY      = "search#query";
    public static final String CHANNEL_SEARCH_RESULTS    = "search#results";

    // Chromecast target channel (stores the selected Chromecast playuri item name)
    public static final String CHANNEL_CHROMECAST_TARGET = "player#chromecast-target";

    // Chromecast volume / mute (forwarded to the selected Chromecast, mirrored back from it)
    public static final String CHANNEL_VOLUME = "player#volume";
    public static final String CHANNEL_MUTE   = "player#mute";

    // Queue / playback mode channels
    public static final String CHANNEL_QUEUE_INDEX = "player#queue-index";
    public static final String CHANNEL_QUEUE_SIZE  = "player#queue-size";
    public static final String CHANNEL_REPEAT      = "player#repeat";
    public static final String CHANNEL_SHUFFLE     = "player#shuffle";

    // Queue content and adding tracks
    public static final String CHANNEL_QUEUE     = "player#queue";
    public static final String CHANNEL_QUEUE_ADD = "player#queue-add";

    // Browse channel group: likes, feed and playlists
    public static final String CHANNEL_BROWSE_SOURCE         = "browse#source";
    public static final String CHANNEL_BROWSE_PLAYLIST_QUERY = "browse#playlist-query";
    public static final String CHANNEL_BROWSE_RESULTS        = "browse#results";
}

package org.openhab.binding.soundcloud.internal.api.dto;

import java.util.List;

import com.google.gson.annotations.SerializedName;

public class SoundCloudPlaylist {
    public long id;
    public String urn;
    public String title;

    @SerializedName("artwork_url")
    public String artworkUrl;

    /** Duration in milliseconds. */
    public long duration;

    public SoundCloudUser user;

    @SerializedName("track_count")
    public int trackCount;

    /** The web API delivers only the first tracks complete, the others with their id only. */
    public List<SoundCloudTrack> tracks;

    public long playlistId() {
        return Urn.id(id, urn);
    }

    public String title() {
        return title == null ? "" : title;
    }

    public String artist() {
        return user == null || user.username == null ? "" : user.username;
    }

    /** Playlists without an own cover use the cover of their first track. */
    public String artwork() {
        if (artworkUrl != null && !artworkUrl.isEmpty()) {
            return artworkUrl;
        }
        return tracks == null || tracks.isEmpty() || tracks.get(0).artworkUrl == null ? "" : tracks.get(0).artworkUrl;
    }
}

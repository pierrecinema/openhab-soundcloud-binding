package org.openhab.binding.soundcloud.internal.api.dto;

import java.util.List;

import com.google.gson.annotations.SerializedName;

public class SoundCloudTrack {
    public long id;
    public String urn;
    public String title;

    /** Duration in milliseconds. */
    public long duration;

    @SerializedName("artwork_url")
    public String artworkUrl;

    /** Official API only: playable, preview or blocked. */
    public String access;

    public SoundCloudUser user;
    /** Web API only. */
    public Media media;

    public long trackId() {
        return Urn.id(id, urn);
    }

    public String title() {
        return title == null ? "" : title;
    }

    public String artist() {
        return user == null || user.username == null ? "" : user.username;
    }

    public int durationSeconds() {
        return (int) (duration / 1000);
    }

    public List<Transcoding> transcodings() {
        return media == null || media.transcodings == null ? List.of() : media.transcodings;
    }

    /** False if the track is known to be blocked or available with copy protection only. */
    public boolean isPlayable() {
        if (media == null) {
            return !"blocked".equals(access);
        }
        return transcodings().stream().anyMatch(t -> !t.isEncrypted());
    }

    public static class Media {
        public List<Transcoding> transcodings;
    }

    public static class Transcoding {
        public String url;
        public Format format;

        public String protocol() {
            return format == null || format.protocol == null ? "" : format.protocol;
        }

        public String mimeType() {
            return format == null || format.mimeType == null ? "" : format.mimeType;
        }

        /** Copy-protected streams (cbc-encrypted-hls, ctr-encrypted-hls) cannot be played by a Chromecast. */
        public boolean isEncrypted() {
            return protocol().contains("encrypted");
        }
    }

    public static class Format {
        /** "progressive" (MP3 file), "hls" or an encrypted variant of hls. */
        public String protocol;

        @SerializedName("mime_type")
        public String mimeType;
    }
}

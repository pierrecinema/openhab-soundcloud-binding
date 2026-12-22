package org.openhab.binding.soundcloud.internal.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTrack;

/** Tracks to play, with shuffle and repeat. */
@NonNullByDefault
public class PlayQueue {

    public enum Repeat {
        OFF,
        TRACK,
        PLAYLIST
    }

    public static final int NONE = -1;

    private final Random random;
    private final List<SoundCloudTrack> tracks = new ArrayList<>();
    /** Queue indexes in the order they are played. */
    private final List<Integer> order = new ArrayList<>();
    private int index = NONE;
    private boolean shuffle;
    private Repeat repeat = Repeat.OFF;

    public PlayQueue() {
        this(new Random());
    }

    PlayQueue(Random random) {
        this.random = random;
    }

    /** Replaces the queue. With shuffle, it starts at a random track. */
    public synchronized void set(List<SoundCloudTrack> newTracks) {
        tracks.clear();
        tracks.addAll(newTracks);
        index = NONE;
        rebuildOrder();
        index = tracks.isEmpty() ? NONE : order.get(0);
    }

    public synchronized void append(SoundCloudTrack track) {
        tracks.add(track);
        order.add(tracks.size() - 1);
        if (index == NONE) {
            index = 0;
        }
    }

    /** Replaces the entries of this track, for example with complete metadata. */
    public synchronized void update(SoundCloudTrack track) {
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).trackId() == track.trackId()) {
                tracks.set(i, track);
            }
        }
    }

    public synchronized @Nullable SoundCloudTrack get(int i) {
        return i >= 0 && i < tracks.size() ? tracks.get(i) : null;
    }

    public synchronized void jump(int i) {
        if (i >= 0 && i < tracks.size()) {
            index = i;
        }
    }

    public synchronized int index() {
        return index;
    }

    public synchronized int size() {
        return tracks.size();
    }

    /** First track in play order. */
    public synchronized int first() {
        return order.isEmpty() ? NONE : order.get(0);
    }

    /** Track to play when the current one has ended, or {@link #NONE}. */
    public synchronized int afterEnd() {
        return repeat == Repeat.TRACK ? index : skip();
    }

    /** Next track when the user skips (also with repeat TRACK), or {@link #NONE} at the end of the queue. */
    public synchronized int skip() {
        int pos = order.indexOf(index) + 1;
        if (pos >= order.size()) {
            return repeat == Repeat.PLAYLIST ? first() : NONE;
        }
        return order.get(pos);
    }

    /** Previous track, the first one stays the first one unless the playlist is repeated. */
    public synchronized int previous() {
        if (order.isEmpty()) {
            return NONE;
        }
        int pos = order.indexOf(index) - 1;
        if (pos < 0) {
            pos = repeat == Repeat.PLAYLIST ? order.size() - 1 : 0;
        }
        return order.get(pos);
    }

    /** Indexes of the current and the following tracks in play order. */
    public synchronized List<Integer> upcoming(int max) {
        int from = Math.max(0, order.indexOf(index));
        return new ArrayList<>(order.subList(from, Math.min(order.size(), from + max)));
    }

    public synchronized List<SoundCloudTrack> tracks() {
        return new ArrayList<>(tracks);
    }

    public synchronized boolean isShuffle() {
        return shuffle;
    }

    public synchronized void setShuffle(boolean on) {
        if (on != shuffle) {
            shuffle = on;
            rebuildOrder();
        }
    }

    public synchronized Repeat getRepeat() {
        return repeat;
    }

    public synchronized void setRepeat(Repeat mode) {
        repeat = mode;
    }

    private void rebuildOrder() {
        order.clear();
        for (int i = 0; i < tracks.size(); i++) {
            order.add(i);
        }
        if (shuffle) {
            Collections.shuffle(order, random);
            if (index != NONE) {
                // the current track keeps playing, all others follow
                order.remove(Integer.valueOf(index));
                order.add(0, index);
            }
        }
    }
}

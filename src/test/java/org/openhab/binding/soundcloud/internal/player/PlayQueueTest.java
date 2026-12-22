package org.openhab.binding.soundcloud.internal.player;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.openhab.binding.soundcloud.internal.api.dto.SoundCloudTrack;
import org.openhab.binding.soundcloud.internal.player.PlayQueue.Repeat;

class PlayQueueTest {

    static List<SoundCloudTrack> tracks(int count) {
        List<SoundCloudTrack> result = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            result.add(track(i));
        }
        return result;
    }

    static SoundCloudTrack track(long id) {
        SoundCloudTrack t = new SoundCloudTrack();
        t.id = id;
        return t;
    }

    @Test
    void endsWithoutRepeat() {
        PlayQueue q = new PlayQueue();
        q.set(tracks(2));
        assertEquals(0, q.index());
        assertEquals(1, q.afterEnd());
        q.jump(1);
        assertEquals(PlayQueue.NONE, q.afterEnd());
        assertEquals(0, q.previous());
    }

    @Test
    void repeatTrackRepeatsOnlyByItself() {
        PlayQueue q = new PlayQueue();
        q.set(tracks(2));
        q.setRepeat(Repeat.TRACK);
        assertEquals(0, q.afterEnd());
        assertEquals(1, q.skip());
    }

    @Test
    void repeatPlaylistWraps() {
        PlayQueue q = new PlayQueue();
        q.set(tracks(3));
        q.setRepeat(Repeat.PLAYLIST);
        assertEquals(2, q.previous());
        q.jump(2);
        assertEquals(0, q.afterEnd());
    }

    @Test
    void shufflePlaysEveryTrackOnceAndStartsRandomly() {
        Set<Integer> starts = new HashSet<>();
        for (int seed = 0; seed < 30; seed++) {
            PlayQueue q = new PlayQueue(new Random(seed));
            q.setShuffle(true);
            q.set(tracks(5));
            starts.add(q.index());
            Set<Integer> played = new HashSet<>();
            for (int i = q.index(); i != PlayQueue.NONE; i = q.afterEnd()) {
                q.jump(i);
                assertTrue(played.add(i));
            }
            assertEquals(5, played.size());
        }
        assertTrue(starts.size() > 1);
    }

    @Test
    void shuffleKeepsCurrentTrackAndAppendsAtTheEnd() {
        PlayQueue q = new PlayQueue();
        q.set(tracks(4));
        q.jump(2);
        q.setShuffle(true);
        assertEquals(2, q.index());
        q.append(track(9));
        List<Integer> upcoming = q.upcoming(50);
        assertEquals(5, upcoming.size());
        assertEquals(2, upcoming.get(0));
        assertEquals(4, upcoming.get(4));
        q.setShuffle(false);
        assertEquals(List.of(2, 3, 4), q.upcoming(50));
    }

    @Test
    void emptyQueue() {
        PlayQueue q = new PlayQueue();
        assertEquals(PlayQueue.NONE, q.skip());
        assertEquals(PlayQueue.NONE, q.previous());
        assertEquals(List.of(), q.upcoming(5));
        q.append(track(1));
        assertEquals(0, q.index());
    }
}

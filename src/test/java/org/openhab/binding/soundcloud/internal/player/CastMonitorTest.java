package org.openhab.binding.soundcloud.internal.player;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openhab.binding.soundcloud.internal.player.CastMonitor.Event;
import org.openhab.binding.soundcloud.internal.player.CastMonitor.Snapshot;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.PlayPauseType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.types.State;
import org.openhab.core.types.UnDefType;

class CastMonitorTest {

    private static final String RECEIVER = "CC1AD845";
    private final CastMonitor monitor = new CastMonitor();

    private static Snapshot state(State control, OnOffType idling, String app, double time) {
        return new Snapshot(control, idling, new StringType(app), new DecimalType(time));
    }

    private static Snapshot playing(double time) {
        return state(PlayPauseType.PLAY, OnOffType.OFF, RECEIVER, time);
    }

    @BeforeEach
    void start() {
        monitor.loaded(0, 0, playing(200));
    }

    private void confirm() {
        assertEquals(Event.NONE, monitor.update(playing(1), 4000, true, 4, 100));
        assertEquals(1.0, monitor.takePosition());
    }

    @Test
    void ignoresOldPosition() {
        monitor.update(playing(200), 2000, true, 2, 300);
        assertNull(monitor.takePosition());
        monitor.update(playing(203), 4000, true, 4, 300);
        assertNull(monitor.takePosition());
        assertFalse(monitor.hasPosition());
    }

    @Test
    void pauseAndResumeOnTheDevice() {
        confirm();
        Snapshot paused = state(PlayPauseType.PAUSE, OnOffType.OFF, RECEIVER, 20);
        assertEquals(Event.PAUSED, monitor.update(paused, 20000, true, 20, 100));
        assertEquals(Event.NONE, monitor.update(paused, 22000, false, 20, 100));
        assertEquals(Event.RESUMED, monitor.update(playing(21), 24000, false, 20, 100));
    }

    @Test
    void anotherAppTakesOver() {
        confirm();
        assertEquals(Event.LOST,
                monitor.update(state(PlayPauseType.PLAY, OnOffType.OFF, "233637DE", 5), 30000, true, 30, 100));
        assertNull(monitor.takePosition());
        assertFalse(monitor.isLoaded());
    }

    @Test
    void idleNearTheEndMeansFinished() {
        confirm();
        assertEquals(Event.FINISHED,
                monitor.update(state(PlayPauseType.PLAY, OnOffType.ON, "", 1), 95000, true, 95, 100));
    }

    @Test
    void idleInTheMiddleMeansStopped() {
        confirm();
        assertEquals(Event.LOST, monitor.update(state(PlayPauseType.PAUSE, OnOffType.ON, "", 1), 50000, true, 50, 100));
    }

    @Test
    void deviceThatNeverStartsIsReported() {
        Snapshot idle = state(PlayPauseType.PAUSE, OnOffType.ON, "", 1);
        assertEquals(Event.NONE, monitor.update(idle, 30000, true, 30, 100));
        assertEquals(Event.LOST, monitor.update(idle, 41000, true, 41, 100));
    }

    @Test
    void positionAfterSeekCountsFromStreamOrTrack() {
        monitor.loaded(0, 60, playing(10));
        monitor.update(playing(3), 4000, true, 64, 300);
        assertEquals(63.0, monitor.takePosition());
        monitor.loaded(0, 60, playing(10));
        monitor.update(playing(63), 4000, true, 64, 300);
        assertEquals(63.0, monitor.takePosition());
    }

    @Test
    void worksWithoutOptionalItems() {
        monitor.loaded(0, 0, new Snapshot(null, null, null, null));
        assertEquals(Event.NONE, monitor.update(new Snapshot(null, null, null, null), 90000, true, 90, 300));
        assertTrue(CastMonitor.mayPlay(new Snapshot(null, null, null, null)));
        assertFalse(CastMonitor.mayPlay(new Snapshot(UnDefType.NULL, null, null, null)));
        assertFalse(CastMonitor.isOtherApp(new Snapshot(null, null, UnDefType.NULL, null)));
    }
}

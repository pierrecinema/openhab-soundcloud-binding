package org.openhab.binding.soundcloud.internal.player;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.PlayPauseType;
import org.openhab.core.library.types.StringType;
import org.openhab.core.types.State;

/**
 * Derives from the Chromecast items what happens to our stream: paused or resumed on the device, stopped, taken over by
 * another app or finished.
 *
 * The Chromecast binding refreshes its channels only every few seconds. States right after a command may be outdated, so
 * nothing is concluded before the device was seen playing our stream.
 */
@NonNullByDefault
public class CastMonitor {

    public enum Event {
        NONE,
        PAUSED,
        RESUMED,
        FINISHED,
        /** The device stopped or plays something else. */
        LOST
    }

    /** Item states of the Chromecast, null for channels without an item. */
    public record Snapshot(@Nullable State control, @Nullable State idling, @Nullable State appId,
            @Nullable State currentTime) {
    }

    private static final String MEDIA_RECEIVER = "CC1AD845";
    private static final String BACKDROP = "E8C28D3C";

    private static final long CONFIRM_AFTER = 3000;
    private static final long TRUST_AFTER = 12000;
    private static final long COMMAND_SETTLE = 4000;
    private static final long NEVER_STARTED = 40000;
    /** Largest difference between the device and the own clock when the first position is accepted. */
    private static final double POSITION_TOLERANCE = 20;
    private static final double NEAR_END = 15;

    private boolean loaded;
    private boolean confirmed;
    private long loadedAt;
    private long commandAt;
    private double streamStart;
    private @Nullable State lastTime;
    private @Nullable State lastControl;
    private @Nullable Double timelineOffset;
    private @Nullable Double devicePosition;

    /** A stream was sent that starts at {@code streamStart} seconds of the track. */
    public synchronized void loaded(long now, double streamStart, Snapshot before) {
        loaded = true;
        confirmed = false;
        loadedAt = now;
        commandAt = now;
        this.streamStart = streamStart;
        lastTime = before.currentTime();
        lastControl = before.control();
        timelineOffset = null;
        devicePosition = null;
    }

    public synchronized void commandSent(long now) {
        commandAt = now;
    }

    public synchronized void reset() {
        loaded = false;
        confirmed = false;
        timelineOffset = null;
        devicePosition = null;
    }

    public synchronized boolean isLoaded() {
        return loaded;
    }

    /** True if the own clock follows the position of the device. */
    public synchronized boolean hasPosition() {
        return timelineOffset != null;
    }

    /** New position within the track, reported by the device since the last call. */
    public synchronized @Nullable Double takePosition() {
        Double position = devicePosition;
        devicePosition = null;
        return position;
    }

    /**
     * @param playing true while our state is PLAYING, false while it is PAUSED
     * @param position position of the own clock in seconds
     */
    public synchronized Event update(Snapshot s, long now, boolean playing, double position, int duration) {
        if (!loaded) {
            return Event.NONE;
        }
        boolean idle = isIdle(s);
        boolean otherApp = isOtherApp(s);
        State control = s.control();
        State previousControl = lastControl;
        lastControl = control;

        if (!idle && !otherApp) {
            readPosition(s.currentTime(), position);
        }
        if (!confirmed) {
            if (!idle && !otherApp && control == PlayPauseType.PLAY && now - loadedAt >= CONFIRM_AFTER) {
                confirmed = true;
            } else if ((idle || otherApp) && now - loadedAt >= NEVER_STARTED) {
                reset();
                return Event.LOST;
            }
            return Event.NONE;
        }
        if (now - commandAt < COMMAND_SETTLE) {
            return Event.NONE;
        }
        if ((idle || otherApp) && now - loadedAt >= TRUST_AFTER) {
            boolean finished = idle && playing && duration > 0 && position >= duration - NEAR_END;
            reset();
            return finished ? Event.FINISHED : Event.LOST;
        }
        if (!idle && !otherApp && control != previousControl) {
            if (control == PlayPauseType.PAUSE && playing && (duration <= 0 || position < duration - 5)) {
                return Event.PAUSED;
            }
            if (control == PlayPauseType.PLAY && !playing) {
                return Event.RESUMED;
            }
        }
        return Event.NONE;
    }

    private void readPosition(@Nullable State time, double position) {
        if (time == null || time.equals(lastTime)) {
            return;
        }
        lastTime = time;
        double value;
        try {
            // "12", "12.5" or "12.5 s"
            value = Double.parseDouble(time.toString().split(" ")[0]);
        } catch (NumberFormatException e) {
            return; // NULL or UNDEF
        }
        Double offset = timelineOffset;
        if (offset == null) {
            // after a seek the device may count from the start of the track or from the start of the stream
            offset = Math.abs(value - position) <= Math.abs(streamStart + value - position) ? 0.0 : streamStart;
            if (Math.abs(offset + value - position) > POSITION_TOLERANCE) {
                return; // still the previous stream
            }
            timelineOffset = offset;
        }
        devicePosition = offset + value;
    }

    /** True if the device is known to play nothing. */
    public static boolean isIdle(Snapshot s) {
        return s.idling() == OnOffType.ON || BACKDROP.equals(text(s.appId()));
    }

    /** True if the device is known to run an app that does not play our streams. */
    public static boolean isOtherApp(Snapshot s) {
        String app = text(s.appId());
        return !isIdle(s) && !app.isBlank() && !MEDIA_RECEIVER.equals(app);
    }

    /** False if the device is known not to play, unknown states count as playing. */
    public static boolean mayPlay(Snapshot s) {
        return !isIdle(s) && (s.control() == null || s.control() == PlayPauseType.PLAY);
    }

    private static String text(@Nullable State state) {
        return state instanceof StringType ? state.toString() : "";
    }
}

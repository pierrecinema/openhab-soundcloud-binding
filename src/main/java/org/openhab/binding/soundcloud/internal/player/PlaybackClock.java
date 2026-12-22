package org.openhab.binding.soundcloud.internal.player;

import java.util.function.LongSupplier;

import org.eclipse.jdt.annotation.NonNullByDefault;

/** Position within the current track. Runs on its own and is corrected with the position of the Chromecast. */
@NonNullByDefault
public class PlaybackClock {

    private final LongSupplier millis;
    private long baseMillis;
    private double baseSeconds;
    private boolean running;

    public PlaybackClock(LongSupplier millis) {
        this.millis = millis;
    }

    public synchronized double seconds() {
        return running ? baseSeconds + (millis.getAsLong() - baseMillis) / 1000.0 : baseSeconds;
    }

    public synchronized void start(double fromSeconds) {
        baseSeconds = fromSeconds;
        baseMillis = millis.getAsLong();
        running = true;
    }

    /** Changes the position, a paused clock stays paused. */
    public synchronized void set(double seconds) {
        baseSeconds = seconds;
        baseMillis = millis.getAsLong();
    }

    public synchronized void pause() {
        baseSeconds = seconds();
        running = false;
    }

    public synchronized void resume() {
        if (!running) {
            start(baseSeconds);
        }
    }

    public synchronized void reset() {
        running = false;
        baseSeconds = 0;
    }
}

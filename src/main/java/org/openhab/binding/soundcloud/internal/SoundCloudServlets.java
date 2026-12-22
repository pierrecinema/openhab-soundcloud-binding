package org.openhab.binding.soundcloud.internal;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.soundcloud.internal.servlet.Servlets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The two servlets of the binding. All things share them, because a path can only be registered once. They stay
 * registered as long as at least one thing uses them.
 */
@NonNullByDefault
public class SoundCloudServlets {

    public static final String CALLBACK_PATH = "/soundcloud/callback";
    public static final String SEEK_PATH = "/soundcloud/seek";

    private final Logger logger = LoggerFactory.getLogger(SoundCloudServlets.class);
    private final Map<String, Function<String, @Nullable String>> authorizations = new ConcurrentHashMap<>();
    private final StreamServlet streams = new StreamServlet();
    private final CallbackServlet callback = new CallbackServlet(authorizations);
    private int users;
    private @Nullable AutoCloseable callbackRegistration;
    private @Nullable AutoCloseable seekRegistration;

    public synchronized void acquire() {
        if (users++ == 0) {
            try {
                callbackRegistration = Servlets.register("soundcloud-callback", callback, CALLBACK_PATH);
                seekRegistration = Servlets.register("soundcloud-seek", streams, SEEK_PATH);
            } catch (IllegalStateException e) {
                logger.warn("Cannot register the servlets, authorization and seeking will not work: {}",
                        e.getMessage());
            }
        }
    }

    public synchronized void release() {
        if (users > 0 && --users == 0) {
            Servlets.unregister(callbackRegistration);
            Servlets.unregister(seekRegistration);
            callbackRegistration = null;
            seekRegistration = null;
        }
    }

    /**
     * Waits for the answer of SoundCloud to an authorization.
     *
     * @param state the state value of the authorization URL
     * @param onCode receives the code, returns an error message or null if the authorization succeeded
     */
    public void expectAuthorization(String state, Function<String, @Nullable String> onCode) {
        authorizations.put(state, onCode);
    }

    public void cancelAuthorization(String state) {
        authorizations.remove(state);
    }

    /** Publishes an HLS playlist and returns its path. */
    public String publishPlaylist(String content) {
        return SEEK_PATH + "/" + streams.addPlaylist(content) + ".m3u8";
    }

    /** Publishes an MP3 file starting at {@code byteOffset} and returns its path. */
    public String publishMp3(String url, long byteOffset) {
        return SEEK_PATH + "/" + streams.addMp3(url, byteOffset) + ".mp3";
    }
}

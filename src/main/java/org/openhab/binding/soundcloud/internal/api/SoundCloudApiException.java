package org.openhab.binding.soundcloud.internal.api;

import java.io.IOException;

import org.eclipse.jdt.annotation.NonNullByDefault;

/** SoundCloud answered with an HTTP error. */
@NonNullByDefault
public class SoundCloudApiException extends IOException {

    private static final long serialVersionUID = 1L;

    private final int status;

    public SoundCloudApiException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }

    /** True if only the requested object is affected (deleted, private, blocked in this country). */
    public boolean isObjectUnavailable() {
        return status == 403 || status == 404 || status == 410 || status == 451;
    }

    public boolean isUnauthorized() {
        return status == 401;
    }
}

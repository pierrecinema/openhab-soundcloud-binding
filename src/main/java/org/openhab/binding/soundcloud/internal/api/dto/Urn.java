package org.openhab.binding.soundcloud.internal.api.dto;

/** The official API identifies objects by URN (soundcloud:tracks:123), the web API by number. */
final class Urn {

    private Urn() {
    }

    static long id(long id, String urn) {
        if (id > 0 || urn == null) {
            return id;
        }
        try {
            return Long.parseLong(urn.substring(urn.lastIndexOf(':') + 1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}

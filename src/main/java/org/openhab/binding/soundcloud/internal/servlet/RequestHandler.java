package org.openhab.binding.soundcloud.internal.servlet;

import java.io.IOException;

import org.eclipse.jdt.annotation.NonNullByDefault;

/** Handles the HTTP calls of one path. */
@NonNullByDefault
public interface RequestHandler {

    void get(Exchange exchange) throws IOException;

    default void post(Exchange exchange) throws IOException {
        exchange.sendError(405, "Method not allowed");
    }

    default void options(Exchange exchange) throws IOException {
        exchange.setStatus(204);
    }
}

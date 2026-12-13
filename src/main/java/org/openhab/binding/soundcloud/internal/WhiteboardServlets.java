package org.openhab.binding.soundcloud.internal;

import java.util.Hashtable;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.ServiceRegistration;

import jakarta.servlet.Servlet;

/**
 * Registers servlets through the OSGi HTTP Whiteboard (openHAB 5.3+, Jakarta Servlet 6).
 * The legacy {@code HttpService} API is not used any more.
 */
@NonNullByDefault
public final class WhiteboardServlets {

    private static final String SERVLET_NAME = "osgi.http.whiteboard.servlet.name";
    private static final String SERVLET_PATTERN = "osgi.http.whiteboard.servlet.pattern";
    private static final String CONTEXT_SELECT = "osgi.http.whiteboard.context.select";
    private static final String DEFAULT_CONTEXT = "(osgi.http.whiteboard.context.name=default)";

    private WhiteboardServlets() {
    }

    /**
     * @param name unique servlet name
     * @param servlet the servlet
     * @param patterns URL patterns, e.g. {@code /soundcloud/seek} and {@code /soundcloud/seek/*}
     * @return the registration; call {@code unregister()} on it when the servlet is no longer needed
     */
    public static ServiceRegistration<Servlet> register(String name, Servlet servlet, String... patterns) {
        Bundle bundle = FrameworkUtil.getBundle(WhiteboardServlets.class);
        BundleContext context = bundle == null ? null : bundle.getBundleContext();
        if (context == null) {
            throw new IllegalStateException("Bundle context not available");
        }
        Hashtable<String, Object> props = new Hashtable<>();
        props.put(SERVLET_NAME, name);
        props.put(SERVLET_PATTERN, patterns);
        props.put(CONTEXT_SELECT, DEFAULT_CONTEXT);
        ServiceRegistration<Servlet> registration = context.registerService(Servlet.class, servlet, props);
        if (registration == null) {
            throw new IllegalStateException("Servlet registration failed: " + name);
        }
        return registration;
    }

    public static void unregister(@Nullable ServiceRegistration<Servlet> registration) {
        if (registration != null) {
            try {
                registration.unregister();
            } catch (IllegalStateException e) {
                // already unregistered
            }
        }
    }
}

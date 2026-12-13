package org.openhab.binding.soundcloud.internal.servlet;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publishes a {@link RequestHandler} with the servlet API of the running openHAB, so that one JAR works on every
 * openHAB 5.x. Both APIs are optional imports, their classes are only loaded when the API exists.
 */
@NonNullByDefault
public final class Servlets {

    private static final Logger LOGGER = LoggerFactory.getLogger(Servlets.class);

    private Servlets() {
    }

    /**
     * @param name unique servlet name
     * @param path base path, paths below it are served too
     * @return the registration, close it with {@link #unregister}
     */
    public static AutoCloseable register(String name, RequestHandler handler, String path) {
        Bundle bundle = FrameworkUtil.getBundle(Servlets.class);
        BundleContext context = bundle == null ? null : bundle.getBundleContext();
        if (context == null) {
            throw new IllegalStateException("Bundle context not available");
        }
        List<AutoCloseable> registrations = new ArrayList<>();
        if (isAvailable("jakarta.servlet.http.HttpServlet")) {
            registrations.add(JakartaRegistration.register(context, name, handler, path, path + "/*"));
        }
        if (isAvailable("javax.servlet.http.HttpServlet") && isAvailable("org.osgi.service.http.HttpService")) {
            AutoCloseable javax = JavaxRegistration.track(context, handler, path);
            if (javax != null) {
                registrations.add(javax);
            }
        }
        if (registrations.isEmpty()) {
            throw new IllegalStateException("No servlet API found");
        }
        return () -> registrations.forEach(Servlets::unregister);
    }

    public static void unregister(@Nullable AutoCloseable registration) {
        if (registration != null) {
            try {
                registration.close();
            } catch (Exception e) {
                LOGGER.debug("Cannot unregister a servlet: {}", e.getMessage());
            }
        }
    }

    private static boolean isAvailable(String className) {
        try {
            Class.forName(className, false, Servlets.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}

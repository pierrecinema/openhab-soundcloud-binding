package org.openhab.binding.soundcloud.internal.servlet;

import java.util.Hashtable;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;

import jakarta.servlet.Servlet;

/** openHAB 5.3 and later (Jetty 12): OSGi servlet whiteboard. */
@NonNullByDefault
final class JakartaRegistration {

    private JakartaRegistration() {
    }

    static AutoCloseable register(BundleContext context, String name, RequestHandler handler, String... patterns) {
        Hashtable<String, Object> properties = new Hashtable<>();
        properties.put("osgi.http.whiteboard.servlet.name", name);
        properties.put("osgi.http.whiteboard.servlet.pattern", patterns);
        properties.put("osgi.http.whiteboard.context.select", "(osgi.http.whiteboard.context.name=default)");
        ServiceRegistration<Servlet> registration = context.registerService(Servlet.class,
                new JakartaServlet(handler), properties);
        return registration::unregister;
    }
}

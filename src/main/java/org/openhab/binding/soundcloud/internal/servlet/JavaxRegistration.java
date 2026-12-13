package org.openhab.binding.soundcloud.internal.servlet;

import javax.servlet.ServletException;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceReference;
import org.osgi.service.http.HttpService;
import org.osgi.service.http.NamespaceException;
import org.osgi.util.tracker.ServiceTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** openHAB up to 5.2 (Jetty 9): OSGi HTTP service. The service is tracked, it may start after the binding. */
@NonNullByDefault({})
final class JavaxRegistration extends ServiceTracker<HttpService, HttpService> {

    private final Logger logger = LoggerFactory.getLogger(JavaxRegistration.class);
    private final RequestHandler handler;
    private final String path;

    private JavaxRegistration(BundleContext context, RequestHandler handler, String path) {
        super(context, HttpService.class, null);
        this.handler = handler;
        this.path = path;
    }

    static @Nullable AutoCloseable track(BundleContext context, RequestHandler handler, String path) {
        JavaxRegistration registration = new JavaxRegistration(context, handler, path);
        registration.open();
        return registration::close;
    }

    @Override
    public HttpService addingService(ServiceReference<HttpService> reference) {
        HttpService httpService = super.addingService(reference);
        try {
            // the HTTP service also serves all paths below the alias
            httpService.registerServlet(path, new JavaxServlet(handler), null, null);
        } catch (ServletException | NamespaceException e) {
            logger.warn("Cannot register the servlet at {}: {}", path, e.getMessage());
        }
        return httpService;
    }

    @Override
    public void removedService(ServiceReference<HttpService> reference, HttpService httpService) {
        try {
            httpService.unregister(path);
        } catch (IllegalArgumentException e) {
            // not registered
        }
        super.removedService(reference, httpService);
    }
}

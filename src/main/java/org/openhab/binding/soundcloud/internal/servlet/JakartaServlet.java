package org.openhab.binding.soundcloud.internal.servlet;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/** jakarta.servlet adapter for a {@link RequestHandler}. */
@NonNullByDefault({})
final class JakartaServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    private final transient RequestHandler handler;

    JakartaServlet(RequestHandler handler) {
        this.handler = handler;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handler.get(new ServletExchange(req, resp));
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handler.post(new ServletExchange(req, resp));
    }

    @Override
    protected void doOptions(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        handler.options(new ServletExchange(req, resp));
    }

    private static final class ServletExchange implements Exchange {

        private final HttpServletRequest req;
        private final HttpServletResponse resp;

        ServletExchange(HttpServletRequest req, HttpServletResponse resp) {
            this.req = req;
            this.resp = resp;
        }

        @Override
        public @Nullable String getParameter(String name) {
            return req.getParameter(name);
        }

        @Override
        public @Nullable String getHeader(String name) {
            return req.getHeader(name);
        }

        @Override
        public String getRequestURL() {
            return req.getRequestURL().toString();
        }

        @Override
        public @Nullable String getQueryString() {
            return req.getQueryString();
        }

        @Override
        public void setStatus(int status) {
            resp.setStatus(status);
        }

        @Override
        public void sendError(int status, String message) throws IOException {
            resp.sendError(status, message);
        }

        @Override
        public void setHeader(String name, String value) {
            resp.setHeader(name, value);
        }

        @Override
        public void setContentType(String type) {
            resp.setContentType(type);
        }

        @Override
        public void setCharacterEncoding(String encoding) {
            resp.setCharacterEncoding(encoding);
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            return resp.getWriter();
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return resp.getOutputStream();
        }
    }
}

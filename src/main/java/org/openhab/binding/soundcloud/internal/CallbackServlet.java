package org.openhab.binding.soundcloud.internal;

import java.io.IOException;
import java.util.Map;
import java.util.function.Function;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.soundcloud.internal.servlet.Exchange;
import org.openhab.binding.soundcloud.internal.servlet.RequestHandler;

/** SoundCloud sends the browser here after the login. The state value tells which thing asked for it. */
@NonNullByDefault
class CallbackServlet implements RequestHandler {

    // Some browsers deliver the answer behind '#', which is not sent to the server
    private static final String FROM_FRAGMENT = "<script>if(location.hash.length>1&&!location.search)"
            + "location.replace(location.pathname+'?'+location.hash.substring(1));</script>";

    private final Map<String, Function<String, @Nullable String>> authorizations;

    CallbackServlet(Map<String, Function<String, @Nullable String>> authorizations) {
        this.authorizations = authorizations;
    }

    @Override
    public void get(Exchange exchange) throws IOException {
        String code = exchange.getParameter("code");
        String error = exchange.getParameter("error");
        String state = exchange.getParameter("state");
        if (error != null) {
            send(exchange, false, "SoundCloud refused the authorization: " + error, "");
        } else if (code == null || code.isBlank()) {
            send(exchange, false, "No authorization code received.", FROM_FRAGMENT);
        } else {
            Function<String, @Nullable String> authorization = state == null ? null : authorizations.get(state);
            if (authorization == null) {
                send(exchange, false, "This link is no longer valid. Open the current link shown at the thing.", "");
                return;
            }
            String failure = authorization.apply(code);
            if (failure == null) {
                send(exchange, true, "You can close this window.", "");
            } else {
                send(exchange, false, failure, "");
            }
        }
    }

    private static void send(Exchange exchange, boolean success, String text, String script) throws IOException {
        exchange.setContentType("text/html; charset=utf-8");
        exchange.setHeader("Cache-Control", "no-store");
        exchange.setStatus(200);
        exchange.getWriter()
                .print("<!DOCTYPE html><html><head><meta charset='utf-8'><title>SoundCloud</title></head>"
                        + "<body style='font-family:sans-serif;text-align:center;margin-top:80px'><h2>"
                        + (success ? "&#10003; SoundCloud is connected" : "&#10007; SoundCloud is not connected")
                        + "</h2><p>" + escape(text) + "</p>" + script + "</body></html>");
        exchange.getWriter().flush();
    }

    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}

package org.openhab.binding.soundcloud.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.openhab.binding.soundcloud.internal.servlet.Exchange;
import org.openhab.binding.soundcloud.internal.servlet.RequestHandler;

class ServletTest {

    private int error;

    private String get(RequestHandler handler, String url, Map<String, String> parameters) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        PrintWriter writer = new PrintWriter(body);
        error = 0;
        handler.get((Exchange) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[] { Exchange.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getParameter" -> parameters.get(args[0]);
                    case "getRequestURL" -> url;
                    case "getWriter" -> writer;
                    case "getOutputStream" -> body;
                    case "sendError" -> {
                        error = (int) args[0];
                        yield null;
                    }
                    default -> null;
                }));
        writer.flush();
        return body.toString();
    }

    @Test
    void deliversOnlyPublishedStreams() throws IOException {
        StreamServlet servlet = new StreamServlet();
        String id = servlet.addPlaylist("#EXTM3U");
        assertEquals("#EXTM3U", get(servlet, "http://oh:8080/soundcloud/seek/" + id + ".m3u8", Map.of()));
        assertEquals("", get(servlet, "http://oh:8080/soundcloud/seek/seek.mp3",
                Map.of("url", "http://127.0.0.1/private", "from", "0", "type", "mp3")));
        assertEquals(404, error);
    }

    @Test
    void forgetsOldStreams() throws IOException {
        StreamServlet servlet = new StreamServlet();
        String first = servlet.addPlaylist("first");
        for (int i = 0; i < 30; i++) {
            servlet.addPlaylist("x");
        }
        get(servlet, "/" + first + ".m3u8", Map.of());
        assertEquals(404, error);
    }

    @Test
    void callbackReachesTheThingWithTheState() throws IOException {
        List<String> codes = new ArrayList<>();
        CallbackServlet servlet = new CallbackServlet(Map.of("one", code -> {
            codes.add("one:" + code);
            return null;
        }, "two", code -> "failed <b>"));
        assertTrue(get(servlet, "/", Map.of("code", "c", "state", "one")).contains("SoundCloud is connected"));
        assertEquals(List.of("one:c"), codes);
        String failed = get(servlet, "/", Map.of("code", "c", "state", "two"));
        assertTrue(failed.contains("is not connected"));
        assertTrue(failed.contains("failed &lt;b&gt;"));
        assertTrue(get(servlet, "/", Map.of("code", "c", "state", "other")).contains("is not connected"));
        assertTrue(get(servlet, "/", Map.of("code", "c")).contains("is not connected"));
        assertEquals(1, codes.size());
    }

    @Test
    void callbackEscapesTheError() throws IOException {
        String page = get(new CallbackServlet(Map.of()), "/", Map.of("error", "<script>alert(1)</script>"));
        assertFalse(page.contains("<script>"));
    }
}

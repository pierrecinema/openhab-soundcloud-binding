package org.openhab.binding.soundcloud.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.binding.soundcloud.internal.servlet.Exchange;
import org.openhab.binding.soundcloud.internal.servlet.RequestHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Delivers streams that start in the middle of a track: GET /soundcloud/seek/{id}.m3u8 or .mp3
 *
 * Only streams published by the binding are available, under a random id. The servlet never loads an address given by
 * the client. The Chromecast loads playlists with XHR and needs the CORS headers.
 */
@NonNullByDefault
class StreamServlet implements RequestHandler {

    private static final int MAX_STREAMS = 30;

    private record Stream(@Nullable String playlist, String url, long byteOffset) {
    }

    private final Logger logger = LoggerFactory.getLogger(StreamServlet.class);
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Map<String, Stream> streams = new LinkedHashMap<>();

    String addPlaylist(String content) {
        return add(new Stream(content, "", 0));
    }

    String addMp3(String url, long byteOffset) {
        return add(new Stream(null, url, byteOffset));
    }

    private String add(Stream stream) {
        String id = UUID.randomUUID().toString();
        synchronized (streams) {
            streams.put(id, stream);
            if (streams.size() > MAX_STREAMS) {
                streams.remove(streams.keySet().iterator().next());
            }
        }
        return id;
    }

    @Override
    public void options(Exchange exchange) throws IOException {
        addCorsHeaders(exchange);
        exchange.setStatus(204);
    }

    @Override
    public void get(Exchange exchange) throws IOException {
        addCorsHeaders(exchange);
        String path = exchange.getRequestURL();
        String id = path.substring(path.lastIndexOf('/') + 1).replaceFirst("\\.\\w+$", "");
        Stream stream;
        synchronized (streams) {
            stream = streams.get(id);
        }
        if (stream == null) {
            exchange.sendError(404, "Unknown stream");
            return;
        }
        String playlist = stream.playlist();
        if (playlist != null) {
            exchange.setContentType("application/vnd.apple.mpegurl");
            exchange.setStatus(200);
            exchange.getOutputStream().write(playlist.getBytes(StandardCharsets.UTF_8));
        } else {
            sendMp3(stream, exchange);
        }
    }

    private void sendMp3(Stream stream, Exchange exchange) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(stream.url())).timeout(Duration.ofSeconds(30))
                .header("Range", "bytes=" + stream.byteOffset() + "-").build();
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exchange.sendError(503, "Interrupted");
            return;
        } catch (IOException e) {
            logger.warn("Cannot load the MP3 stream: {}", e.getMessage());
            exchange.sendError(502, "SoundCloud is not reachable");
            return;
        }
        try (InputStream in = response.body()) {
            if (response.statusCode() != 206 && response.statusCode() != 200) {
                logger.warn("SoundCloud answered HTTP {} for the MP3 stream", response.statusCode());
                exchange.sendError(502, "SoundCloud returned " + response.statusCode());
                return;
            }
            exchange.setContentType("audio/mpeg");
            exchange.setStatus(200);
            response.headers().firstValue("content-length").ifPresent(l -> exchange.setHeader("Content-Length", l));
            OutputStream out = exchange.getOutputStream();
            in.transferTo(out);
        } catch (IOException e) {
            // normal when the Chromecast stops or loads another stream
            logger.debug("MP3 stream ended early: {}", e.getMessage());
        }
    }

    private static void addCorsHeaders(Exchange exchange) {
        exchange.setHeader("Access-Control-Allow-Origin", "*");
        exchange.setHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
        exchange.setHeader("Access-Control-Allow-Headers", "Range, Content-Type");
        exchange.setHeader("Access-Control-Expose-Headers", "Content-Length, Content-Range");
    }
}

package tr.bitforge.tenedos.server.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;

/**
 * Programmable HTTP upstream used by the integration tests.
 *
 * <ul>
 *   <li>{@code /health} — liveness</li>
 *   <li>{@code /slow...?delayMs=N} — sleeps (default 600ms)</li>
 *   <li>{@code /failing...} — always 503</li>
 *   <li>{@code /shadow/stats} — mirrored-request counters</li>
 *   <li>anything else — echoes method, path and body size</li>
 * </ul>
 */
public final class StubBackend implements AutoCloseable {

    private final HttpServer server;
    private final String instance;
    private final LongAdder total = new LongAdder();
    private final LongAdder shadow = new LongAdder();

    private StubBackend(HttpServer server, String instance) {
        this.server = server;
        this.instance = instance;
    }

    public static StubBackend start(String instance) {
        try {
            HttpServer server = HttpServer.create(
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            StubBackend backend = new StubBackend(server, instance);
            server.createContext("/", backend::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
            return backend;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + port());
    }

    public long shadowRequests() {
        return shadow.sum();
    }

    public long totalRequests() {
        return total.sum();
    }

    private void handle(HttpExchange exchange) throws IOException {
        total.increment();
        if (exchange.getRequestHeaders().getFirst("x-tenedos-shadow") != null) {
            shadow.increment();
        }
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();

        if (path.equals("/health")) {
            respond(exchange, 200, "{\"status\":\"UP\"}");
            return;
        }
        if (path.startsWith("/shadow/stats")) {
            respond(exchange, 200, "{\"instance\":\"" + instance + "\",\"shadowRequests\":"
                    + shadow.sum() + ",\"totalRequests\":" + total.sum() + "}");
            return;
        }
        if (path.startsWith("/failing")) {
            respond(exchange, 503, "{\"error\":\"injected 503\",\"instance\":\"" + instance + "\"}");
            return;
        }
        long delay = queryDelay(exchange);
        if (path.startsWith("/slow")) {
            sleep(delay > 0 ? delay : 600);
        } else if (delay > 0) {
            sleep(delay);
        }
        respond(exchange, 200, "{\"instance\":\"" + instance + "\",\"path\":\"" + path
                + "\",\"method\":\"" + exchange.getRequestMethod() + "\",\"bodyBytes\":" + body.length
                + ",\"shadow\":" + (exchange.getRequestHeaders().getFirst("x-tenedos-shadow") != null)
                + "}");
    }

    private static long queryDelay(HttpExchange exchange) {
        String query = exchange.getRequestURI().getQuery();
        if (query == null) {
            return 0;
        }
        for (String part : query.split("&")) {
            if (part.startsWith("delayMs=")) {
                try {
                    return Long.parseLong(part.substring("delayMs=".length()));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

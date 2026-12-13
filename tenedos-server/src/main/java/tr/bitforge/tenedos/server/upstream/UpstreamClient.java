package tr.bitforge.tenedos.server.upstream;

import tr.bitforge.tenedos.core.FailureKind;
import tr.bitforge.tenedos.server.config.ProxyProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;

/**
 * Upstream transport built on the JDK HTTP client. It gives us HTTP/1.1 and HTTP/2 negotiation,
 * connection pooling, per-request timeouts and streamed response bodies without adding another
 * Netty stack to the proxy.
 */
@Component
public class UpstreamClient {

    private final HttpClient client;
    private final Duration connectTimeout;

    public UpstreamClient(ProxyProperties properties) {
        this.connectTimeout = Duration.ofMillis(properties.upstream().connectTimeoutMillis());
        this.client = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .build();
    }

    public CompletableFuture<UpstreamResponse> send(URI target, String method,
                                                   Map<String, List<String>> headers, byte[] body,
                                                   Duration timeout, String requestId, int attempt) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .timeout(timeout)
                .method(method, body.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach((name, values) -> {
            if (ProxyHeaders.forwardableHeader(name)) {
                values.forEach(value -> builder.header(name, value));
            }
        });
        builder.header("x-request-id", requestId);
        builder.header("x-tenedos-attempt", Integer.toString(attempt));
        return client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(response -> new UpstreamResponse(
                        response.statusCode(), response.headers().map(), response.body()));
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    /** Maps JDK client failures onto the core failure taxonomy. */
    public static FailureKind classify(Throwable error) {
        Throwable cause = error;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof HttpConnectTimeoutException || cause instanceof HttpTimeoutException) {
            return FailureKind.TIMEOUT;
        }
        if (cause instanceof ConnectException || cause instanceof UnresolvedAddressException) {
            return FailureKind.CONNECT_FAILURE;
        }
        if (cause instanceof IOException) {
            return FailureKind.PROTOCOL_ERROR;
        }
        return FailureKind.PROTOCOL_ERROR;
    }
}

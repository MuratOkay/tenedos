package tr.bitforge.tenedos.server.upstream;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

/** A streamed upstream response. The caller owns {@link #body()} and must close it. */
public record UpstreamResponse(int status, Map<String, List<String>> headers, InputStream body)
        implements AutoCloseable {

    public long contentLength() {
        return ProxyHeaders.contentLength(headers);
    }

    public String header(String name) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    @Override
    public void close() {
        try {
            body.close();
        } catch (IOException ignored) {
            // stream already closed
        }
    }
}

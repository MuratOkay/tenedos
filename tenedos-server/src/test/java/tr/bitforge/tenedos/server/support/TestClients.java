package tr.bitforge.tenedos.server.support;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;

/** HTTP clients that trust the proxy's self-signed development certificate. */
public final class TestClients {

    private TestClients() {
    }

    public static HttpClient http11() {
        return client(HttpClient.Version.HTTP_1_1);
    }

    public static HttpClient http2() {
        return client(HttpClient.Version.HTTP_2);
    }

    public static HttpClient plain() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    private static HttpClient client(HttpClient.Version version) {
        return HttpClient.newBuilder()
                .version(version)
                .sslContext(trustAll())
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    public static HttpRequest get(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
    }

    public static HttpRequest get(URI uri, String header, String value) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header(header, value).GET().build();
    }

    private static SSLContext trustAll() {
        try {
            TrustManager manager = new X509ExtendedTrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
                }

                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
                }

                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{manager}, new SecureRandom());
            return context;
        } catch (Exception e) {
            throw new IllegalStateException("cannot build trust-all SSL context", e);
        }
    }
}

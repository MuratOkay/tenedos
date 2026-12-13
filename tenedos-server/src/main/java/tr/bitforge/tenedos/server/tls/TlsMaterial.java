package tr.bitforge.tenedos.server.tls;

import tr.bitforge.tenedos.server.config.ProxyProperties;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.incubator.codec.http3.Http3;
import io.netty.incubator.codec.quic.QuicSslContext;
import io.netty.incubator.codec.quic.QuicSslContextBuilder;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLException;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Arrays;

/**
 * Loads the PKCS#12 key material once and exposes both TLS flavours:
 * a Netty {@link SslContext} with ALPN ({@code h2}, {@code http/1.1}) and a
 * BoringSSL-backed {@link QuicSslContext} with ALPN {@code h3}.
 */
@Component
public class TlsMaterial {

    private final PrivateKey privateKey;
    private final X509Certificate[] certificateChain;

    public TlsMaterial(ProxyProperties properties, ResourceLoader resourceLoader) {
        ProxyProperties.Tls tls = properties.tls();
        Resource resource = resourceLoader.getResource(tls.keystore());
        char[] password = tls.password().toCharArray();
        try (InputStream input = resource.getInputStream()) {
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(input, password);
            String alias = keyStore.containsAlias(tls.alias()) ? tls.alias() : firstAlias(keyStore);
            this.privateKey = (PrivateKey) keyStore.getKey(alias, password);
            Certificate[] chain = keyStore.getCertificateChain(alias);
            if (privateKey == null || chain == null || chain.length == 0) {
                throw new IllegalStateException("keystore '" + tls.keystore() + "' has no key chain for alias '" + alias + "'");
            }
            this.certificateChain = Arrays.stream(chain)
                    .map(certificate -> (X509Certificate) certificate)
                    .toArray(X509Certificate[]::new);
        } catch (Exception e) {
            throw new IllegalStateException("cannot load TLS keystore " + tls.keystore(), e);
        }
    }

    private static String firstAlias(KeyStore keyStore) throws Exception {
        var aliases = keyStore.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            if (keyStore.isKeyEntry(alias)) {
                return alias;
            }
        }
        throw new IllegalStateException("keystore contains no key entry");
    }

    public SslContext tlsServerContext() throws SSLException {
        ApplicationProtocolConfig alpn = new ApplicationProtocolConfig(
                ApplicationProtocolConfig.Protocol.ALPN,
                ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                "h2", "http/1.1");
        return SslContextBuilder.forServer(privateKey, certificateChain)
                .protocols("TLSv1.3", "TLSv1.2")
                .applicationProtocolConfig(alpn)
                .build();
    }

    public QuicSslContext quicServerContext() {
        return QuicSslContextBuilder.forServer(privateKey, null, certificateChain)
                .applicationProtocols(Http3.supportedApplicationProtocols())
                .build();
    }

    public PrivateKey privateKey() {
        return privateKey;
    }

    public X509Certificate[] certificateChain() {
        return certificateChain.clone();
    }

    /** Optional: used by tests/embedders that build their own key manager. */
    public KeyManagerFactory keyManagerFactory() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("tenedos", privateKey, new char[0], certificateChain);
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keyStore, new char[0]);
        return factory;
    }
}

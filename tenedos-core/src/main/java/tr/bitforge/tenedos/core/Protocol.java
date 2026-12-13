package tr.bitforge.tenedos.core;

/** Client-facing protocol of a proxied request. */
public enum Protocol {

    HTTP_1_1("http1"),
    HTTP_2("http2"),
    HTTP_3("http3"),
    GRPC("grpc");

    private final String tag;

    Protocol(String tag) {
        this.tag = tag;
    }

    public String tag() {
        return tag;
    }
}

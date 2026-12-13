package tr.bitforge.tenedos.server.grpc;

import io.grpc.MethodDescriptor;

import java.io.InputStream;

/**
 * Raw pass-through marshallers. The proxy never parses protobuf: it forwards framed gRPC messages
 * untouched, which makes it work for any service without generated code or schema knowledge.
 */
public final class GrpcDescriptors {

    private static final MethodDescriptor.Marshaller<InputStream> RAW =
            new MethodDescriptor.Marshaller<>() {
                @Override
                public InputStream stream(InputStream value) {
                    return value;
                }

                @Override
                public InputStream parse(InputStream stream) {
                    return stream;
                }
            };

    private GrpcDescriptors() {
    }

    public static MethodDescriptor<InputStream, InputStream> dynamic(String fullMethodName) {
        return MethodDescriptor.<InputStream, InputStream>newBuilder()
                .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                .setFullMethodName(fullMethodName)
                .setRequestMarshaller(RAW)
                .setResponseMarshaller(RAW)
                .build();
    }
}

package tr.bitforge.tenedos.server.grpc;

import io.grpc.HandlerRegistry;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import tr.bitforge.tenedos.core.engine.AdaptiveEngine;

import java.util.List;

/**
 * Catch-all registry: grpc-java asks it about every method that is not registered as a service, so
 * the proxy transparently serves any {@code /package.Service/Method} without generated stubs.
 */
final class GrpcProxyHandlerRegistry extends HandlerRegistry {

    private final AdaptiveEngine engine;
    private final GrpcChannelPool channelPool;

    GrpcProxyHandlerRegistry(AdaptiveEngine engine, GrpcChannelPool channelPool) {
        this.engine = engine;
        this.channelPool = channelPool;
    }

    @Override
    public List<ServerServiceDefinition> getServices() {
        return List.of();
    }

    @Override
    public ServerMethodDefinition<?, ?> lookupMethod(String methodName, String authority) {
        return ServerMethodDefinition.create(GrpcDescriptors.dynamic(methodName),
                new GrpcProxyCallHandler(engine, channelPool, authority));
    }
}

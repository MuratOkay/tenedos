package tr.bitforge.tenedos.core.route;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RouteTableTest {

    private RouteTable table() {
        Route catchAll = new Route("catch-all", null, "/", "default", RoutePolicy.defaults(10));
        Route api = new Route("api", null, "/api", "api", RoutePolicy.defaults(10));
        Route orders = new Route("orders-v2", "orders.example.com", "/api/v2", "orders",
                RoutePolicy.defaults(10));
        return new RouteTable(List.of(catchAll, api, orders));
    }

    @Test
    void shouldMatchLongestPrefix() {
        RouteTable table = table();
        assertThat(table.match("localhost", "/api/orders").id()).isEqualTo("api");
        assertThat(table.match("localhost", "/api").id()).isEqualTo("api");
        assertThat(table.match("localhost", "/apix").id()).isEqualTo("catch-all");
        assertThat(table.match("localhost", "/other").id()).isEqualTo("catch-all");
    }

    @Test
    void shouldPreferHostSpecificRoute() {
        RouteTable table = table();
        assertThat(table.match("orders.example.com", "/api/v2/items").id()).isEqualTo("orders-v2");
        assertThat(table.match("localhost", "/api/v2/items").id()).isEqualTo("api");
    }

    @Test
    void shouldIgnorePortAndCaseInHost() {
        RouteTable table = table();
        assertThat(table.match("Orders.Example.com:8443", "/api/v2").id()).isEqualTo("orders-v2");
    }

    @Test
    void shouldNormalizePrefixes() {
        Route route = new Route("r", "*", "api/", "c", RoutePolicy.defaults(5));
        assertThat(route.host()).isNull();
        assertThat(route.pathPrefix()).isEqualTo("/api");
        assertThat(route.matches("anything", "/api/x")).isTrue();
    }

    @Test
    void shouldReturnNullWhenNothingMatches() {
        RouteTable table = new RouteTable(List.of(
                new Route("only", "a.example.com", "/x", "c", RoutePolicy.defaults(5))));
        assertThat(table.match("b.example.com", "/x")).isNull();
        assertThat(table.match("a.example.com", "/y")).isNull();
    }
}

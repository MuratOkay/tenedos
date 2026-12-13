package tr.bitforge.tenedos.core.route;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/** Ordered route table: most specific rule wins. */
public final class RouteTable {

    private final List<Route> routes;

    public RouteTable(Collection<Route> routes) {
        List<Route> ordered = new ArrayList<>(routes);
        ordered.sort(Comparator.comparingInt(Route::precedence).reversed());
        this.routes = List.copyOf(ordered);
    }

    public Route match(String host, String path) {
        for (Route route : routes) {
            if (route.matches(host, path)) {
                return route;
            }
        }
        return null;
    }

    public List<Route> routes() {
        return routes;
    }

    public Route byId(String id) {
        for (Route route : routes) {
            if (route.id().equals(id)) {
                return route;
            }
        }
        return null;
    }
}

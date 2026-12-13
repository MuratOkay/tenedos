package tr.bitforge.tenedos.core.cluster;

import java.util.List;
import java.util.Random;

/** Load balancing strategy over the currently selectable endpoints. */
public interface LoadBalancer {

    Endpoint pick(List<Endpoint> candidates, Random random);

    String strategy();
}

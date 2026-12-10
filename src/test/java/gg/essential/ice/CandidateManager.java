package gg.essential.ice;

import java.net.InetSocketAddress;
import java.util.List;

public class CandidateManager {
    private final List<InetSocketAddress> stunServers;
    private final List<InetSocketAddress> turnServers;

    public CandidateManager(List<InetSocketAddress> stunServers, List<InetSocketAddress> turnServers) {
        this.stunServers = stunServers;
        this.turnServers = turnServers;
    }

    public List<InetSocketAddress> stunServers() {
        return stunServers;
    }

    public List<InetSocketAddress> turnServers() {
        return turnServers;
    }
}

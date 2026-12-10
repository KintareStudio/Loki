package org.unmojang.loki.hooks;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

public final class EssentialHooks {
    private EssentialHooks() {}

    public static List<InetSocketAddress> withTurnPort(List<InetSocketAddress> addresses, int port) {
        List<InetSocketAddress> servers = new ArrayList<InetSocketAddress>(addresses.size());
        for (InetSocketAddress address : addresses) {
            servers.add(address.isUnresolved()
                    ? InetSocketAddress.createUnresolved(address.getHostName(), port)
                    : new InetSocketAddress(address.getAddress(), port));
        }
        return servers;
    }
}

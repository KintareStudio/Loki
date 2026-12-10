package gg.essential.network.connectionmanager;

import java.net.URI;

public class Connection {
    private static final URI CM_HOST_URI = URI.create("wss://connect.essential.gg/v1");

    public static URI uri() {
        return CM_HOST_URI;
    }
}

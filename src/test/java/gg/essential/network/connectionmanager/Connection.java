package gg.essential.network.connectionmanager;

import java.net.URI;
import java.nio.ByteBuffer;
import gg.essential.lib.websocket.handshake.ServerHandshake;

public class Connection {
    private static final URI CM_HOST_URI = URI.create("wss://connect.essential.gg/v1");
    public int framesSent;
    public int framesReceived;

    public static URI uri() {
        return CM_HOST_URI;
    }

    public void onOpen(ServerHandshake handshake) {}
    public void send(byte[] frame) { framesSent++; }
    public void onMessage(ByteBuffer frame) { framesReceived++; }
    private void onClosingOrClosed(int code, String reason, boolean remote) {}
    public void close() { onClosingOrClosed(1000, "", false); }
}

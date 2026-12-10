package org.unmojang.loki.hooks;

import org.unmojang.loki.util.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class EssentialTurnTest {
    private static final String USER = "1983110000:minecraft:profile";
    private static final String SECRET = "example-turn-password";
    private static final String REALM = "example-turn-realm";
    private static final int HEADER = 20;

    public static void main(String[] args) throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        try (DatagramSocket client = new DatagramSocket(0, loopback);
             DatagramSocket relay = new DatagramSocket(0, loopback)) {
            client.setSoTimeout(3000);
            relay.setSoTimeout(3000);
            InetSocketAddress endpoint = new InetSocketAddress(loopback, relay.getLocalPort());
            List<byte[]> sent = new ArrayList<>();
            EssentialTurn.Transport websocket = sent::add;
            EssentialTurn.opened(websocket);
            UUID peer = UUID.randomUUID();
            EssentialTurn.prepare(peer);
            check(sent.size() == 2, "register and request credentials");
            ByteBuffer request = ByteBuffer.wrap(sent.get(1));
            request.getInt();
            byte[] id = new byte[request.getInt()];
            request.get(id);
            byte[] requestBody = new byte[request.getInt()];
            request.get(requestBody);
            check(new Json.JSONObject(text(requestBody)).getString("a").equals(peer.toString()), "request targets invited peer");
            check(!EssentialTurn.receive(websocket, frame(0, "", new Json.JSONObject()
                    .put("a", "kintare.ServerTurnCredentialsPacket").put("b", 45))), "registration remains visible to native codec");
            check(EssentialTurn.receive(websocket, frame(45, text(id), new Json.JSONObject()
                    .put("urls", new Json.JSONArray().put("turn:127.0.0.1:3478?transport=tcp")
                            .put("turn:127.0.0.1:" + relay.getLocalPort() + "?transport=udp"))
                    .put("username", USER).put("credential", SECRET)
                    .put("expiresAt", System.currentTimeMillis() / 1000L + 300))), "credentials stay out of Essential logs");
            check(EssentialTurn.servers().equals(Arrays.asList(endpoint)), "select the Signaling UDP relay");

            byte[] allocate = stun(3, new byte[12], attr(0x19, new byte[] {17, 0, 0, 0}));
            byte[] refreshId = new byte[12];
            Arrays.fill(refreshId, (byte) 92);
            byte[] refresh = stun(4, refreshId, new byte[0]);
            ExecutorService server = Executors.newSingleThreadExecutor();
            try {
                Future<?> exchanged = server.submit(() -> {
                    DatagramPacket first = receive(relay);
                    byte[] initial = bytes(first);
                    check(get(initial, 8) == null, "first Allocate asks for the nonce");
                    send(relay, first, stun(0x113, transaction(initial), attrs(
                            attr(9, new byte[] {0, 0, 4, 1}), attr(0x14, bytes(REALM)), attr(0x15, bytes("nonce")))));
                    DatagramPacket second = receive(relay);
                    byte[] authorized = bytes(second);
                    check(!Arrays.equals(transaction(initial), transaction(authorized)), "challenge retry uses a new transaction ID");
                    check(text(get(authorized, 6)).equals(USER) && text(get(authorized, 0x15)).equals("nonce"), "credentials applied");
                    check(Arrays.equals(get(authorized, 8), hmac(authorized)), "Allocate HMAC uses the Signaling credential");
                    byte[] signed = signedReply(0x103, transaction(authorized));
                    byte[] forged = stun(0x103, transaction(authorized), attrs(
                            attr(0x8022, bytes("forged")), attr(8, new byte[20])));
                    send(relay, second, forged);
                    send(relay, second, signed);

                    DatagramPacket third = receive(relay);
                    byte[] authenticatedRefresh = bytes(third);
                    check(Arrays.equals(get(authenticatedRefresh, 8), hmac(authenticatedRefresh)), "Refresh reuses authentication");
                    send(relay, third, signedReply(0x104, transaction(authenticatedRefresh)));
                    return null;
                });
                TurnDatagrams.send(client, new DatagramPacket(allocate, allocate.length, endpoint));
                DatagramPacket reply = new DatagramPacket(new byte[1500], 1500);
                TurnDatagrams.receive(client, reply);
                check(Arrays.equals(transaction(bytes(reply)), transaction(allocate)), "restore the game transaction after authenticating");
                check(get(bytes(reply), 8) == null && reply.getLength() == HEADER, "deliver the verified response in the native format");
                TurnDatagrams.send(client, new DatagramPacket(refresh, refresh.length, endpoint));
                TurnDatagrams.receive(client, reply);
                check(Arrays.equals(transaction(bytes(reply)), refreshId), "forward authenticated refresh");
                exchanged.get(3, TimeUnit.SECONDS);
            } finally {
                server.shutdownNow();
                EssentialTurn.closed(websocket);
            }
            check(EssentialTurn.servers().isEmpty(), "disconnect clears credentials");
        }
        System.out.println("Essential TURN credentials and authenticated UDP exchange passed");
    }

    private static ByteBuffer frame(int type, String id, Json.JSONObject json) {
        byte[] body = bytes(json.toString());
        return (ByteBuffer) ByteBuffer.allocate(12 + id.length() + body.length).putInt(type).putInt(id.length())
                .put(bytes(id)).putInt(body.length).put(body).flip();
    }

    private static byte[] signedReply(int type, byte[] id) throws Exception {
        byte[] reply = stun(type, id, attr(8, new byte[20]));
        System.arraycopy(hmac(reply), 0, reply, reply.length - 20, 20);
        return reply;
    }

    private static byte[] hmac(byte[] packet) throws Exception {
        byte[] key = MessageDigest.getInstance("MD5").digest(bytes(USER + ":" + REALM + ":" + SECRET));
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(key, "HmacSHA1"));
        return mac.doFinal(Arrays.copyOf(packet, packet.length - 24));
    }

    private static byte[] stun(int type, byte[] id, byte[] attributes) {
        return ByteBuffer.allocate(HEADER + attributes.length).putShort((short) type).putShort((short) attributes.length)
                .putInt(0x2112a442).put(id).put(attributes).array();
    }

    private static byte[] attr(int type, byte[] value) {
        return ByteBuffer.allocate(4 + ((value.length + 3) & ~3)).putShort((short) type)
                .putShort((short) value.length).put(value).array();
    }

    private static byte[] attrs(byte[]... attributes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] attribute : attributes) out.write(attribute);
        return out.toByteArray();
    }

    private static byte[] get(byte[] packet, int wanted) {
        ByteBuffer input = ByteBuffer.wrap(packet);
        input.position(HEADER);
        while (input.remaining() >= 4) {
            int type = input.getShort() & 65535;
            int length = input.getShort() & 65535;
            if (type == wanted) return Arrays.copyOfRange(packet, input.position(), input.position() + length);
            input.position(input.position() + ((length + 3) & ~3));
        }
        return null;
    }

    private static DatagramPacket receive(DatagramSocket socket) throws Exception {
        DatagramPacket packet = new DatagramPacket(new byte[1500], 1500);
        socket.receive(packet);
        return packet;
    }

    private static void send(DatagramSocket socket, DatagramPacket to, byte[] bytes) throws Exception {
        socket.send(new DatagramPacket(bytes, bytes.length, to.getSocketAddress()));
    }

    private static byte[] transaction(byte[] data) { return Arrays.copyOfRange(data, 8, HEADER); }
    private static byte[] bytes(DatagramPacket packet) { return Arrays.copyOf(packet.getData(), packet.getLength()); }
    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] data) { return new String(data, StandardCharsets.UTF_8); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}

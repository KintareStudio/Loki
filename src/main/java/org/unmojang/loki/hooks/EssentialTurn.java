package org.unmojang.loki.hooks;

import org.unmojang.loki.util.Json;

import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class EssentialTurn {
    private static final int REQUEST_TYPE = Integer.MAX_VALUE;
    private static final String REQUEST = "kintare.ClientTurnCredentialsPacket";
    private static final String RESPONSE = "kintare.ServerTurnCredentialsPacket";

    private static Transport connection;
    private static boolean registered;
    private static int replyType;
    private static Pending pending;
    private static Credentials credentials;

    private EssentialTurn() {}

    public interface Transport {
        void send(byte[] frame);
    }

    public static synchronized void opened(Transport transport) {
        reset();
        connection = transport;
    }

    public static synchronized void closed(Transport transport) {
        if (connection != transport) return;
        reset();
        connection = null;
    }

    private static void reset() {
        complete(null);
        registered = false;
        replyType = 0;
    }

    public static synchronized void prepare(UUID peer) {
        if (connection == null || peer == null || current()) return;
        if (pending != null && (pending.resolving || System.currentTimeMillis() < pending.deadline)) return;
        complete(null);
        pending = new Pending();
        try {
            if (!registered) {
                connection.send(frame(0, "", new Json.JSONObject().put("a", REQUEST).put("b", REQUEST_TYPE)));
                registered = true;
            }
            connection.send(frame(REQUEST_TYPE, pending.id, new Json.JSONObject().put("a", peer.toString())));
        } catch (RuntimeException e) {
            complete(null);
        }
    }

    public static synchronized boolean receive(Transport transport, ByteBuffer buffer) {
        if (connection != transport || buffer.remaining() < 12 || buffer.remaining() > 65536) return false;
        ByteBuffer input = buffer.duplicate();
        int type = input.getInt();
        int idLength = input.getInt();
        if ((idLength != 0 && idLength != 36) || input.remaining() < idLength + 4) return false;
        byte[] id = new byte[idLength];
        input.get(id);
        int bodyLength = input.getInt();
        if (bodyLength != input.remaining()) return false;
        if (type != 0 && (pending == null || !pending.id.equals(text(id)))) return replyType != 0 && type == replyType;

        byte[] json = new byte[bodyLength];
        input.get(json);
        try {
            Json.JSONObject body = new Json.JSONObject(text(json));
            if (type == 0) {
                if (RESPONSE.equals(body.optString("a"))) replyType = body.optInt("b");
                return false; // Essential still needs the native type registration.
            }
            if (type == replyType) resolve(pending, body);
            else complete(null);
        } catch (RuntimeException e) {
            if (type != 0) complete(null);
        }
        return type != 0;
    }

    private static void resolve(final Pending request, final Json.JSONObject body) {
        if (request.resolving) return;
        request.resolving = true;
        Thread resolver = new Thread(new Runnable() {
            public void run() {
                Credentials value = Credentials.parse(body);
                synchronized (EssentialTurn.class) {
                    if (pending == request) complete(value);
                }
            }
        }, "Loki Essential TURN resolver");
        resolver.setDaemon(true);
        resolver.start();
    }

    public static List<InetSocketAddress> servers() {
        Pending request;
        synchronized (EssentialTurn.class) { request = pending; }
        if (request != null) {
            try {
                request.ready.await(Math.max(0, request.deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Collections.emptyList();
            }
        }
        Credentials active;
        synchronized (EssentialTurn.class) { active = current() ? credentials : null; }
        return active == null ? Collections.<InetSocketAddress>emptyList() : active.servers;
    }

    static synchronized Credentials forServer(InetSocketAddress address) {
        return current() && credentials.servers.contains(address) ? credentials : null;
    }

    private static boolean current() {
        return credentials != null && credentials.expiresAt > System.currentTimeMillis() / 1000L + 30;
    }

    private static void complete(Credentials value) {
        credentials = value;
        if (pending != null) pending.ready.countDown();
        pending = null;
    }

    private static byte[] frame(int type, String id, Json.JSONObject json) {
        byte[] idBytes = utf8(id);
        byte[] body = utf8(json.toString());
        return ByteBuffer.allocate(12 + idBytes.length + body.length).putInt(type)
                .putInt(idBytes.length).put(idBytes).putInt(body.length).put(body).array();
    }

    static byte[] utf8(String value) {
        try { return value.getBytes("UTF-8"); }
        catch (UnsupportedEncodingException e) { throw new AssertionError(e); }
    }

    static String text(byte[] value) {
        try { return new String(value, "UTF-8"); }
        catch (UnsupportedEncodingException e) { throw new AssertionError(e); }
    }

    private static final class Pending {
        final String id = UUID.randomUUID().toString();
        final long deadline = System.currentTimeMillis() + 2500;
        final CountDownLatch ready = new CountDownLatch(1);
        boolean resolving;
    }

    static final class Credentials {
        final List<InetSocketAddress> servers;
        final String username;
        final String password;
        final long expiresAt;

        Credentials(List<InetSocketAddress> servers, String username, String password, long expiresAt) {
            this.servers = Collections.unmodifiableList(servers);
            this.username = username;
            this.password = password;
            this.expiresAt = expiresAt;
        }

        static Credentials parse(Json.JSONObject body) {
            Json.JSONArray urls = body.optJSONArray("urls");
            String username = body.optString("username");
            String password = body.optString("credential");
            long expiresAt = body.optLong("expiresAt");
            if (urls == null || urls.length() > 16 || username.length() == 0 || username.length() > 512
                    || password.length() == 0 || password.length() > 512 || expiresAt <= System.currentTimeMillis() / 1000L)
                return null;
            List<InetSocketAddress> servers = new ArrayList<InetSocketAddress>();
            for (int i = 0; i < urls.length(); i++) {
                String url = urls.optString(i);
                if (!url.startsWith("turn:") || url.startsWith("turn://")) continue;
                try {
                    URI address = new URI("turn://" + url.substring(5));
                    String transport = address.getRawQuery();
                    int port = address.getPort() == -1 ? 3478 : address.getPort();
                    if (address.getHost() == null || address.getUserInfo() != null || address.getRawFragment() != null
                            || address.getRawPath().length() != 0 || port < 1 || port > 65535
                            || (transport != null && !"transport=udp".equals(transport))) continue;
                    for (InetAddress ip : InetAddress.getAllByName(address.getHost())) {
                        InetSocketAddress server = new InetSocketAddress(ip, port);
                        if (!servers.contains(server)) servers.add(server);
                    }
                } catch (Exception ignored) {
                    // Keep other usable addresses advertised by Signaling.
                }
            }
            return servers.isEmpty() ? null : new Credentials(servers, username, password, expiresAt);
        }
    }
}

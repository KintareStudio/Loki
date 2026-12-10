package org.unmojang.loki.hooks;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;

/** Adds coturn long-term authentication to Essential's UDP TURN control messages. */
public final class TurnDatagrams {
    private static final int HEADER = 20;
    private static final int ALLOCATE = 3;
    private static final int USERNAME = 6;
    private static final int INTEGRITY = 8;
    private static final int ERROR = 9;
    private static final int REALM = 0x14;
    private static final int NONCE = 0x15;
    private static final int FINGERPRINT = 0x8028;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<DatagramSocket, Map<InetSocketAddress, Allocation>> SOCKETS =
            new WeakHashMap<DatagramSocket, Map<InetSocketAddress, Allocation>>();

    private TurnDatagrams() {}

    public static void send(DatagramSocket socket, DatagramPacket packet) throws IOException {
        int type = turnType(packet);
        if (type < 0 || (type & 0x0110) != 0) {
            socket.send(packet);
            return;
        }
        InetSocketAddress remote = (InetSocketAddress) packet.getSocketAddress();
        Allocation allocation = allocation(socket, remote, type == ALLOCATE);
        if (allocation == null) socket.send(packet);
        else sendTo(socket, remote, allocation.request(range(packet.getData(), packet.getOffset(), packet.getLength())));
    }

    public static void receive(DatagramSocket socket, DatagramPacket packet) throws IOException {
        int capacity = packet.getData().length - packet.getOffset();
        while (true) {
            packet.setLength(capacity);
            socket.receive(packet);
            int type = turnType(packet);
            if (type < 0 || (type & 0x0100) == 0) return;
            InetSocketAddress remote = (InetSocketAddress) packet.getSocketAddress();
            Allocation allocation = allocation(socket, remote, false);
            if (allocation == null) return;
            byte[] data = range(packet.getData(), packet.getOffset(), packet.getLength());
            byte[] nativeReply = allocation.response(socket, remote, data);
            if (nativeReply == null) continue;
            System.arraycopy(nativeReply, 0, packet.getData(), packet.getOffset(), nativeReply.length);
            packet.setLength(nativeReply.length);
            return;
        }
    }

    private static synchronized Allocation allocation(DatagramSocket socket, InetSocketAddress remote, boolean create) {
        Map<InetSocketAddress, Allocation> allocations = SOCKETS.get(socket);
        Allocation existing = allocations == null ? null : allocations.get(remote);
        if (existing != null || !create) return existing;
        EssentialTurn.Credentials credentials = EssentialTurn.forServer(remote);
        if (credentials == null) return null;
        if (allocations == null) {
            allocations = new HashMap<InetSocketAddress, Allocation>();
            SOCKETS.put(socket, allocations);
        }
        Allocation relay = new Allocation(credentials);
        allocations.put(remote, relay);
        return relay;
    }

    private static final class Allocation {
        private final EssentialTurn.Credentials credentials;
        private final Map<ByteBufferKey, Request> requests = new LinkedHashMap<ByteBufferKey, Request>();
        private byte[] realm;
        private byte[] nonce;

        Allocation(EssentialTurn.Credentials credentials) { this.credentials = credentials; }

        synchronized byte[] request(byte[] nativeFrame) throws IOException {
            ByteBufferKey id = new ByteBufferKey(nativeFrame);
            Request request = requests.get(id);
            if (request == null) {
                for (Iterator<Request> it = requests.values().iterator(); it.hasNext();) {
                    if (it.next().expires < System.currentTimeMillis()) it.remove();
                }
                if (requests.size() >= 64) requests.remove(requests.keySet().iterator().next());
                request = new Request(nativeFrame, id.bytes);
                requests.put(id, request);
            }
            return outbound(request);
        }

        private byte[] outbound(Request request) throws IOException {
            if (realm == null || nonce == null) return request.frame;
            request.key = longTermKey(credentials.username, realm, credentials.password);
            byte[] data = rekey(nativeAttributes(request.frame), request.wireId);
            ByteArrayOutputStream attrs = new ByteArrayOutputStream();
            attrs.write(data);
            attribute(attrs, USERNAME, EssentialTurn.utf8(credentials.username));
            attribute(attrs, REALM, realm);
            attribute(attrs, NONCE, nonce);
            byte[] unsigned = attrs.toByteArray();
            putWord(unsigned, 2, unsigned.length - HEADER + 24);
            ByteArrayOutputStream authenticated = new ByteArrayOutputStream();
            authenticated.write(unsigned);
            attribute(authenticated, INTEGRITY, mac(request.key, unsigned));
            return authenticated.toByteArray();
        }

        synchronized byte[] response(DatagramSocket socket, InetSocketAddress remote, byte[] data) throws IOException {
            byte[] wireId = new ByteBufferKey(data).bytes;
            Request request = null;
            ByteBufferKey nativeId = null;
            for (Map.Entry<ByteBufferKey, Request> entry : requests.entrySet()) {
                if (!Arrays.equals(wireId, entry.getValue().wireId)) continue;
                request = entry.getValue();
                nativeId = entry.getKey();
                break;
            }
            if (request == null || request.expires < System.currentTimeMillis() || method(data) != method(request.frame)) return null;
            int integrity = find(data, INTEGRITY);
            if (integrity != -1 && !verify(data, integrity, request.key)) return null;
            int error = find(data, ERROR);
            int code = error >= 0 && word(data, error + 2) >= 4
                    ? (data[error + 6] & 7) * 100 + (data[error + 7] & 255) : 0;
            if ((code == 401 && request.key == null) || (code == 438 && request.key != null)) {
                byte[] newRealm = value(data, REALM);
                byte[] newNonce = value(data, NONCE);
                if (++request.retries > 2 || newRealm == null || newNonce == null
                        || (realm != null && !Arrays.equals(realm, newRealm))) return null;
                realm = newRealm;
                nonce = newNonce;
                request.wireId = new byte[12];
                RANDOM.nextBytes(request.wireId);
                sendTo(socket, remote, outbound(request));
                return null;
            }
            if (request.key == null || integrity < 0) return null;
            requests.remove(nativeId);
            byte[] verified = range(data, 0, integrity);
            putWord(verified, 2, verified.length - HEADER);
            return rekey(verified, nativeId.bytes);
        }
    }

    private static final class Request {
        final byte[] frame;
        final long expires = System.currentTimeMillis() + 30000;
        byte[] wireId;
        byte[] key;
        int retries;

        Request(byte[] frame, byte[] wireId) { this.frame = frame; this.wireId = wireId; }
    }

    private static final class ByteBufferKey {
        final byte[] bytes;
        ByteBufferKey(byte[] frame) { bytes = range(frame, 8, 12); }
        public int hashCode() { return Arrays.hashCode(bytes); }
        public boolean equals(Object other) {
            return other instanceof ByteBufferKey && Arrays.equals(bytes, ((ByteBufferKey) other).bytes);
        }
    }

    private static int turnType(DatagramPacket packet) {
        int offset = packet.getOffset();
        int length = packet.getLength();
        byte[] data = packet.getData();
        if (length < HEADER || (data[offset] & 0xc0) != 0 || word(data, offset + 4) != 0x2112
                || word(data, offset + 6) != 0xa442 || word(data, offset + 2) != length - HEADER || (length & 3) != 0)
            return -1;
        int type = word(data, offset);
        return turnMethod(type & 0x3eef) ? type : -1;
    }

    private static int method(byte[] data) { return word(data, 0) & 0x3eef; }

    private static boolean turnMethod(int method) {
        return method == ALLOCATE || method == 4 || method == 8 || method == 9;
    }

    private static int find(byte[] data, int type) {
        for (int offset = HEADER; offset + 4 <= data.length;) {
            int length = word(data, offset + 2);
            int next = offset + 4 + ((length + 3) & ~3);
            if (next > data.length) return -1;
            if (word(data, offset) == type) return offset;
            offset = next;
        }
        return -1;
    }

    private static byte[] value(byte[] data, int type) {
        int offset = find(data, type);
        if (offset < 0) return null;
        int length = word(data, offset + 2);
        return length == 0 || length > 763 ? null : range(data, offset + 4, length);
    }

    private static byte[] nativeAttributes(byte[] data) {
        int integrity = find(data, INTEGRITY);
        int fingerprint = find(data, FINGERPRINT);
        int end = integrity >= 0 ? integrity : fingerprint >= 0 ? fingerprint : data.length;
        return range(data, 0, end);
    }

    private static byte[] rekey(byte[] frame, byte[] transaction) {
        // IPv6 XOR-address attributes are masked by both the cookie and the transaction ID.
        for (int offset = HEADER; offset + 4 <= frame.length;) {
            int length = word(frame, offset + 2);
            int next = offset + 4 + ((length + 3) & ~3);
            if (next > frame.length) break;
            int type = word(frame, offset);
            if ((type == 0x12 || type == 0x16 || type == 0x20) && length == 20 && frame[offset + 5] == 2) {
                for (int i = 0; i < 12; i++) frame[offset + 12 + i] ^= frame[8 + i] ^ transaction[i];
            }
            offset = next;
        }
        System.arraycopy(transaction, 0, frame, 8, 12);
        return frame;
    }

    static byte[] longTermKey(String user, byte[] realm, String password) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            digest.update(EssentialTurn.utf8(user + ":"));
            digest.update(realm);
            return digest.digest(EssentialTurn.utf8(":" + password));
        } catch (GeneralSecurityException e) { throw new IOException("TURN key derivation failed", e); }
    }

    private static boolean verify(byte[] data, int integrity, byte[] key) throws IOException {
        if (key == null || word(data, integrity + 2) != 20 || integrity + 24 > data.length) return false;
        byte[] prefix = range(data, 0, integrity);
        putWord(prefix, 2, integrity + 24 - HEADER);
        return MessageDigest.isEqual(mac(key, prefix), range(data, integrity + 4, 20));
    }

    private static byte[] mac(byte[] key, byte[] data) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) { throw new IOException("TURN packet authentication failed", e); }
    }

    private static void attribute(ByteArrayOutputStream out, int type, byte[] value) {
        out.write(type >>> 8);
        out.write(type);
        out.write(value.length >>> 8);
        out.write(value.length);
        out.write(value, 0, value.length);
        for (int i = value.length; (i & 3) != 0; i++) out.write(0);
    }

    private static int word(byte[] data, int offset) { return (data[offset] & 255) << 8 | (data[offset + 1] & 255); }

    private static void putWord(byte[] data, int offset, int value) {
        data[offset] = (byte) (value >>> 8);
        data[offset + 1] = (byte) value;
    }

    private static byte[] range(byte[] data, int offset, int length) {
        byte[] result = new byte[length];
        System.arraycopy(data, offset, result, 0, length);
        return result;
    }

    private static void sendTo(DatagramSocket socket, InetSocketAddress address, byte[] data) throws IOException {
        socket.send(new DatagramPacket(data, data.length, address));
    }
}

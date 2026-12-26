package org.unmojang.loki;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.*;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.unmojang.loki.transformers.EssentialTransformer;
import org.unmojang.loki.util.Json;

public class ServiceTransformersTest {
  public static void main(String[] args) throws Exception {
    List<Object> registered = new ArrayList<>();
    Instrumentation inst = (Instrumentation) Proxy.newProxyInstance(
            ServiceTransformersTest.class.getClassLoader(), new Class<?>[] {Instrumentation.class},
            (proxy, method, values) -> {
              if (!method.getName().equals("addTransformer")) throw new AssertionError(method);
              registered.add(values[0]);
              return null;
            });
    Json.JSONObject options = new Json.JSONObject();
    Json.JSONObject hosts = new Json.JSONObject();
    options.put("filteringAuthority", "http://invalid.test");
    hosts.put("connect.essential.gg", "http://invalid.test");
    ServiceTransformers.register(inst, new ServerRoutes("https://example.test", hosts), options);
    if (!registered.isEmpty()) throw new AssertionError("Invalid services should stay disabled");

    hosts.put("connect.essential.gg", "//neutral.example");
    System.setProperty("essential.sps.turn_hosts", "original.test");
    ServiceTransformers.register(inst, new ServerRoutes("https://provider.example", hosts), null);
    if (registered.size() != 1 || !"original.test".equals(System.getProperty("essential.sps.turn_hosts")))
        throw new AssertionError("WebSocket alone must preserve the provider's TURN settings");
    registered.clear();

    options.put("filteringAuthority", "https://filter.test");
    hosts.put("connect.essential.gg", "https://essential.independent.test:8443");
    options.put("essentialTurn", "turn:relay.test:3479?transport=udp");
    hosts.put("textures.minecraft.net", "https://skins.test");
    ServiceTransformers.register(inst, new ServerRoutes("https://example.test", hosts), options);
    if (registered.size() != 3 || !"relay.test".equals(System.getProperty("essential.sps.turn_hosts")))
      throw new AssertionError("Expected filtering, Essential and textures");
    if (!"https://filter.test/".equals(System.getProperty("Loki.filteringV1.authority")))
      throw new AssertionError("Filtering authority");
    EssentialTransformer transformer = (EssentialTransformer) registered.get(1);
    class IsolatedLoader extends ClassLoader {
      Class<?> loadFixture(String name) throws Exception {
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(name).accept(writer, 0);
        byte[] updated = transformer.transform(this, name.replace('.', '/'), null, null, writer.toByteArray());
        if (updated == null) throw new AssertionError("Essential transform did not match " + name);
        return defineClass(name, updated, 0, updated.length);
      }
    }
    IsolatedLoader loader = new IsolatedLoader();
    Class<?> connection = loader.loadFixture("gg.essential.network.connectionmanager.Connection");
    URI uri = (URI) connection.getMethod("uri").invoke(null);
    if (!"wss://essential.independent.test:8443/v1".equals(uri.toString())) throw new AssertionError("active WebSocket URI");

    Class<?> manager = loader.loadFixture("gg.essential.ice.CandidateManager");
    List<InetSocketAddress> addresses = Collections.singletonList(new InetSocketAddress("127.0.0.1", 3478));
    Object instance = manager.getConstructor(List.class, List.class).newInstance(addresses, addresses);
    List<?> turn = (List<?>) manager.getMethod("turnServers").invoke(instance);
    if (!new InetSocketAddress("127.0.0.1", 3479).equals(turn.get(0))) throw new AssertionError("active TURN port");
    if (manager.getMethod("stunServers").invoke(instance) != addresses) throw new AssertionError("STUN changed");

    EssentialTransformer authenticated = new EssentialTransformer("wss://signaling-mode.example/v1", 3478, true);
    String name = "gg.essential.network.connectionmanager.Connection";
    ClassWriter bytecode = new ClassWriter(0);
    new ClassReader(name).accept(bytecode, 0);
    byte[] updated = authenticated.transform(loader, name.replace('.', '/'), null, null, bytecode.toByteArray());
    Class<?> authenticatedConnection = new ClassLoader() {
      Class<?> loadFixture() { return defineClass(name, updated, 0, updated.length); }
    }.loadFixture();
    Object socket = authenticatedConnection.getConstructor().newInstance();
    authenticatedConnection.getMethod("onOpen", gg.essential.lib.websocket.handshake.ServerHandshake.class)
            .invoke(socket, new Object[] {null});
    org.unmojang.loki.hooks.EssentialTurn.prepare(UUID.randomUUID());
    if (authenticatedConnection.getField("framesSent").getInt(socket) != 2) throw new AssertionError("TURN request hooks");
    authenticatedConnection.getMethod("onMessage", ByteBuffer.class).invoke(socket, ByteBuffer.allocate(1));
    if (authenticatedConnection.getField("framesReceived").getInt(socket) != 1) throw new AssertionError("native frames pass through");
    authenticatedConnection.getMethod("close").invoke(socket);
  }
}

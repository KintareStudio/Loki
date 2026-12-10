package org.unmojang.loki;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.*;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.unmojang.loki.transformers.EssentialTransformer;
public class ServiceOverridesTest {
 private static void checkAgentRouting() throws Exception {
  HttpServer provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
  provider.createContext("/custom/", exchange -> {
   exchange.getResponseHeaders().set("X-Authlib-Injector-Api-Location", "api-root/");
   exchange.sendResponseHeaders(200, -1);
   exchange.close();
  });
  provider.createContext("/custom/api-root", exchange -> {
   byte[] document = "{\"meta\":{\"serverName\":\"Independent provider\"}}".getBytes("UTF-8");
   exchange.sendResponseHeaders(200, document.length);
   exchange.getResponseBody().write(document);
   exchange.close();
  });
  provider.start();
  try {
   String agent = "http://127.0.0.1:" + provider.getAddress().getPort() + "/custom/";
   System.setProperty("Loki.url", "https://ignored.invalid/");
   java.lang.reflect.Method init = LokiUtil.class.getDeclaredMethod("initAuthlibInjectorAPI", String.class);
   init.setAccessible(true);
   init.invoke(null, LokiUtil.authlibInjectorUrl(agent));
   if (!(agent + "api-root/minecraftservices").equals(System.getProperty("minecraft.api.services.host")))
    throw new AssertionError("agent argument and relative metadata location");
   if (!"Independent provider".equals(LokiUtil.SERVER_NAME)) throw new AssertionError("provider metadata");
   checkSignalingDiscovery(agent + "api-root/signaling");
   for (String host : ServiceOverrides.SIGNALING_HOSTS) {
    if (!(agent + "api-root/signaling").equals(RequestInterceptor.YGGDRASIL_MAP.get(host)))
     throw new AssertionError("Signaling fallback for " + host);
   }
  } finally {
   System.clearProperty("Loki.url");
   provider.stop(0);
  }
 }

 private static void checkSignalingDiscovery(String base) {
  org.unmojang.loki.util.Json.JSONObject endpoints = new org.unmojang.loki.util.Json.JSONObject(
      org.unmojang.loki.hooks.Hooks.getDiscoveryJson()).getJSONObject("discovery").getJSONObject("signaling").getJSONObject("endpoints");
  if (!(base + "/api/v1.0/configuration/java").equals(endpoints.getJSONObject("getConfiguration").getString("uri")))
   throw new AssertionError("signaling configuration discovery");
  if (!"{signalingUri}/ws/v1.0/messaging/connect/java".equals(endpoints.getJSONObject("connect").getString("uri")))
   throw new AssertionError("signaling connect template");
 }

 public static void main(String[] args) throws Exception {
  checkAgentRouting();
  Map<String,String> urls = new HashMap<String,String>();
  urls.put("realms", "https://realms.test/"); urls.put("filtering", "https://filtering.test");
  urls.put("api", "https://discovery.test/authlib-injector/api");
  urls.put("sessionserver", "https://sessions.test/");
  urls.put("signaling", "https://signaling.test/");
  Map<String,String> aliases = ServiceOverrides.apply(urls);
  RequestInterceptor.YGGDRASIL_MAP.putAll(aliases);
  checkSignalingDiscovery("https://signaling.test");
  if (!"https://signaling.test".equals(aliases.get("signaling-afd.franchise.minecraft-services.net"))) throw new AssertionError("production Signaling");
  if (!"https://signaling.test".equals(aliases.get("signaling-afd.stage-6fd5f759.franchise.minecraft-services.net"))) throw new AssertionError("staging Signaling");
  if (!"https://realms.test".equals(aliases.get("pc.realms.minecraft.net"))) throw new AssertionError("legacy Realm");
  if (!"https://realms.test".equals(aliases.get("java.frontend.realms.minecraft-services.net"))) throw new AssertionError("modern Realm");
  if (!"https://filtering.test/".equals(System.getProperty("Loki.filteringV1.authority"))) throw new AssertionError("Filtering authority");
  if (!"https://sessions.test/session/minecraft/hasJoined".equals(System.getProperty("mojang.sessionserver"))) throw new AssertionError("session override");
  urls.put("realms", "file:///private"); urls.put("filtering", "http://filtering.test");
  if (ServiceOverrides.apply(urls).containsKey("pc.realms.minecraft.net")) throw new AssertionError("invalid URL");
  if (!"https://filtering.test/".equals(System.getProperty("Loki.filteringV1.authority"))) throw new AssertionError("insecure authority");
  String document = "{\"meta\":{\"serverName\":\"Example\"},\"urlsRedefining\":{"
      + "\"realms\":\"https://metadata-realms.test\",\"filtering\":\"https://metadata-filtering.test\","
      + "\"essential\":\"wss://essential.independent.test:8443/v1\","
      + "\"skins\":\"https://textures.independent.test/assets/\","
      + "\"essentialTurn\":\"turn:relay.independent.test:3479?transport=udp\"}}";
  System.setProperty("authlibinjector.yggdrasil.prefetched", java.util.Base64.getEncoder().encodeToString(document.getBytes("UTF-8")));
  java.lang.reflect.Method read = LokiUtil.class.getDeclaredMethod("initServerMetadata", String.class);
  read.setAccessible(true);
  read.invoke(null, "https://unreachable.invalid/authlib-injector");
  if (!"wss://essential.independent.test:8443/v1".equals(ServiceOverrides.essentialWebSocket))
   throw new AssertionError("advertised Essential WebSocket");
  String textureBase = "https://textures.independent.test/assets";
  if (!textureBase.equals(ServiceOverrides.essentialTextures))
   throw new AssertionError("advertised Essential textures");
  if (!(textureBase + "/texture/" + new String(new char[58]).replace('\0', '0') + "abc123")
      .equals(org.unmojang.loki.hooks.EssentialHooks.textureUrl(
      "http://textures.minecraft.net/texture/abc123", textureBase)))
   throw new AssertionError("texture hash and CDN override");
  String cosmetic = "https://cosmetics.example.test/texture/abc123";
  if (!cosmetic.equals(org.unmojang.loki.hooks.EssentialHooks.textureUrl(cosmetic, textureBase)))
   throw new AssertionError("third-party asset must keep its original host");
  if (!"relay.independent.test".equals(System.getProperty("essential.sps.turn_hosts"))
      || ServiceOverrides.essentialTurnPort != 3479) throw new AssertionError("advertised Essential TURN");
  if (ServiceOverrides.essentialSignalingTurn) throw new AssertionError("explicit relay should use legacy TURN");
  urls.put("essential", "ws://insecure.test/v1");
  urls.put("essentialTurn", "turn:insecure.test:9999");
  ServiceOverrides.apply(urls);
  if (!"wss://essential.independent.test:8443/v1".equals(ServiceOverrides.essentialWebSocket)
      || ServiceOverrides.essentialTurnPort != 3479) throw new AssertionError("insecure Essential override");
  checkEssentialTransformations();
  urls.put("essential", "wss://signaling-mode.example/v1");
  urls.remove("essentialTurn");
  ServiceOverrides.apply(urls);
  if (!ServiceOverrides.essentialSignalingTurn) throw new AssertionError("TURN should come from Essential signaling");
  if (!"https://metadata-realms.test".equals(RequestInterceptor.YGGDRASIL_MAP.get("pc.realms.minecraft.net"))) throw new AssertionError("advertised Realm override");
  if (!"https://metadata-filtering.test/".equals(System.getProperty("Loki.filteringV1.authority"))) throw new AssertionError("advertised Filtering authority");
  System.setProperty("minecraft.api.services.host", "https://discovery.test/authlib-injector/minecraftservices/");
  org.unmojang.loki.util.Json.JSONObject discovery = new org.unmojang.loki.util.Json.JSONObject(
      org.unmojang.loki.hooks.Hooks.getDiscoveryJson()).getJSONObject("discovery");
  org.unmojang.loki.util.Json.JSONObject player = discovery.getJSONObject("player").getJSONObject("endpoints");
  String base = "https://discovery.test/authlib-injector/minecraftservices";
  if (!(base + "/friends").equals(player.getJSONObject("getFriends").getString("uri"))) throw new AssertionError("friends discovery");
  if (!(base + "/friends").equals(player.getJSONObject("updateFriends").getString("uri"))) throw new AssertionError("friends update discovery");
  if (!(base + "/presence").equals(player.getJSONObject("updatePresence").getString("uri"))) throw new AssertionError("presence discovery");
  if (discovery.getJSONObject("authentication").getJSONObject("endpoints").has("loginXbox")) throw new AssertionError("Xbox login must not be announced");
  if (!"https://metadata-realms.test".equals(RequestInterceptor.YGGDRASIL_MAP.get("java.frontend.realms.minecraft-services.net"))) throw new AssertionError("Discovery changed Realms routing");
  if (!"https://metadata-filtering.test/".equals(System.getProperty("Loki.filteringV1.authority"))) throw new AssertionError("Discovery changed Filtering authority");
  System.out.println("Loki metadata and service override checks passed");
 }

 private static void checkEssentialTransformations() throws Exception {
  EssentialTransformer transformer = new EssentialTransformer(
      ServiceOverrides.essentialWebSocket, ServiceOverrides.essentialTurnPort);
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
  if (!ServiceOverrides.essentialWebSocket.equals(uri.toString())) throw new AssertionError("active WebSocket URI");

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

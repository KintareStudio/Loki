package org.unmojang.loki;

import java.net.URL;
import org.unmojang.loki.util.Json;

public class ServerRoutesTest {
    private static void check(ServerRoutes routes, String request, String expected) {
        String actual = routes.rewrite(request, false);
        if (!expected.equals(actual)) {
            throw new AssertionError(request + " -> " + actual + ", expected " + expected);
        }
    }

    public static void main(String[] args) throws Exception {
        Json.JSONObject extra = new Json.JSONObject();
        extra.put("textures.minecraft.net", "https://cdn.test/storage");
        extra.put("connect.essential.gg", "//extra.test");
        extra.put("api.mojang.com", "//untrusted.test");
        Json.JSONObject meta = new Json.JSONObject();
        meta.put("kintareRoutes", extra);
        ServerRoutes extensions = new ServerRoutes("https://api.test/root", ServerRoutes.withExtensions(null, meta));
        check(extensions, "http://textures.minecraft.net/texture/hash", "https://cdn.test/storage/texture/hash");
        check(extensions, "wss://connect.essential.gg/v1", "wss://extra.test/v1");
        check(extensions, "https://api.mojang.com/foo", "https://api.test/root/api/foo");
        String property = "Loki.texture_domains";
        System.setProperty(property, "cdn.test,img*.assets.test,.sub.test");
        for (String host : new String[]{"cdn.test", "img.assets.test", "img23.assets.test", "a.sub.test", "assets.mojang.com"}) {
            if (!org.unmojang.loki.hooks.Hooks.isAllowedTextureDomain("https://" + host + "/t")) throw new AssertionError(host);
        }
        for (String host : new String[]{"img.cdn.test", "sub.test", "img.bad.test"}) {
            if (org.unmojang.loki.hooks.Hooks.isAllowedTextureDomain("https://" + host + "/t")) throw new AssertionError(host);
        }
        System.clearProperty(property);
        if (org.unmojang.loki.hooks.Hooks.isAllowedTextureDomain("https://unknown.test/t")) throw new AssertionError("missing whitelist");
        Json.JSONObject hosts = new Json.JSONObject();
        hosts.put("sessionserver.mojang.com", "//generic.test");
        hosts.put("sessionserver.mojang.com:443", "//port.test");
        hosts.put("HTTPS://SESSIONserver.mojang.com", "https://sessions.test/base");
        hosts.put("ws://sessionserver.mojang.com", "//plain.test");
        hosts.put("https://discovery.minecraftservices.com:8443", "//discovery.test");
        hosts.put("api.mojang.com:0443", "//invalid.test");
        hosts.put("authserver.mojang.com", "//invalid.test/");
        hosts.put("textures.minecraft.net", "https://cdn.test");
        hosts.put("connect.essential.gg", "https://essential.test");
        hosts.put("other.test", "https://unexpected.test");
        ServerRoutes routes = new ServerRoutes("http://provider.test/ali", hosts);

        check(routes, "https://sessionserver.mojang.com:443/a?x=1&y=%2F", "https://sessions.test/base/a?x=1&y=%2F");
        check(routes, "https://sessionserver.mojang.com/b", "https://sessions.test/base/b");
        check(routes, "http://sessionserver.mojang.com:443/c", "http://port.test/c");
        check(routes, "https://sessionserver.mojang.com:1234/d", "http://generic.test/d");
        check(routes, "wss://sessionserver.mojang.com/ws", "wss://port.test/ws");
        check(routes, "ws://sessionserver.mojang.com/ws", "ws://plain.test/ws");
        check(routes, "https://api.mojang.com/profiles/minecraft", "http://provider.test/ali/api/profiles/minecraft");
        check(routes, "https://authserver.mojang.com/validate", "http://provider.test/ali/authserver/validate");
        check(routes, "wss://authserver.mojang.com/ws", "wss://authserver.mojang.com/ws");
        check(routes, "http://textures.minecraft.net/texture/{textureId}", "https://cdn.test/texture/{textureId}");
        check(routes, "wss://connect.essential.gg/v1", "wss://essential.test/v1");
        check(routes, "https://other.test/path", "https://other.test/path");

        String discovery = "https://discovery.minecraftservices.com:8443/minecraft/client?version=1";
        if (!routes.isRouted(new URL(discovery)) || !routes.hasExplicitRoute(discovery)
                || routes.hasExplicitRoute("https://discovery.minecraftservices.com/minecraft/client")) {
            throw new AssertionError("Discovery must match only the advertised scheme and port");
        }
        check(routes, discovery, "http://discovery.test/minecraft/client?version=1");
    }
}

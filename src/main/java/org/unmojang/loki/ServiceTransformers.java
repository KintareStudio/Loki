package org.unmojang.loki;

import java.lang.instrument.Instrumentation;
import java.net.URI;
import java.net.URL;
import org.unmojang.loki.transformers.EssentialTransformer;
import org.unmojang.loki.transformers.EssentialTextureTransformer;
import org.unmojang.loki.transformers.PlayerSafetyFilterTransformer;
import org.unmojang.loki.util.Json;

final class ServiceTransformers {
    static void register(Instrumentation inst, ServerRoutes routes, Json.JSONObject meta) {
        if (meta == null) meta = new Json.JSONObject();
        String filtering = address(meta.optString("filteringAuthority", ""), true);
        if (filtering != null) {
            System.setProperty("Loki.filteringV1.authority", filtering + "/");
            inst.addTransformer(new PlayerSafetyFilterTransformer());
        }
        String base = address(routes.base("connect.essential.gg"), false);
        if (base != null && base.startsWith("https://")) {
            configureEssential(inst, "wss" + base.substring(5) + "/v1",
                    meta.optString("essentialTurn", ""), routes.base("textures.minecraft.net"),
                    meta.optBoolean("feature.essential_turn_credentials", false));
        }
    }

    private static String address(String value, boolean origin) {
        if (value == null || value.length() == 0) return null;
        try {
            URL url = new URL(value);
            if ((!"https".equals(url.getProtocol()) && !"http".equals(url.getProtocol()))
                    || url.getUserInfo() != null || url.getQuery() != null || url.getRef() != null
                    || url.getHost().length() == 0) return null;
            if (origin && (!"https".equals(url.getProtocol())
                    || (url.getPath().length() != 0 && !"/".equals(url.getPath())))) return null;
            return value.replaceAll("/+$", "");
        } catch (Exception ignored) { return null; }
    }

    private static void configureEssential(Instrumentation inst, String webSocket, String turn,
                                           String textures, boolean signalingTurn) {
        int turnPort = configureTurn(turn);
        if (turnPort > 0) {
            signalingTurn = false;
        } else {
            turnPort = 3478;
            if (signalingTurn) {
                System.setProperty("essential.sps.turn_hosts", "127.0.0.1");
            }
        }
        inst.addTransformer(new EssentialTransformer(webSocket, turnPort, signalingTurn));
        String base = address(textures, false);
        if (base != null) inst.addTransformer(new EssentialTextureTransformer(base));
    }

    private static int configureTurn(String turn) {
        if (!turn.startsWith("turn:")) return -1;
        try {
            URI relay = new URI("turn://" + turn.substring("turn:".length()));
            int port = relay.getPort();
            String transport = relay.getRawQuery();
            if (relay.getHost() == null || relay.getUserInfo() != null || relay.getRawFragment() != null
                    || relay.getRawPath().length() != 0 || port == 0 || port > 65535
                    || (transport != null && !"transport=udp".equals(transport))) return -1;
            System.setProperty("essential.sps.turn_hosts", relay.getHost());
            return port == -1 ? 3478 : port;
        } catch (Exception ignored) {
            return -1;
        }
    }
}

package org.unmojang.loki.hooks;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class EssentialHooks {
    private static final Pattern MOJANG_TEXTURE =
            Pattern.compile("https?://textures\\.minecraft\\.net/texture/([a-f0-9]{1,64})");
    private static final String TEXTURE_HASH_PADDING =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private EssentialHooks() {}

    public static String textureUrl(String url, String textureBase) {
        Matcher match = MOJANG_TEXTURE.matcher(url);
        if (!match.matches()) return url;
        String hash = match.group(1);
        // Essential trims leading zeros when it restores skin hashes from its disk cache.
        return textureBase + "/texture/" + TEXTURE_HASH_PADDING.substring(hash.length()) + hash;
    }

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

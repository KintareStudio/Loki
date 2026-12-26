package org.unmojang.loki.hooks;

import java.net.URI;
import org.unmojang.loki.util.HttpUtil;
import org.unmojang.loki.util.Json;
import org.unmojang.loki.util.ServerListPing;
import org.unmojang.loki.util.logger.NilLogger;

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lets a game server tell the client which API server to use <em>for profile queries only</em>.
 * <p>
 * A server advertises this in its Server List Ping response, which every 1.7+ server already
 * serves and which unknown-field-tolerant clients ignore:
 * <pre>
 * { "version": {...}, "players": {...}, "description": {...},
 *   "loki": { "profileApi": "https://drasl.example.com/authlib-injector" } }
 * </pre>
 * Loki performs that ping itself (see {@link ServerListPing}) rather than reading the game's, so
 * this works on any client from 1.7 up, obfuscated or not, vanilla or modded.
 *
 * <h2>Why this is deliberately narrow</h2>
 * A redirect declared by a remote party is only safe because of what it structurally cannot reach.
 * The override lives in its own map, is never merged into {@code the provider routes},
 * and {@link #baseFor} answers only for read-only, unauthenticated profile lookups. Authentication,
 * {@code join}/{@code hasJoined}, certificates, public keys, player attributes, the blocklist,
 * reports and telemetry are not on the list and therefore keep going to the configured API server.
 * Callers additionally refuse to redirect any request carrying credentials, so a future endpoint
 * added to the allowlist by mistake still cannot leak an access token.
 */
public final class ProfileRedirect {
    /** Key the server puts in its status JSON. */
    private static final String STATUS_KEY = "loki";

    /**
     * What a server may put under that key. Each endpoint can be named on its own, which is the
     * form that assumes nothing about how a server arranges itself; {@code profileApi} is the
     * shorthand for one laid out the authlib-injector way, and is expanded into the others.
     */
    private static final String FIELD_API_ROOT = "profileApi";
    private static final String FIELD_SESSION = "session";
    private static final String FIELD_ACCOUNT = "account";
    private static final String FIELD_SERVICES = "services";
    private static final String FIELD_SKIN_DOMAINS = "skinDomains";
    private static final String FIELD_ENFORCE = "enforceSecureProfile";

    /** Cross-classloader bus. Loki's hooks are duplicated per classloader, system properties are not. */
    private static final String PROP_PEER = "Loki.profile_redirect.peer";
    /**
     * Set while this process has players connected to it, by whichever half of Loki accepted them.
     * <p>
     * A property rather than a field because the two halves are on different class loaders: the
     * pre-1.7 announcement sits on the bootstrap path so that {@code java.net.Socket} can reach it,
     * and this does not.
     */
    private static final String PROP_SERVING = "Loki.serving";
    private static final String PROP_ORIGIN = "Loki.profile_redirect.origin";
    private static final String PROP_SESSION = "Loki.profile_redirect.session";
    private static final String PROP_ACCOUNT = "Loki.profile_redirect.account";
    private static final String PROP_SERVICES = "Loki.profile_redirect.services";
    /** Comma separated. Empty or absent means "allow any texture domain", matching Loki's default. */
    public static final String PROP_TEXTURE_DOMAINS = "Loki.texture_domains";
    /** The server advertises its secure profile policy alongside the profile routes. */
    public static final String PROP_ENFORCE = "Loki.profile_redirect.enforce";

    private static final int PING_TIMEOUT_MS = 3000;
    private static final int HTTP_TIMEOUT_MS = 5000;

    private static final NilLogger log = NilLogger.get("Loki");
    private static volatile String ownTextureDomains;
    private static volatile Discovery active;
    private static final ExecutorService DISCOVERY_POOL = Executors.newFixedThreadPool(2, new ThreadFactory() {
        private final AtomicInteger threadId = new AtomicInteger(1);
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "Loki-ProfileRedirect-" + threadId.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    private ProfileRedirect() {}

    static final class Discovery {
        final CountDownLatch done = new CountDownLatch(1);
        volatile String root;
        volatile String session;
        volatile String account;
        volatile String services;
        volatile List<String> skinDomains = new ArrayList<String>();
        volatile boolean enforce;

        /** Any one of them is a declaration; a server need not name endpoints it does not move. */
        boolean found() {
            return session != null || account != null || services != null || enforce;
        }
    }

    private static boolean disabled() {
        return Boolean.getBoolean("Loki.disable_profile_redirect");
    }

    // ---------------------------------------------------------------- discovery

    /**
     * Called from {@code io.netty.bootstrap.Bootstrap#connect}, which every 1.7+ client funnels
     * both pings and joins through, on every transport.
     * <p>
     * A connect on its own is not an arrival: the multiplayer screen opens one to every server on
     * the list. {@link HandshakeWatcher} reads the handshake this connection is about to write and
     * calls {@link #noteJoin} only for the one that asks to move to the login state.
     *
     * @param future        the {@code ChannelFuture} the connect returned
     * @param socketAddress the connect target. Both are typed as Object so the injected call site
     *                      does not depend on where Netty happens to be relocated to
     */
    public static void noteConnect(Object future, Object socketAddress) {
        if (disabled() || !(socketAddress instanceof InetSocketAddress)) return;
        try {
            InetSocketAddress address = (InetSocketAddress) socketAddress;
            String host = hostOf(address);
            if (host == null || host.length() == 0) return;
            HandshakeWatcher.watch(future, host, address.getPort());
        } catch (Throwable t) {
            log.debug("Failed to note connection for profile redirect: " + t);
        }
    }

    /** Called once the handshake has shown that this connection is the player arriving. */
    static synchronized Discovery noteJoin(String host, int port) {
        String peer = host + ":" + port;

        System.setProperty(PROP_PEER, peer);
        clearActiveOverride();
        if (Boolean.getBoolean(PROP_SERVING)) {
            active = null;
            return null;
        }
        log.debug("Joining " + peer + ", checking for a profile API declaration");
        discover(peer, host, port);
        return active;
    }

    /**
     * Called when the connection that was the arrival closes, whichever way it ended.
     * <p>
     * Only for the server the client is actually on: a stale close arriving after the player has
     * moved elsewhere would otherwise undo the arrival they are in the middle of. Joining the same
     * address again re-discovers rather than being taken for the reconnect it is not, which is also
     * what makes the declared keys be read afresh instead of served out of the last session's cache.
     */
    // Public because the pre-1.7 path calls it from the bootstrap class loader, which can only
    // reach what is public, and reaching it is the whole point: leaving is what puts the
    // configured API back.
    static synchronized void noteLeave(String host, int port, Discovery connection) {
        if (active == connection) noteLeave(host, port);
    }

    public static synchronized void noteLeave(String host, int port) {
        String peer = host + ":" + port;
        if (!peer.equals(System.getProperty(PROP_PEER))) return;

        active = null;
        System.clearProperty(PROP_PEER);
        clearActiveOverride();
        log.info("Left " + peer + ", back to the configured profile API");
    }

    /**
     * The same arrival, for the versions where it comes in on the connection instead of in a ping.
     * <p>
     * Before 1.7 there is no status JSON to read, so the server sends its API root on the game
     * connection itself and Loki takes it back off before the game sees it. What arrives is a root
     * rather than a set of endpoints, for the same reason {@code profileApi} exists: there is no
     * room down there to name three, and expanding one is something this already knows how to do.
     *
     * @param root what the server declared, an authlib-injector root or a bare host
     */
    public static void noteDeclaredJson(String host, int port, String json) {
        if (disabled() || Boolean.getBoolean(PROP_SERVING) || json == null || json.length() == 0) return;
        try {
            Discovery discovery = new Discovery();
            read(discovery, new Json.JSONObject(json));
            if (!discovery.found()) return;

            String peer = host + ":" + port;
            discovery.done.countDown();
            synchronized (ProfileRedirect.class) {
                clearActiveOverride();
                active = discovery;
                System.setProperty(PROP_PEER, peer);
                publishIfCurrent(peer, discovery);
            }
            ProfileKeys.warmDeclared();
        } catch (Throwable t) {
            log.debug("Could not read what the server declared on the connection (" + t + ")");
        }
    }

    private static String hostOf(InetSocketAddress address) {
        try { // getHostString is Java 7+, and unlike getHostName it never triggers a reverse lookup
            return (String) InetSocketAddress.class.getMethod("getHostString").invoke(address);
        } catch (Throwable ignored) {}
        if (address.isUnresolved() || address.getAddress() == null) return address.getHostName();
        return address.getAddress().getHostAddress();
    }

    private static void discover(final String peer, final String host, final int port) {
        final Discovery discovery = new Discovery();
        active = discovery;
        DISCOVERY_POOL.execute(new Runnable() {
            public void run() {
                try {
                    resolve(discovery, host, port);
                } catch (Throwable t) {
                    log.debug("No profile API declared by " + peer + " (" + t + ")");
                } finally {
                    publishIfCurrent(peer, discovery);
                    // Read the declared keys here, where blocking is free, rather than leaving the
                    // first profile of the session to wait for them
                    ProfileKeys.warmDeclared();
                    // Last, so that whoever was waiting finds the result in place rather than
                    // merely finished. Counting down first let a lookup run against the state the
                    // discovery was about to replace.
                    discovery.done.countDown();
                }
            }
        });
    }

    /**
     * Reads what the server declared, however it chose to say it.
     * <p>
     * The endpoints can be named outright, one field each, because a Yggdrasil server is under no
     * obligation to lay its paths out the way authlib-injector does. {@code profileApi} stays as a
     * shorthand for one that does: it is expanded here, so that from this point on there is only
     * ever a set of endpoints and nothing downstream needs to know which form it arrived in.
     */
    private static void resolve(Discovery discovery, String host, int port) throws Exception {
        String statusJson = ServerListPing.statusJson(host, port, PING_TIMEOUT_MS);
        Json.JSONObject declaration = new Json.JSONObject(statusJson).optJSONObject(STATUS_KEY);
        if (declaration == null) return;
        read(discovery, declaration);
    }

    /**
     * Reads the declaration itself, wherever it arrived from.
     * <p>
     * Split out because it arrives two ways. From 1.7 it is a key in the status JSON, fetched by
     * pinging; before that there is no status JSON, so the server puts the same object on the game
     * connection and Loki takes it back off. One format, one parser, and the era only decides how
     * the bytes got here.
     */
    private static void read(Discovery discovery, Json.JSONObject declaration) throws Exception {
        String root = canonicalize(declaration.optString(FIELD_API_ROOT, ""));
        if (root != null) {
            root = followApiLocation(root);
            discovery.root = root;
            discovery.session = root + "/sessionserver";
            discovery.account = root + "/api";
            discovery.services = root + "/minecraftservices";
            readSkinDomains(discovery, root);
        }

        // Named endpoints win over the shorthand, since they say what the shorthand only assumes
        String session = canonicalize(declaration.optString(FIELD_SESSION, ""));
        String account = canonicalize(declaration.optString(FIELD_ACCOUNT, ""));
        String services = canonicalize(declaration.optString(FIELD_SERVICES, ""));
        if (session != null) discovery.session = session;
        if (account != null) discovery.account = account;
        if (services != null) discovery.services = services;

        // A server may enforce without moving anything, so this stands on its own as a declaration
        discovery.enforce = declaration.optBoolean(FIELD_ENFORCE, false);

        Json.JSONArray domains = declaration.optJSONArray(FIELD_SKIN_DOMAINS);
        if (domains != null) {
            List<String> declared = new ArrayList<String>();
            for (int i = 0; i < domains.length(); i++) declared.add(domains.getString(i));
            discovery.skinDomains = declared;
        }

        if (!discovery.found()) return;
        noteIfCleartext(discovery.session);
        noteIfCleartext(discovery.account);
        noteIfCleartext(discovery.services);
        log.info("Server declared where profiles come from: " + declared(discovery));
    }

    /** What was actually named, since a server may move one endpoint and leave the others alone. */
    private static String declared(Discovery discovery) {
        StringBuilder said = new StringBuilder();
        append(said, FIELD_SESSION, discovery.session);
        append(said, FIELD_ACCOUNT, discovery.account);
        append(said, FIELD_SERVICES, discovery.services);
        return said.toString();
    }

    private static void append(StringBuilder said, String name, String url) {
        if (url == null) return;
        if (said.length() != 0) said.append(", ");
        said.append(name).append("=").append(url);
    }

    /** Rejects anything that is not plainly an http(s) URL, and defaults a bare host to https. */
    private static String canonicalize(String url) {
        if (url == null) return null;
        String canonical = url.trim();
        if (canonical.length() == 0) return null; // a field left out, not a field to complain about
        if (canonical.indexOf("://") == -1) canonical = "https://" + canonical;
        if (!canonical.startsWith("http://") && !canonical.startsWith("https://")) {
            log.warn("Ignoring profile API declaration with unsupported scheme: " + url);
            return null;
        }
        while (canonical.endsWith("/")) canonical = canonical.substring(0, canonical.length() - 1);
        try {
            URI uri = new URI(canonical).parseServerAuthority();
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                    || uri.getRawAuthority().endsWith(":")) return null;
        } catch (Exception e) {
            log.warn("Ignoring malformed profile API declaration: " + url);
            return null;
        }
        return canonical;
    }

    /**
     * Says so when a declaration is cleartext, and honours it anyway.
     * <p>
     * A declared API server is allowed plain HTTP for the same reason a configured one is: Loki
     * does not decide for an operator which transport their API server runs on, and refusing here
     * while accepting it there would be an inconsistency dressed up as a policy. What travels over
     * it is profile reads, never credentials, which is enforced separately and unconditionally.
     */
    private static void noteIfCleartext(String url) {
        if (url != null && url.startsWith("http://")) {
            log.warn("The declared profile API is cleartext: " + url);
        }
    }

    /** Mirrors what Loki does for the primary API server, so a bare site root also works. */
    private static String followApiLocation(String url) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.connect();
            String location = conn.getHeaderField("X-Authlib-Injector-Api-Location");
            if (location == null) return url;
            String canonical = canonicalize(new URL(new URL(url), location).toString());
            return canonical != null ? canonical : url;
        } catch (Exception e) {
            return url;
        }
    }

    private static void readSkinDomains(Discovery discovery, String apiRoot) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(apiRoot).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            if (conn.getResponseCode() != 200) return;

            Json.JSONArray domains = new Json.JSONObject(HttpUtil.readStream(conn.getInputStream()))
                    .optJSONArray("skinDomains");
            if (domains == null) return;
            List<String> parsed = new ArrayList<String>();
            for (int i = 0; i < domains.length(); i++) parsed.add(domains.getString(i));
            discovery.skinDomains = parsed;
        } catch (Exception e) {
            log.debug("Could not read skinDomains from " + apiRoot + " (" + e + ")");
        }
    }

    // ---------------------------------------------------------------- active override

    private static synchronized void publishIfCurrent(String peer, Discovery discovery) {
        if (active != discovery || !peer.equals(System.getProperty(PROP_PEER))) return;
        if (!discovery.found()) return;

        // A proxy is the authority on the network behind it. Players connect to the proxy, its
        // address is the one they typed and the one this override is keyed on, and a network behind
        // it usually has one API server that the proxy already knows about â€” so a server it is
        // standing in front of does not get to answer a question the player asked the proxy. It is
        // recognised without being told: only a proxy is serving players and connecting onward at
        // the same moment.
        if (Boolean.getBoolean(PROP_SERVING)) {
            log.debug("Ignoring what " + peer + " declared: this process is serving players of its"
                    + " own, so it is the authority on where profiles come from");
            return;
        }

        // Only what was declared, and only what actually moves. Most servers a player joins are on
        // the same API server they are, and naming it is not a redirect: rewriting a URL to the
        // address it already had costs a parse and a rebuilt connection per profile query, and
        // turns a log into a stream of redirections that go nowhere.
        String session = unlessAlreadyThere(discovery.session, "sessionserver.mojang.com");
        String account = unlessAlreadyThere(discovery.account, "api.mojang.com");
        String services = unlessAlreadyThere(discovery.services, "api.minecraftservices.com");
        boolean moves = session != null || account != null || services != null;

        setOrClear(PROP_SESSION, session);
        setOrClear(PROP_ACCOUNT, account);
        setOrClear(PROP_SERVICES, services);
        // Stricter only, and only here: a server can ask for signatures to be checked on it, and
        // leaving puts the client back on whatever it decided for itself
        setOrClear(PROP_ENFORCE, discovery.enforce ? "true" : null);
        System.setProperty(PROP_ORIGIN, peer);
        applyTextureDomains(discovery.skinDomains);
        // Its keys as well as its profiles. What it serves is signed by them, so checking against
        // the configured server's alone would reject every profile it answers with. Only recorded
        // here, never fetched: this can run on the connection's own thread.
        Hooks.clearProfileCaches();
        ProfileKeys.useDeclared(services, services == null ? null : discovery.root);

        if (moves) {
            log.info("Profiles will be answered by " + discovery.session + " while on " + peer);
        } else {
            log.info(peer + " is on the same API server as this client, so profile queries stay"
                    + " where they were");
        }
    }

    /**
     * A declared endpoint, or null when it names where that query already goes.
     *
     * @param declared   what the server named, or null if it named nothing
     * @param mojangHost the host this endpoint stands in for, as {@link #baseFor} keys them
     */
    private static String unlessAlreadyThere(String declared, String mojangHost) {
        if (declared == null) return null;
        String key = "api.mojang.com".equals(mojangHost) ? "account"
                : "sessionserver.mojang.com".equals(mojangHost) ? "session" : "services";
        String configured = System.getProperty("minecraft.api." + key + ".host");
        return withoutTrailingSlash(declared).equals(withoutTrailingSlash(configured))
                ? null : declared;
    }

    private static String withoutTrailingSlash(String url) {
        if (url == null) return "";
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') end--;
        return url.substring(0, end);
    }

    private static void setOrClear(String property, String value) {
        if (value != null) System.setProperty(property, value);
        else System.clearProperty(property);
    }

    private static void clearActiveOverride() {
        Hooks.clearProfileCaches();
        ProfileKeys.useDeclared(null, null); // back to the keys the client was configured with
        restoreTextureDomains();
        System.clearProperty(PROP_SESSION);
        System.clearProperty(PROP_ACCOUNT);
        System.clearProperty(PROP_SERVICES);
        System.clearProperty(PROP_ENFORCE);
        System.clearProperty(PROP_ORIGIN);
    }

    /**
     * Makes the texture allowlist fit the server being played on, until it is left.
     * <p>
     * A server that names its texture domains has them added to the client's own. One that names
     * none is taken to be saying nothing about textures, and the allowlist is stood down for the
     * duration rather than blocking a CDN it was never going to have heard of. Set
     * {@code Loki.strict_texture_domains} to keep the client's list enforced regardless, which is
     * the client's call to make and not the server's: the list is what protects the client.
     * <p>
     * None of it applies to a client with no list of its own, which is Loki's default and already
     * allows anything.
     */
    private static void applyTextureDomains(List<String> declared) {
        String own = ownTextureDomains();
        if (own.length() == 0) return; // allowing everything already

        if (declared.isEmpty()) {
            if (Boolean.getBoolean("Loki.strict_texture_domains")) {
                log.debug("Server declared no texture domains, keeping this client's list");
                return;
            }
            log.debug("Server declared no texture domains, allowing any while on it");
            System.clearProperty(PROP_TEXTURE_DOMAINS);
            return;
        }

        StringBuilder merged = new StringBuilder(own);
        for (int i = 0; i < declared.size(); i++) {
            String domain = declared.get(i);
            if (!domain.matches("[a-zA-Z0-9.-]+")) continue;
            if (("," + own + ",").indexOf("," + domain + ",") != -1) continue;
            merged.append(",").append(domain);
        }
        System.setProperty(PROP_TEXTURE_DOMAINS, merged.toString());
    }

    /**
     * The client's own allowlist, remembered before any server is allowed to alter it.
     * <p>
     * Kept separately because the property is what gets altered: without this, leaving a server
     * would either strand its domains in the client's list for the rest of the session or lose the
     * client's own along with them.
     */
    private static String ownTextureDomains() {
        String own = ownTextureDomains;
        if (own == null) {
            own = System.getProperty(PROP_TEXTURE_DOMAINS, "");
            ownTextureDomains = own;
        }
        return own;
    }

    private static void restoreTextureDomains() {
        String own = ownTextureDomains;
        if (own == null) return; // never touched
        if (own.length() == 0) System.clearProperty(PROP_TEXTURE_DOMAINS);
        else System.setProperty(PROP_TEXTURE_DOMAINS, own);
    }

    /**
     * Blocks until the in-flight discovery for the current server finishes.
     * <p>
     * Only safe to call from a background thread. Loki's profile lookups already run on their own
     * pool, and without this the first skin request after joining would race the ping and silently
     * fall back to the configured API server.
     */
    public static void awaitDiscovery(long timeoutMs) {
        if (disabled()) return;
        String peer = System.getProperty(PROP_PEER);
        if (peer == null) return;
        Discovery discovery = active;
        if (discovery == null) return;
        try {
            discovery.done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------- endpoint scoping

    /**
     * The override base URL for a profile <em>read</em>, or null to leave the request alone.
     * <p>
     * This is an allowlist and must stay one. Adding a host or a path here widens what a third
     * party server can point your client at, so anything that authenticates, mints a session or
     * carries a token belongs nowhere near it.
     * <p>
     * @param mojangHost the Mojang host the game asked for, before Loki's own rewriting
     * @param path       the request path
     */
    public static String baseFor(String mojangHost, String path) {
        if (disabled() || mojangHost == null || path == null) return null;

        if ("sessionserver.mojang.com".equals(mojangHost)) {
            // /session/minecraft/profile/<uuid> - the textures lookup, unauthenticated
            if (path.matches("/session/minecraft/profile/[a-zA-Z0-9_-]+")) return sessionBase();
            return null;
        }
        if ("api.mojang.com".equals(mojangHost)) {
            // Name to UUID, single and batch. Neither takes credentials.
            if (path.matches("/users/profiles/minecraft/[a-zA-Z0-9_-]+")) return accountBase();
            if ("/profiles/minecraft".equals(path)) return accountBase();
            return null;
        }
        if ("api.minecraftservices.com".equals(mojangHost)) {
            // The /lookup/ prefix matters: bare /minecraft/profile is the authenticated own-profile
            // endpoint and must never be redirected.
            if (path.matches("/minecraft/profile/lookup/(?:name|id)/[a-zA-Z0-9_-]+")
                    || "/minecraft/profile/lookup/bulk/byname".equals(path)) return servicesBase();
            return null;
        }
        return null;
    }

    /** Match both the original URL and the provider URL already rewritten by Authlib. */
    public static URL targetFor(URL original) {
        if (disabled() || original.getUserInfo() != null || original.getRef() != null
                || carriesCredentials(null, original.getQuery())) return null;
        if (sessionBase() == null && accountBase() == null && servicesBase() == null) return null;
        String path = original.getPath();
        String base = baseFor(original.getHost(), path);

        if (base == null) {
            String[] hosts = {"sessionserver.mojang.com", "api.mojang.com", "api.minecraftservices.com"};
            String[] keys = {"session", "account", "services"};
            String address = original.toExternalForm();
            for (int i = 0; i < hosts.length; i++) {
                String configured = withoutTrailingSlash(System.getProperty("minecraft.api." + keys[i] + ".host"));
                if (configured.length() == 0 || !address.startsWith(configured + "/")) continue;
                String suffix = address.substring(configured.length());
                if (original.getQuery() != null) suffix = suffix.substring(0, suffix.indexOf('?'));
                base = baseFor(hosts[i], suffix);
                if (base != null) {
                    path = suffix;
                    break;
                }
            }
        }
        if (base == null) return null;
        try {
            return new URL(base + path + (original.getQuery() == null ? "" : "?" + original.getQuery()));
        } catch (java.net.MalformedURLException ignored) {
            return null;
        }
    }

    public static boolean carriesCredentials(String authorizationHeader, String query) {
        if (authorizationHeader != null && authorizationHeader.length() != 0) return true;
        return query != null && !query.matches("unsigned=(?:true|false)");
    }

    public static String sessionBase() {
        return disabled() ? null : System.getProperty(PROP_SESSION);
    }

    public static String accountBase() {
        return disabled() ? null : System.getProperty(PROP_ACCOUNT);
    }

    public static String servicesBase() {
        return disabled() ? null : System.getProperty(PROP_SERVICES);
    }
}

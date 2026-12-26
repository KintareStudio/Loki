package org.unmojang.loki;

import org.unmojang.loki.hooks.Hooks;
import org.unmojang.loki.hooks.ProfileRedirect;
import org.unmojang.loki.util.HttpUtil;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;

/** Choose the destination after the caller has supplied the method and request headers. */
final class ProfileConnection extends HttpURLConnection {
    private final URL primary;
    private final URL advertised;
    private HttpURLConnection delegate;
    private boolean textures;

    ProfileConnection(URL original, URL primary, URL advertised) {
        super(original);
        this.primary = primary;
        this.advertised = advertised;
    }

    private HttpURLConnection connection() throws IOException {
        if (delegate != null) return delegate;
        Map<String, List<String>> headers = getRequestProperties();
        boolean publicRead = "GET".equals(method) && !getDoOutput()
                || "POST".equals(method) && (url.getPath().endsWith("/profiles/minecraft")
                || url.getPath().endsWith("/minecraft/profile/lookup/bulk/byname"));
        for (String name : headers.keySet()) {
            if (!"Accept".equalsIgnoreCase(name) && !"Content-Type".equalsIgnoreCase(name)
                    && !"User-Agent".equalsIgnoreCase(name) && !"Accept-Encoding".equalsIgnoreCase(name)) {
                publicRead = false;
            }
        }
        URL current = publicRead ? ProfileRedirect.targetFor(url) : null;
        boolean redirect = current != null && advertised.toExternalForm().equals(current.toExternalForm());
        URL target = redirect ? advertised : primary;
        HttpURLConnection next = RequestInterceptor.openWithParent(target, Hooks.DEFAULT_HANDLERS.get(target.getProtocol()));
        next.setConnectTimeout(getConnectTimeout());
        next.setReadTimeout(getReadTimeout());
        next.setInstanceFollowRedirects(!redirect && getInstanceFollowRedirects());
        next.setRequestMethod(method);
        next.setDoOutput(getDoOutput());
        next.setUseCaches(getUseCaches());
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            for (String value : entry.getValue()) next.addRequestProperty(entry.getKey(), value);
        }
        textures = redirect && advertised.getPath().contains("/session/minecraft/profile/");
        delegate = next;
        connected = true;
        return next;
    }

    public void connect() throws IOException { connection().connect(); }
    public void disconnect() { if (delegate != null) delegate.disconnect(); }
    public boolean usingProxy() { return delegate != null && delegate.usingProxy(); }
    public int getResponseCode() throws IOException { return connection().getResponseCode(); }
    public String getResponseMessage() throws IOException { return connection().getResponseMessage(); }
    public OutputStream getOutputStream() throws IOException { return connection().getOutputStream(); }
    public InputStream getErrorStream() { return delegate == null ? null : delegate.getErrorStream(); }

    public String getHeaderField(String name) {
        try {
            return connection().getHeaderField(name);
        } catch (IOException e) {
            return null;
        }
    }

    public InputStream getInputStream() throws IOException {
        InputStream stream = connection().getInputStream();
        if (!textures) return stream;
        try {
            String profile = Hooks.transformProfileJson(HttpUtil.readStream(stream));
            return new ByteArrayInputStream(profile.getBytes("UTF-8"));
        } finally {
            stream.close();
        }
    }
}

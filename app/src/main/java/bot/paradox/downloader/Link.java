package bot.paradox.downloader;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The protocol between a person's own devices (this app and the desktop program in {@code desktop/}).
 *
 * <p>All devices share one key. It is never sent: every request carries a signature over its method,
 * the address it goes to, its path and the time, so a signature made for one device or file is
 * worthless for another. Devices only listen on their Tailscale address, which also encrypts the traffic.
 */
final class Link {
    static final int PORT = 47810;
    static final long MAX_SKEW_S = 600;
    private static final String KEY_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"; // no look-alikes
    private static final int KEY_LEN = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** This device's key; set by {@link Devices#init}. */
    static volatile String key;
    /** Address to clock difference in seconds, for devices whose clock is wrong. */
    static final Map<String, Long> OFFSETS = new ConcurrentHashMap<>();

    private Link() {}

    static final class Peer {
        String id, name, os, ip;
        long offset;
        // Not saved:
        boolean online, otherKey;

        JSONObject json() throws JSONException {
            return new JSONObject().put("id", id).put("name", name).put("os", os).put("ip", ip).put("offset", offset);
        }

        static Peer from(JSONObject o) {
            Peer p = new Peer();
            p.id = o.optString("id");
            p.name = o.optString("name");
            p.os = o.optString("os");
            p.ip = o.optString("ip");
            p.offset = o.optLong("offset");
            return p;
        }
    }

    static final class OtherKeyException extends IOException {
        final String name;

        OtherKeyException(String name) {
            super(name + " uses a different key");
            this.name = name;
        }
    }

    // ---- keys and signatures ---------------------------------------------------------------

    static String newKey() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < KEY_LEN; i++) s.append(KEY_CHARS.charAt(RANDOM.nextInt(KEY_CHARS.length())));
        return s.toString();
    }

    /** Accepts a key however it was typed (dashes, spaces, lower case); null if it isn't one. */
    static String normKey(String typed) {
        if (typed == null) return null;
        String k = typed.toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
        if (k.length() != KEY_LEN) return null;
        for (int i = 0; i < k.length(); i++) if (KEY_CHARS.indexOf(k.charAt(i)) < 0) return null;
        return k;
    }

    static String showKey(String k) {
        return k.replaceAll("(.{4})(?=.)", "$1-");
    }

    static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return hex(b);
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    private static String mac(String k, String msg) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(k.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(m.doFinal(msg.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String signature(String k, String method, String host, String uri, String ts) {
        return mac(k, method + "\n" + host + "\n" + uri + "\n" + ts);
    }

    static String proof(String k, String host, String nonce, String id, long now) {
        return mac(k, "pong\n" + host + "\n" + nonce + "\n" + id + "\n" + now);
    }

    static boolean same(String a, String b) {
        return a != null && b != null
                && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    // ---- addresses -------------------------------------------------------------------------

    static String host(String ip) {
        return ip + ":" + PORT;
    }

    static boolean isTailnet(InetAddress a) {
        if (!(a instanceof Inet4Address)) return false;
        byte[] b = a.getAddress();
        return (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
    }

    /** True for a link to one of the person's devices, as made by {@link #url}. */
    static boolean isDeviceUrl(String url) {
        return url != null && url.matches("http://(100|127)\\.\\d+\\.\\d+\\.\\d+:" + PORT + "/v1/.*");
    }

    /**
     * This device's Tailscale address, or null while it is off. The interface must be a VPN tunnel:
     * some mobile networks hand out 100.64.x.x addresses themselves, and files must never be offered there.
     */
    static String ownAddress() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = n.getName().toLowerCase(Locale.ROOT);
                if (!name.startsWith("tun") && !name.startsWith("tailscale")) continue;
                if (!n.isUp()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) if (isTailnet(a)) return a.getHostAddress();
            }
        } catch (Exception ignored) {
            // No network at all.
        }
        return null;
    }

    static String resolve(String typed) throws IOException {
        String a = typed == null ? "" : typed.trim();
        if (a.isEmpty()) throw new IOException("Enter the device's Tailscale address or name");
        InetAddress[] all;
        try {
            all = InetAddress.getAllByName(a);
        } catch (IOException | SecurityException e) {
            throw new IOException("Can't find “" + a + "” on Tailscale");
        }
        for (InetAddress x : all) if (isTailnet(x)) return x.getHostAddress();
        throw new IOException("That isn't a Tailscale address. They start with 100.");
    }

    // ---- requests --------------------------------------------------------------------------

    static String url(String ip, String path, String... query) {
        StringBuilder s = new StringBuilder("http://").append(host(ip)).append(path);
        for (int i = 0; i + 1 < query.length; i += 2) {
            s.append(i == 0 ? '?' : '&').append(query[i]).append('=').append(encode(query[i + 1]));
        }
        return s.toString();
    }

    static String encode(String v) {
        try {
            return URLEncoder.encode(v, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Signs a request to one of the person's devices. Called for every request {@link Http} opens. */
    static void sign(HttpURLConnection c) {
        String k = key;
        if (k == null) return;
        URL u = c.getURL();
        Long off = OFFSETS.get(u.getHost());
        String ts = String.valueOf(System.currentTimeMillis() / 1000 + (off == null ? 0 : off));
        c.setRequestProperty("X-Ultra-Time", ts);
        c.setRequestProperty("X-Ultra-Sign", signature(k, c.getRequestMethod(), u.getHost() + ":" + u.getPort(), u.getFile(), ts));
    }

    /** Asks who is at an address and checks that it holds the same key. */
    static Peer ping(String ip, String k, int timeoutMs) throws IOException {
        String nonce = randomHex(16);
        HttpURLConnection c = (HttpURLConnection) new URL(url(ip, "/v1/ping", "c", nonce)).openConnection(java.net.Proxy.NO_PROXY);
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setInstanceFollowRedirects(false);
        JSONObject o;
        try {
            o = new JSONObject(Http.text(c, 1 << 16));
            if (!"downloader-ultra".equals(o.optString("app"))) throw new JSONException("other app");
        } catch (JSONException e) {
            throw new IOException("Something else is answering at that address");
        } catch (IOException e) {
            throw new IOException("No answer. Check that it's on, Tailscale is connected and Downloader Ultra is sharing");
        }
        Peer p = Peer.from(o);
        p.ip = ip;
        long now = o.optLong("now");
        if (!same(o.optString("proof"), proof(k, host(ip), nonce, p.id, now))) throw new OtherKeyException(p.name);
        long off = now - System.currentTimeMillis() / 1000;
        p.offset = Math.abs(off) > 5 ? off : 0;
        p.online = true;
        OFFSETS.put(ip, p.offset);
        return p;
    }

    /** A signed request with a JSON answer. Errors carry the text the device sent. */
    static JSONObject get(Peer p, String path, String... query) throws IOException {
        HttpURLConnection c;
        int code;
        try {
            c = Http.open(url(p.ip, path, query), "GET", null, null, null);
            code = c.getResponseCode();
        } catch (IOException e) {
            throw new IOException(p.name + " isn't answering. Check that it's on and Tailscale is connected.");
        }
        try {
            if (code == 401) throw new OtherKeyException(p.name);
            java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            JSONObject o = new JSONObject(in == null ? "{}" : Http.read(in, 64 << 20));
            if (code >= 400) throw new IOException(o.optString("error", p.name + " answered HTTP " + code));
            return o;
        } catch (JSONException e) {
            throw new IOException(p.name + " sent an answer this app doesn't understand");
        } finally {
            c.disconnect();
        }
    }

    static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }
}

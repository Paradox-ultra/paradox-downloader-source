package bot.paradox.downloader;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** The person's other devices: who they are, the shared key, and finding new ones. */
final class Devices {
    private static final Map<String, Long> LOOKED = new ConcurrentHashMap<>();

    private Devices() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("devices", Context.MODE_PRIVATE);
    }

    static synchronized void init(Context c) {
        SharedPreferences s = sp(c);
        SharedPreferences.Editor e = s.edit();
        if (s.getString("id", null) == null) e.putString("id", Link.randomHex(8));
        if (Link.normKey(s.getString("key", null)) == null) e.putString("key", Link.newKey());
        e.apply();
        Link.key = s.getString("key", null);
        for (Link.Peer p : list(c)) Link.OFFSETS.put(p.ip, p.offset);
    }

    static String id(Context c) {
        return sp(c).getString("id", "");
    }

    static String name(Context c) {
        String n = sp(c).getString("name", null);
        if (n == null) n = Settings.Global.getString(c.getContentResolver(), Settings.Global.DEVICE_NAME);
        return n == null || n.trim().isEmpty() ? Build.MODEL : n;
    }

    static void name(Context c, String n) {
        sp(c).edit().putString("name", n.trim().isEmpty() ? null : n.trim()).apply();
    }

    static synchronized void key(Context c, String k) {
        sp(c).edit().putString("key", k).apply();
        Link.key = k;
    }

    static boolean sharing(Context c) {
        return sp(c).getBoolean("share", false);
    }

    static void sharing(Context c, boolean on) {
        sp(c).edit().putBoolean("share", on).apply();
    }

    static synchronized List<Link.Peer> list(Context c) {
        List<Link.Peer> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(c).getString("peers", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(Link.Peer.from(a.getJSONObject(i)));
        } catch (JSONException ignored) {
            // Start over with an empty list.
        }
        return out;
    }

    static JSONArray json(Context c) throws JSONException {
        JSONArray a = new JSONArray();
        for (Link.Peer p : list(c)) a.put(p.json());
        return a;
    }

    private static void save(Context c, List<Link.Peer> l) {
        JSONArray a = new JSONArray();
        try {
            for (Link.Peer p : l) a.put(p.json());
        } catch (JSONException e) {
            return;
        }
        sp(c).edit().putString("peers", a.toString()).apply();
    }

    /** Adds a verified device, or refreshes it when its address or name changed. */
    static synchronized void remember(Context c, Link.Peer p) {
        if (p.id.equals(id(c))) return;
        List<Link.Peer> l = list(c), kept = new ArrayList<>();
        boolean found = false;
        for (Link.Peer o : l) {
            if (o.id.equals(p.id)) {
                kept.add(p);
                found = true;
            } else if (!o.ip.equals(p.ip)) { // an address belongs to one device: drop a reinstalled one's old entry
                kept.add(o);
            }
        }
        if (!found) kept.add(p);
        save(c, kept);
    }

    static synchronized void forget(Context c, String id) {
        List<Link.Peer> kept = new ArrayList<>();
        for (Link.Peer o : list(c)) if (!o.id.equals(id)) kept.add(o);
        save(c, kept);
    }

    /** The name of the device a download came from, for messages. */
    static String nameFor(Context c, String url) {
        if (Link.isDeviceUrl(url)) {
            for (Link.Peer p : list(c)) if (url.startsWith("http://" + Link.host(p.ip) + "/")) return p.name;
        }
        return "The device";
    }

    /** The typed key is the problem, or one is needed. */
    static final class KeyException extends IOException {
        KeyException(String m) {
            super(m);
        }
    }

    /**
     * Adds a device by address. A key typed along with it replaces this phone's key once it is
     * proven to be right. Runs on a background thread.
     */
    static Link.Peer add(Context c, String address, String typed) throws IOException {
        String key = Link.key;
        boolean typedKey = typed != null && !typed.trim().isEmpty();
        if (typedKey) {
            key = Link.normKey(typed);
            if (key == null) throw new KeyException("That isn't a device key. It has 16 letters and numbers.");
        }
        String ip = Link.resolve(address);
        if (ip.equals(Link.ownAddress())) throw new IOException("That's this phone's own address");
        Link.Peer p;
        try {
            p = Link.ping(ip, key, 10000);
        } catch (Link.OtherKeyException e) {
            throw new KeyException(typedKey ? "That key doesn't match the one on " + e.name
                    : e.name + " uses a different key. Enter the key shown on it.");
        }
        if (!key.equals(Link.key)) key(c, key);
        remember(c, p);
        return p;
    }

    /** Someone with the right key called: look back at them, so adding a device on one side is enough. */
    static void seen(Context c, String ip) {
        long now = System.currentTimeMillis();
        Long last = LOOKED.put(ip, now);
        if (last != null && now - last < 60000) {
            LOOKED.put(ip, last);
            return;
        }
        new Thread(() -> {
            try {
                remember(c, Link.ping(ip, Link.key, 5000));
            } catch (IOException ignored) {
                // It isn't sharing itself.
            }
        }, "device-look").start();
    }

    /** Checks every known device and asks those that answer about others. Takes a few seconds; background thread. */
    static List<Link.Peer> refresh(Context c) {
        List<Link.Peer> known = list(c);
        Map<String, Link.Peer> out = Collections.synchronizedMap(new LinkedHashMap<>());
        Set<String> tried = Collections.synchronizedSet(new HashSet<>());
        Set<String> more = Collections.synchronizedSet(new HashSet<>());
        String own = Link.ownAddress();
        if (own != null) tried.add(own);
        for (Link.Peer p : known) {
            out.put(p.id, p);
            tried.add(p.ip);
        }
        List<Runnable> first = new ArrayList<>();
        for (Link.Peer p : known) first.add(() -> {
            try {
                Link.Peer n = Link.ping(p.ip, Link.key, 5000);
                if (!n.id.equals(p.id)) return;
                out.put(n.id, n);
                remember(c, n);
                JSONObject o = Link.get(n, "/v1/peers");
                JSONArray a = o.optJSONArray("peers");
                for (int i = 0; a != null && i < a.length(); i++) more.add(a.getJSONObject(i).optString("ip"));
                more.addAll(Link.strings(o.optJSONArray("candidates")));
            } catch (Link.OtherKeyException e) {
                p.otherKey = true;
            } catch (IOException | JSONException ignored) {
                // Offline.
            }
        });
        all(first);
        List<Runnable> second = new ArrayList<>();
        for (String ip : new ArrayList<>(more)) {
            if (!ip.matches("100\\.\\d+\\.\\d+\\.\\d+") || !tried.add(ip)) continue;
            second.add(() -> {
                try {
                    Link.Peer n = Link.ping(ip, Link.key, 4000);
                    if (n.id.equals(id(c))) return;
                    remember(c, n);
                    out.put(n.id, n);
                } catch (IOException ignored) {
                    // Not one of ours.
                }
            });
        }
        all(second);
        List<Link.Peer> l = new ArrayList<>(out.values());
        l.sort((a, b) -> a.online != b.online ? (a.online ? -1 : 1) : a.name.compareToIgnoreCase(b.name));
        return l;
    }

    private static void all(List<Runnable> jobs) {
        CountDownLatch done = new CountDownLatch(jobs.size());
        for (Runnable r : jobs) {
            new Thread(() -> {
                try {
                    r.run();
                } finally {
                    done.countDown();
                }
            }, "device-check").start();
        }
        try {
            done.await(12, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- this phone's files ----------------------------------------------------------------

    /** Phone storage and memory cards. */
    static List<LinkServer.Place> places(Context c) {
        List<LinkServer.Place> out = new ArrayList<>();
        File main = Environment.getExternalStorageDirectory();
        out.add(new LinkServer.Place("Phone storage", main));
        for (String[] d : new String[][] {{"Downloads", "Download"}, {"Camera", "DCIM"}, {"Pictures", "Pictures"},
                {"Documents", "Documents"}, {"Movies", "Movies"}, {"Music", "Music"},
                {"WhatsApp", "Android/media/com.whatsapp/WhatsApp/Media"}}) {
            File f = new File(main, d[1]);
            if (f.isDirectory()) out.add(new LinkServer.Place(d[0], f));
        }
        for (File f : c.getExternalFilesDirs(null)) {
            if (f == null) continue;
            int i = f.getPath().indexOf("/Android/");
            if (i <= 0) continue;
            File root = new File(f.getPath().substring(0, i));
            if (!root.equals(main)) out.add(new LinkServer.Place("Memory card", root));
        }
        return out;
    }

    static boolean canReadFiles(Context c) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return c.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
}

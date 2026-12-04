package bot.paradox.downloader;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebExtensionController;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Firefox's engine (GeckoView) for the built-in browser, with the real uBlock Origin installed.
 *
 * <p>uBlock Origin is bundled in the APK (fetched fresh at every build) and installed as a
 * built-in extension. It downloads and updates its own filter lists from its usual servers,
 * exactly as it does in Firefox. A small helper extension lets the app read the cookies a
 * download needs and the page's HTML for "Scan links".
 *
 * <p>Everything here runs on the main thread.
 */
final class Gecko {
    private static final String TAG = "Gecko";
    static final String UBO_ID = "uBlock0@raymondhill.net";
    private static final String UBO_URI = "resource://android/assets/ublock/";
    private static final String HELPER_ID = "helper@downloader-ultra";
    private static final String HELPER_URI = "resource://android/assets/helper/";
    private static final String PREF_OFF = "adblockOff";

    private static GeckoRuntime runtime;
    private static WebExtension ublock, helper;
    private static WebExtension.Port helperPort;
    private static int pendingInstalls;
    private static final List<Runnable> waiting = new ArrayList<>();
    private static final Map<Integer, Callback> cookieAsks = new HashMap<>();
    private static int nextId;
    private static final Handler main = new Handler(Looper.getMainLooper());

    interface Callback {
        void done(String value);
    }

    private Gecko() {
    }

    /** The one engine for the whole app (GeckoView allows only one per process). */
    static GeckoRuntime runtime(Context c) {
        if (runtime == null) {
            GeckoRuntimeSettings settings = new GeckoRuntimeSettings.Builder()
                    .consoleOutput(false)
                    .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM)
                    .build();
            runtime = GeckoRuntime.create(c.getApplicationContext(), settings);
            install(c.getApplicationContext());
        }
        return runtime;
    }

    private static void install(Context c) {
        WebExtensionController wc = runtime.getWebExtensionController();
        pendingInstalls = 2;
        wc.ensureBuiltIn(UBO_URI, UBO_ID).accept(ext -> {
            ublock = ext;
            Log.i(TAG, "uBlock Origin " + (ext == null ? "?" : ext.metaData.version) + " ready");
            boolean want = blocking(c);
            if (ext != null && ext.metaData.enabled != want) {
                setEnabled(want, () -> installed());
            } else {
                installed();
            }
        }, e -> {
            Log.e(TAG, "uBlock Origin failed to install", e);
            installed();
        });
        wc.ensureBuiltIn(HELPER_URI, HELPER_ID).accept(ext -> {
            helper = ext;
            if (ext != null) ext.setMessageDelegate(helperDelegate, "browser");
            installed();
        }, e -> {
            Log.e(TAG, "Helper extension failed to install", e);
            installed();
        });
    }

    private static void installed() {
        if (--pendingInstalls > 0) return;
        List<Runnable> run = new ArrayList<>(waiting);
        waiting.clear();
        for (Runnable r : run) r.run();
    }

    /** Runs {@code r} once the extensions are installed, so the first page is already filtered. */
    static void whenReady(Context c, Runnable r) {
        runtime(c);
        if (pendingInstalls <= 0) r.run();
        else waiting.add(r);
    }

    static boolean ready() {
        return runtime != null && pendingInstalls <= 0;
    }

    static WebExtension helper() {
        return helper;
    }

    /** Whether uBlock Origin is installed (false if the build could not bundle it). */
    static boolean hasUblock() {
        return ublock != null;
    }

    // ---- ad blocker switch -------------------------------------------------------------------

    static boolean blocking(Context c) {
        return !Prefs.flag(c, PREF_OFF);
    }

    /** Turns uBlock Origin on or off for the whole browser; {@code done} runs when it has switched. */
    static void blocking(Context c, boolean on, Runnable done) {
        Prefs.flag(c, PREF_OFF, !on);
        if (runtime == null || ublock == null) {
            if (done != null) done.run();
            return;
        }
        setEnabled(on, done);
    }

    private static void setEnabled(boolean on, Runnable done) {
        WebExtensionController wc = runtime.getWebExtensionController();
        try {
            (on ? wc.enable(ublock, WebExtensionController.EnableSource.APP)
                    : wc.disable(ublock, WebExtensionController.EnableSource.APP)).accept(ext -> {
                if (ext != null) ublock = ext;
                if (done != null) done.run();
            }, e -> {
                Log.w(TAG, "Couldn't switch uBlock Origin " + (on ? "on" : "off"), e);
                if (done != null) done.run();
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't switch uBlock Origin", e);
            if (done != null) done.run();
        }
    }

    /** uBlock Origin's own dashboard (filter lists, "Update now", whitelist), or null. */
    static String ublockSettingsUrl() {
        return ublock == null ? null : ublock.metaData.optionsPageUrl;
    }

    static String ublockVersion() {
        return ublock == null ? null : ublock.metaData.version;
    }

    // ---- cookies for downloads -------------------------------------------------------------

    /** All cookies the browser holds for {@code url} (including HttpOnly ones), or "" if none. */
    static void cookies(String url, Callback cb) {
        WebExtension.Port port = helperPort;
        if (port == null) {
            cb.done("");
            return;
        }
        int id = ++nextId;
        cookieAsks.put(id, cb);
        try {
            port.postMessage(new JSONObject().put("type", "cookies").put("id", id).put("url", url));
        } catch (Exception e) {
            cookieAsks.remove(id);
            cb.done("");
            return;
        }
        // Never hold up a download for long if the helper doesn't answer.
        main.postDelayed(() -> {
            Callback late = cookieAsks.remove(id);
            if (late != null) late.done("");
        }, 2500);
    }

    private static final WebExtension.MessageDelegate helperDelegate = new WebExtension.MessageDelegate() {
        @Override
        public void onConnect(WebExtension.Port port) {
            helperPort = port;
            port.setDelegate(new WebExtension.PortDelegate() {
                @Override
                public void onPortMessage(Object message, WebExtension.Port p) {
                    if (!(message instanceof JSONObject)) return;
                    JSONObject m = (JSONObject) message;
                    Callback cb = cookieAsks.remove(m.optInt("id"));
                    if (cb != null) cb.done(m.optString("cookie", ""));
                }

                @Override
                public void onDisconnect(WebExtension.Port p) {
                    if (helperPort == p) helperPort = null;
                }
            });
        }
    };
}

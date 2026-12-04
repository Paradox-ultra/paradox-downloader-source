package bot.paradox.downloader;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.webkit.URLUtil;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;

import org.json.JSONObject;
import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSession.PromptDelegate;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebResponse;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Built-in browser for pages that need a countdown, a captcha or a sign-in. It runs on
 * Firefox's engine with the real uBlock Origin (see {@link Gecko}), so ads, trackers, pop-ups
 * and anti-adblock scripts are handled the same way as in Firefox with uBlock Origin.
 *
 * <p>Any download the page starts is handed to the download engine with the page's cookies;
 * "Scan links" lists the mirrors on the current page.
 */
public final class BrowserActivity extends AppCompatActivity {
    private static final String EXTRA_UBO_SETTINGS = "ubo_settings";

    private GeckoView view;
    private GeckoSession session;
    private MaterialToolbar bar;
    private LinearProgressIndicator progress;
    private String pageUrl;
    private boolean canGoBack, handedOff;
    private WebExtension.Port pagePort;
    private int nextAsk;
    private final Map<Integer, Gecko.Callback> htmlAsks = new HashMap<>();

    static void open(Context c, String url) {
        c.startActivity(new Intent(c, BrowserActivity.class).putExtra("url", url));
    }

    /** Opens uBlock Origin's own dashboard (filter lists, "Update now", trusted sites). */
    static void openUblockSettings(Context c) {
        c.startActivity(new Intent(c, BrowserActivity.class).putExtra(EXTRA_UBO_SETTINGS, true));
    }

    @Override
    protected void onCreate(Bundle state) {
        EdgeToEdge.enable(this);
        super.onCreate(state);
        Prefs.applyAmoled(this);
        setContentView(R.layout.activity_browser);
        bar = findViewById(R.id.toolbar);
        progress = findViewById(R.id.progress);
        view = findViewById(R.id.web);

        bar.setNavigationOnClickListener(v -> finish());
        bar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_scan) scan();
            else if (id == R.id.action_reload) session.reload();
            else if (id == R.id.action_external) external();
            else if (id == R.id.action_adblock) toggleBlocker();
            else if (id == R.id.action_ubo_settings) showUblockSettings();
            else return false;
            return true;
        });
        shieldIcon();

        session = new GeckoSession(new GeckoSessionSettings.Builder()
                .usePrivateMode(false)
                .build());
        session.setContentDelegate(content);
        session.setNavigationDelegate(navigation);
        session.setProgressDelegate(progressDelegate);
        session.setPromptDelegate(prompts);
        session.open(Gecko.runtime(this));
        view.setSession(session);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (canGoBack) session.goBack();
                else finish();
            }
        });

        // Wait for uBlock Origin to be installed so the first page is already filtered.
        Gecko.whenReady(this, this::begin);
    }

    private void begin() {
        if (isDestroyed()) return;
        WebExtension helper = Gecko.helper();
        if (helper != null) session.getWebExtensionController().setMessageDelegate(helper, pageDelegate, "browser");
        shieldIcon();
        if (getIntent().getBooleanExtra(EXTRA_UBO_SETTINGS, false)) {
            showUblockSettings();
            return;
        }
        String url = getIntent().getStringExtra("url");
        if (url != null) session.loadUri(url);
    }

    @Override
    protected void onDestroy() {
        try {
            view.releaseSession();
            session.close();
        } catch (RuntimeException ignored) {
            // Already closed.
        }
        super.onDestroy();
    }

    // ---- page events -----------------------------------------------------------------------------

    private final GeckoSession.ContentDelegate content = new GeckoSession.ContentDelegate() {
        @Override
        public void onTitleChange(GeckoSession s, String title) {
            bar.setTitle(title == null || title.isEmpty() ? "Browser" : title);
        }

        @Override
        public void onExternalResponse(GeckoSession s, WebResponse response) {
            download(response);
        }

        @Override
        public void onCrash(GeckoSession s) {
            closed();
        }

        @Override
        public void onKill(GeckoSession s) {
            closed();
        }
    };

    private void closed() {
        // The page ran the phone out of memory or the engine crashed. Close just the browser,
        // so the app and its downloads keep going.
        if (isFinishing()) return;
        Toast.makeText(this, "The page stopped working and was closed", Toast.LENGTH_LONG).show();
        finish();
    }

    private final GeckoSession.NavigationDelegate navigation = new GeckoSession.NavigationDelegate() {
        @Override
        public void onLocationChange(GeckoSession s, String url, List<GeckoSession.PermissionDelegate.ContentPermission> perms,
                                     Boolean hasUserGesture) {
            pageUrl = url;
            String host = url == null ? null : Uri.parse(url).getHost();
            bar.setSubtitle(host == null ? "" : host);
        }

        @Override
        public void onCanGoBack(GeckoSession s, boolean can) {
            canGoBack = can;
        }

        @Override
        public GeckoResult<AllowOrDeny> onLoadRequest(GeckoSession s, LoadRequest req) {
            // Web pages only: links that try to open other apps (intent:, market:, …) are ignored.
            String scheme = Uri.parse(req.uri).getScheme();
            if (scheme == null) return GeckoResult.allow();
            switch (scheme.toLowerCase(Locale.ROOT)) {
                case "http":
                case "https":
                case "about":
                case "data":
                case "blob":
                case "javascript":
                case "moz-extension":
                case "resource":
                    return GeckoResult.allow();
                default:
                    return GeckoResult.deny();
            }
        }

        @Override
        public GeckoResult<GeckoSession> onNewSession(GeckoSession s, String uri) {
            // Pages that open a new tab: the site's own pages open here; anything else is held
            // back with a one-tap way to open it, so pop-up ads never get a window.
            String host = Uri.parse(uri).getHost();
            String pageHost = pageUrl == null ? null : Uri.parse(pageUrl).getHost();
            if (host != null && pageHost != null && sameSite(host, pageHost)) {
                session.loadUri(uri);
            } else if (host != null) {
                Snackbar.make(view, "Blocked a pop-up to " + host, Snackbar.LENGTH_LONG)
                        .setAction("Open", v -> session.loadUri(uri))
                        .show();
            }
            return null;
        }
    };

    private final GeckoSession.ProgressDelegate progressDelegate = new GeckoSession.ProgressDelegate() {
        @Override
        public void onProgressChange(GeckoSession s, int p) {
            progress.setVisibility(p < 100 ? View.VISIBLE : View.GONE);
            progress.setProgressCompat(p, true);
        }
    };

    /** Same registrable domain, roughly: compares the last two labels (three for co.in-style names). */
    static boolean sameSite(String a, String b) {
        return site(a.toLowerCase(Locale.ROOT)).equals(site(b.toLowerCase(Locale.ROOT)));
    }

    private static String site(String host) {
        String[] p = host.split("\\.");
        if (p.length <= 2) return host;
        int keep = p[p.length - 2].length() <= 3 && p[p.length - 1].length() == 2 ? 3 : 2;
        StringBuilder s = new StringBuilder();
        for (int i = Math.max(0, p.length - keep); i < p.length; i++) {
            if (s.length() > 0) s.append('.');
            s.append(p[i]);
        }
        return s.toString();
    }

    // ---- downloads -------------------------------------------------------------------------------

    private void download(WebResponse response) {
        if (handedOff) return;
        String url = response.uri;
        String disposition = header(response.headers, "Content-Disposition");
        String mime = header(response.headers, "Content-Type");
        long length = -1;
        try {
            String len = header(response.headers, "Content-Length");
            if (len != null) length = Long.parseLong(len.trim());
        } catch (NumberFormatException ignored) {
            // Unknown size.
        }
        try {
            if (response.body != null) response.body.close(); // the download engine fetches it itself
        } catch (Exception ignored) {
            // Nothing to close.
        }
        if (url == null || !url.startsWith("http")) {
            Toast.makeText(this, "This download can only be saved by the page itself", Toast.LENGTH_LONG).show();
            return;
        }
        handedOff = true;
        final long size = length;
        Gecko.cookies(url, cookie -> {
            Option o = new Option(url, URLUtil.guessFileName(url, disposition, mime));
            o.name = Http.filename(disposition);
            o.size = size;
            o.cookie = cookie == null || cookie.isEmpty() ? null : cookie;
            o.referer = pageUrl;
            DownloadService.add(this, o, getIntent().getStringExtra("url"));
            Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show();
            finish();
        });
    }

    private static String header(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    // ---- "Scan links" ----------------------------------------------------------------------------

    private final WebExtension.MessageDelegate pageDelegate = new WebExtension.MessageDelegate() {
        @Override
        public void onConnect(WebExtension.Port port) {
            pagePort = port;
            port.setDelegate(new WebExtension.PortDelegate() {
                @Override
                public void onPortMessage(Object message, WebExtension.Port p) {
                    if (!(message instanceof JSONObject)) return;
                    JSONObject m = (JSONObject) message;
                    Gecko.Callback cb = htmlAsks.remove(m.optInt("id"));
                    if (cb != null) cb.done(m.optString("html", ""));
                }

                @Override
                public void onDisconnect(WebExtension.Port p) {
                    if (pagePort == p) pagePort = null;
                }
            });
        }
    };

    private void scan() {
        String page = pageUrl;
        WebExtension.Port port = pagePort;
        if (page == null || port == null) {
            Toast.makeText(this, "The page is still loading. Try again in a moment.", Toast.LENGTH_SHORT).show();
            return;
        }
        int id = ++nextAsk;
        htmlAsks.put(id, html -> Gecko.cookies(page, cookie -> showLinks(page, html, cookie)));
        try {
            port.postMessage(new JSONObject().put("type", "html").put("id", id));
        } catch (Exception e) {
            htmlAsks.remove(id);
        }
    }

    private void showLinks(String page, String html, String cookie) {
        if (isDestroyed()) return;
        List<Option> options = Resolver.scan(page, html, cookie == null || cookie.isEmpty() ? null : cookie);
        if (options.isEmpty()) {
            Toast.makeText(this, "No download links found yet. Tap the site's download button.", Toast.LENGTH_LONG).show();
            return;
        }
        String[] labels = new String[options.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = options.get(i).label + "\n" + options.get(i).detail();
        new MaterialAlertDialogBuilder(this)
                .setTitle(options.size() + " links found")
                .setItems(labels, (d, w) -> session.loadUri(options.get(w).url))
                .setNegativeButton("Close", null)
                .show();
    }

    // ---- ad blocker ------------------------------------------------------------------------------

    private void shieldIcon() {
        android.view.MenuItem item = bar.getMenu().findItem(R.id.action_adblock);
        if (item == null) return;
        boolean on = Gecko.blocking(this);
        item.setTitle(on ? "Ad blocker: on" : "Ad blocker: off");
        if (item.getIcon() != null) item.getIcon().mutate().setAlpha(on ? 255 : 90);
    }

    private void toggleBlocker() {
        boolean on = !Gecko.blocking(this);
        Gecko.blocking(this, on, () -> {
            if (isDestroyed()) return;
            shieldIcon();
            session.reload();
        });
        shieldIcon();
        Toast.makeText(this, on ? "Ad blocker on" : "Ad blocker off. Turn it on from the shield.", Toast.LENGTH_SHORT).show();
    }

    private void showUblockSettings() {
        String url = Gecko.ublockSettingsUrl();
        if (url == null) {
            Toast.makeText(this, "uBlock Origin is still starting. Try again in a moment.", Toast.LENGTH_SHORT).show();
            return;
        }
        bar.setTitle("uBlock Origin");
        session.loadUri(url);
    }

    private void external() {
        String url = pageUrl;
        if (url == null || !url.startsWith("http")) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (Exception e) {
            Toast.makeText(this, "No browser found", Toast.LENGTH_SHORT).show();
        }
    }

    // ---- page dialogs (alert, confirm, prompt, drop-down lists, sign-in) ---------------------------

    private final PromptDelegate prompts = new PromptDelegate() {
        @Override
        public GeckoResult<PromptDelegate.PromptResponse> onAlertPrompt(GeckoSession s, PromptDelegate.AlertPrompt p) {
            GeckoResult<PromptDelegate.PromptResponse> r = new GeckoResult<>();
            new MaterialAlertDialogBuilder(BrowserActivity.this)
                    .setTitle(titleOr(p.title))
                    .setMessage(p.message)
                    .setPositiveButton("OK", null)
                    .setOnDismissListener(d -> dismissed(r, p))
                    .show();
            return r;
        }

        @Override
        public GeckoResult<PromptDelegate.PromptResponse> onButtonPrompt(GeckoSession s, PromptDelegate.ButtonPrompt p) {
            GeckoResult<PromptDelegate.PromptResponse> r = new GeckoResult<>();
            new MaterialAlertDialogBuilder(BrowserActivity.this)
                    .setTitle(titleOr(p.title))
                    .setMessage(p.message)
                    .setPositiveButton("OK", (d, w) -> complete(r, p.confirm(PromptDelegate.ButtonPrompt.Type.POSITIVE)))
                    .setNegativeButton("Cancel", (d, w) -> complete(r, p.confirm(PromptDelegate.ButtonPrompt.Type.NEGATIVE)))
                    .setOnDismissListener(d -> dismissed(r, p))
                    .show();
            return r;
        }

        @Override
        public GeckoResult<PromptDelegate.PromptResponse> onTextPrompt(GeckoSession s, PromptDelegate.TextPrompt p) {
            GeckoResult<PromptDelegate.PromptResponse> r = new GeckoResult<>();
            EditText input = new EditText(BrowserActivity.this);
            input.setText(p.defaultValue);
            new MaterialAlertDialogBuilder(BrowserActivity.this)
                    .setTitle(titleOr(p.title))
                    .setMessage(p.message)
                    .setView(padded(input))
                    .setPositiveButton("OK", (d, w) -> complete(r, p.confirm(input.getText().toString())))
                    .setNegativeButton("Cancel", null)
                    .setOnDismissListener(d -> dismissed(r, p))
                    .show();
            return r;
        }

        @Override
        public GeckoResult<PromptDelegate.PromptResponse> onAuthPrompt(GeckoSession s, PromptDelegate.AuthPrompt p) {
            GeckoResult<PromptDelegate.PromptResponse> r = new GeckoResult<>();
            boolean onlyPassword = (p.authOptions.flags & PromptDelegate.AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD) != 0;
            LinearLayout box = new LinearLayout(BrowserActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            EditText user = new EditText(BrowserActivity.this);
            user.setHint("Username");
            if (p.authOptions.username != null) user.setText(p.authOptions.username);
            EditText pass = new EditText(BrowserActivity.this);
            pass.setHint("Password");
            pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            if (!onlyPassword) box.addView(user);
            box.addView(pass);
            new MaterialAlertDialogBuilder(BrowserActivity.this)
                    .setTitle(titleOr(p.title))
                    .setMessage(p.message)
                    .setView(padded(box))
                    .setPositiveButton("Sign in", (d, w) -> complete(r, onlyPassword
                            ? p.confirm(pass.getText().toString())
                            : p.confirm(user.getText().toString(), pass.getText().toString())))
                    .setNegativeButton("Cancel", null)
                    .setOnDismissListener(d -> dismissed(r, p))
                    .show();
            return r;
        }

        @Override
        public GeckoResult<PromptDelegate.PromptResponse> onChoicePrompt(GeckoSession s, PromptDelegate.ChoicePrompt p) {
            GeckoResult<PromptDelegate.PromptResponse> r = new GeckoResult<>();
            java.util.ArrayList<PromptDelegate.ChoicePrompt.Choice> flat = new java.util.ArrayList<>();
            flatten(p.choices, flat);
            String[] labels = new String[flat.size()];
            boolean[] checked = new boolean[flat.size()];
            int selected = -1;
            for (int i = 0; i < labels.length; i++) {
                labels[i] = flat.get(i).label;
                checked[i] = flat.get(i).selected;
                if (checked[i] && selected < 0) selected = i;
            }
            MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(BrowserActivity.this).setTitle(titleOr(p.title));
            if (p.type == PromptDelegate.ChoicePrompt.Type.MULTIPLE) {
                b.setMultiChoiceItems(labels, checked, (d, w, on) -> checked[w] = on)
                        .setPositiveButton("OK", (d, w) -> {
                            java.util.ArrayList<String> ids = new java.util.ArrayList<>();
                            for (int i = 0; i < checked.length; i++) if (checked[i]) ids.add(flat.get(i).id);
                            complete(r, p.confirm(ids.toArray(new String[0])));
                        })
                        .setNegativeButton("Cancel", null);
            } else {
                b.setSingleChoiceItems(labels, selected, (d, w) -> {
                    complete(r, p.confirm(flat.get(w)));
                    d.dismiss();
                });
            }
            b.setOnDismissListener(d -> dismissed(r, p)).show();
            return r;
        }

        @Override
        public GeckoResult<PromptDelegate.PromptResponse> onBeforeUnloadPrompt(GeckoSession s, PromptDelegate.BeforeUnloadPrompt p) {
            return GeckoResult.fromValue(p.confirm(AllowOrDeny.ALLOW));
        }

        @Override
        public GeckoResult<PromptDelegate.PromptResponse> onRepostConfirmPrompt(GeckoSession s, PromptDelegate.RepostConfirmPrompt p) {
            return GeckoResult.fromValue(p.confirm(AllowOrDeny.ALLOW));
        }
    };

    private static void flatten(PromptDelegate.ChoicePrompt.Choice[] in, List<PromptDelegate.ChoicePrompt.Choice> out) {
        if (in == null) return;
        for (PromptDelegate.ChoicePrompt.Choice c : in) {
            if (c.items != null) flatten(c.items, out); // option groups
            else if (!c.separator && !c.disabled) out.add(c);
        }
    }

    /** Completes once; later calls (e.g. the dismiss that follows a button) are ignored. */
    private static void complete(GeckoResult<PromptDelegate.PromptResponse> r, PromptDelegate.PromptResponse value) {
        try {
            r.complete(value);
        } catch (IllegalStateException alreadyDone) {
            // The first answer wins.
        }
    }

    /** A dialog closed without an answer (back button, tap outside). */
    private static void dismissed(GeckoResult<PromptDelegate.PromptResponse> r, PromptDelegate.BasePrompt p) {
        if (!p.isComplete()) complete(r, p.dismiss());
    }

    private String titleOr(String title) {
        if (title != null && !title.isEmpty()) return title;
        String host = pageUrl == null ? null : Uri.parse(pageUrl).getHost();
        return host != null ? host : "This page says";
    }

    private View padded(View v) {
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(v, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }
}

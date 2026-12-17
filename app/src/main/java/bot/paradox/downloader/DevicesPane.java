package bot.paradox.downloader;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.core.widget.NestedScrollView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.text.Collator;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The Devices tab: the person's other devices, their folders, and sharing this phone's own files. */
final class DevicesPane {
    private static final String[] SORTS = {"Name", "Newest first", "Largest first"};

    private static final class Entry {
        String name, path;
        boolean dir, place;
        long size, time;
        int scroll; // where the list was when this folder was left for a deeper one
    }

    private final MainActivity a;
    private final ExecutorService bg = Executors.newCachedThreadPool();
    private final View back, sort, zip, progress, home;
    private final TextView title, subtitle, empty, shareDetail;
    private final LinearLayout rows, me;
    private final MaterialSwitch share;
    private final RecyclerView files;
    private final LinearLayoutManager layout;
    private final FileAdapter adapter = new FileAdapter();

    private List<Link.Peer> peers;
    private Link.Peer device; // the one being browsed, or null on the device list
    private final List<Entry> stack = new ArrayList<>();
    private List<Entry> entries = new ArrayList<>();
    private int turn; // answers to an older question are dropped
    private boolean settingSwitch;

    DevicesPane(MainActivity a, View root) {
        this.a = a;
        back = root.findViewById(R.id.dev_back);
        sort = root.findViewById(R.id.dev_sort);
        zip = root.findViewById(R.id.dev_zip);
        progress = root.findViewById(R.id.dev_progress);
        home = root.findViewById(R.id.dev_home);
        title = root.findViewById(R.id.dev_title);
        subtitle = root.findViewById(R.id.dev_subtitle);
        empty = root.findViewById(R.id.dev_empty);
        shareDetail = root.findViewById(R.id.dev_share_detail);
        rows = root.findViewById(R.id.dev_rows);
        me = root.findViewById(R.id.dev_me);
        share = root.findViewById(R.id.dev_share);
        files = root.findViewById(R.id.dev_files);
        layout = new LinearLayoutManager(a);
        files.setLayoutManager(layout);
        files.setAdapter(adapter);
        back.setOnClickListener(v -> back());
        sort.setOnClickListener(v -> pickSort());
        zip.setOnClickListener(v -> confirmZip());
        root.findViewById(R.id.dev_refresh).setOnClickListener(v -> refresh());
        root.findViewById(R.id.dev_add).setOnClickListener(v -> addDevice("", ""));
        share.setOnCheckedChangeListener((b, on) -> {
            if (!settingSwitch) setSharing(on);
        });
        peers = Devices.list(a);
        draw();
    }

    /** The tab was opened, or the app came back to it. */
    void show() {
        drawMe();
        if (device == null) refresh();
    }

    void destroy() {
        bg.shutdownNow();
    }

    /** Goes one level up. False on the device list. */
    boolean back() {
        if (device == null) return false;
        if (stack.isEmpty()) {
            device = null;
            draw();
            refresh();
        } else {
            stack.remove(stack.size() - 1);
            load();
        }
        return true;
    }

    private void refresh() {
        if (device != null) {
            load();
            return;
        }
        int t = ++turn;
        busy(true);
        run(() -> {
            List<Link.Peer> l = Devices.refresh(a.getApplicationContext());
            ui(t, () -> {
                peers = l;
                busy(false);
                draw();
            });
        });
    }

    // ---- threads ---------------------------------------------------------------------------

    private void run(Runnable r) {
        try {
            bg.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // The screen is closing.
        }
    }

    private void ui(int t, Runnable r) {
        a.runOnUiThread(() -> {
            if (t == turn && !a.isFinishing() && !a.isDestroyed()) r.run();
        });
    }

    private void busy(boolean on) {
        progress.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
    }

    // ---- the device list -------------------------------------------------------------------

    private void draw() {
        boolean browsing = device != null;
        back.setVisibility(browsing ? View.VISIBLE : View.GONE);
        home.setVisibility(browsing ? View.GONE : View.VISIBLE);
        files.setVisibility(browsing ? View.VISIBLE : View.GONE);
        sort.setVisibility(browsing && !stack.isEmpty() ? View.VISIBLE : View.GONE);
        zip.setVisibility(browsing && !stack.isEmpty() ? View.VISIBLE : View.GONE);
        empty.setVisibility(View.GONE);
        if (browsing) {
            Entry cur = stack.isEmpty() ? null : stack.get(stack.size() - 1);
            title.setText(cur == null ? device.name : cur.name);
            title.setTextAppearance(R.style.TextAppearance_Ultra_TitleLarge);
            subtitle.setText(cur == null ? "Choose a place to look in" : cur.path);
            return;
        }
        title.setText("Devices");
        title.setTextAppearance(R.style.TextAppearance_Ultra_HeadlineMedium);
        int on = 0;
        for (Link.Peer p : peers) if (p.online) on++;
        subtitle.setText(peers.isEmpty() ? "Get files from your other devices"
                : on + " of " + peers.size() + " online");
        rows.removeAllViews();
        if (Link.ownAddress() == null) {
            row(rows, R.drawable.ic_error, "Tailscale is off on this phone", "Open Tailscale and connect", v -> openTailscale());
        }
        if (peers.isEmpty()) {
            TextView t = new TextView(a);
            t.setTextAppearance(R.style.TextAppearance_Ultra_BodyLarge);
            t.setPadding(a.dp(20), a.dp(12), a.dp(20), a.dp(8));
            t.setText("No devices yet. Run Downloader Ultra on the other device, then add it here with its "
                    + "Tailscale address and device key.");
            rows.addView(t);
        }
        for (Link.Peer p : peers) {
            String state = p.online ? "Online" : p.otherKey ? "Uses a different key" : "Offline";
            View v = row(rows, icon(p.os), p.name, os(p.os) + " · " + p.ip + " · " + state, x -> open(p));
            v.setAlpha(p.online ? 1f : 0.6f);
            v.setOnLongClickListener(x -> {
                confirmForget(p);
                return true;
            });
        }
        drawMe();
    }

    private void drawMe() {
        boolean sharing = Devices.sharing(a) && Devices.canReadFiles(a);
        settingSwitch = true;
        share.setChecked(sharing);
        settingSwitch = false;
        String own = Link.ownAddress();
        shareDetail.setText(!sharing ? "Off. Your other devices can't open files on this phone."
                : own == null ? "On, waiting for Tailscale to connect."
                : "On. Your devices can open and download files here, but not change them.");
        me.removeAllViews();
        row(me, R.drawable.ic_phone, Devices.name(a), own == null ? "Not connected to Tailscale" : "Tailscale address " + own, v -> rename());
        row(me, R.drawable.ic_key, "Device key", "The same on all your devices. Tap to show it.", v -> showKey());
    }

    private View row(LinearLayout into, int icon, String t, String detail, View.OnClickListener click) {
        View v = LayoutInflater.from(a).inflate(R.layout.item_setting, into, false);
        ((ImageView) v.findViewById(R.id.setting_icon)).setImageResource(icon);
        ((TextView) v.findViewById(R.id.setting_title)).setText(t);
        ((TextView) v.findViewById(R.id.setting_detail)).setText(detail);
        v.setPadding(a.dp(20), v.getPaddingTop(), a.dp(20), v.getPaddingBottom()); // in line with the title
        v.setOnClickListener(click);
        into.addView(v);
        return v;
    }

    private static int icon(String os) {
        return "android".equals(os) ? R.drawable.ic_phone : "linux".equals(os) ? R.drawable.ic_server : R.drawable.ic_computer;
    }

    private static String os(String os) {
        switch (os) {
            case "android": return "Android";
            case "windows": return "Windows";
            case "linux": return "Linux";
            case "mac": return "Mac";
            default: return "Device";
        }
    }

    private void openTailscale() {
        Intent i = a.getPackageManager().getLaunchIntentForPackage("com.tailscale.ipn");
        if (i == null) i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://tailscale.com/download/android"))
                .setPackage(null).addCategory(Intent.CATEGORY_BROWSABLE);
        try {
            a.startActivity(i);
        } catch (Exception e) {
            a.toast("Install Tailscale from the Play Store first");
        }
    }

    private void open(Link.Peer p) {
        if (p.online) {
            device = p;
            stack.clear();
            load();
        } else if (p.otherKey) {
            addDevice(p.ip, "");
        } else {
            new MaterialAlertDialogBuilder(a)
                    .setTitle(p.name + " is offline")
                    .setMessage("Check that it's on, connected to Tailscale, and sharing in Downloader Ultra.")
                    .setPositiveButton("Try again", (d, w) -> refresh())
                    .setNeutralButton("Remove", (d, w) -> confirmForget(p))
                    .setNegativeButton("Close", null)
                    .show();
        }
    }

    private void confirmForget(Link.Peer p) {
        new MaterialAlertDialogBuilder(a)
                .setTitle("Remove " + p.name + "?")
                .setMessage("It comes back by itself if it still uses the same key and is online. "
                        + "To shut a device out for good, change the key on your other devices.")
                .setPositiveButton("Remove", (d, w) -> {
                    Devices.forget(a, p.id);
                    peers = new ArrayList<>(peers);
                    peers.removeIf(x -> x.id.equals(p.id));
                    draw();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---- adding, name and key --------------------------------------------------------------

    private void addDevice(String address, String key) {
        NestedScrollView v = (NestedScrollView) LayoutInflater.from(a).inflate(R.layout.sheet_device, null);
        TextInputLayout box = v.findViewById(R.id.first_box), keyBox = v.findViewById(R.id.second_box);
        TextInputEditText addr = v.findViewById(R.id.first), k = v.findViewById(R.id.second);
        box.setHint("Tailscale address or name");
        keyBox.setHint("Its device key");
        keyBox.setHelperText("Leave empty if it already uses this phone's key");
        addr.setText(address);
        k.setText(key);
        BottomSheetDialog d = new BottomSheetDialog(a);
        d.setContentView(v);
        d.getBehavior().setSkipCollapsed(true);
        d.getBehavior().setState(BottomSheetBehavior.STATE_EXPANDED);
        if (d.getWindow() != null) {
            d.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        d.show();
        View yes = v.findViewById(R.id.add);
        k.setOnEditorActionListener((x, id, ev) -> yes.performClick());
        yes.setOnClickListener(x -> {
            yes.setEnabled(false);
            box.setError(null);
            keyBox.setError(null);
            String ad = String.valueOf(addr.getText()), ke = String.valueOf(k.getText());
            run(() -> {
                String error = null;
                boolean keyed = false;
                Link.Peer p = null;
                try {
                    p = Devices.add(a.getApplicationContext(), ad, ke);
                } catch (IOException e) {
                    error = e.getMessage();
                    keyed = e instanceof Devices.KeyException;
                } catch (RuntimeException e) {
                    error = "That address doesn't work";
                }
                String err = error;
                boolean keyProblem = keyed;
                Link.Peer added = p;
                a.runOnUiThread(() -> {
                    if (a.isDestroyed() || !d.isShowing()) return;
                    yes.setEnabled(true);
                    if (err != null) {
                        (keyProblem ? keyBox : box).setError(err);
                        (keyProblem ? k : addr).requestFocus();
                        if (keyProblem) v.post(() -> v.smoothScrollTo(0, v.getChildAt(0).getHeight()));
                        return;
                    }
                    d.dismiss();
                    a.toast("Added " + added.name);
                    refresh();
                });
            });
        });
    }

    private interface Typed {
        /** Returns an error to show, or null when done. */
        String done(String text);
    }

    private void ask(String heading, String hint, String value, Typed cb) {
        View v = LayoutInflater.from(a).inflate(R.layout.dialog_text, null);
        TextInputLayout box = v.findViewById(R.id.first_box);
        TextInputEditText in = v.findViewById(R.id.first);
        box.setHint(hint);
        in.setText(value);
        AlertDialog d = new MaterialAlertDialogBuilder(a).setTitle(heading).setView(v)
                .setPositiveButton("Save", null).setNegativeButton("Cancel", null).show();
        View yes = d.getButton(AlertDialog.BUTTON_POSITIVE);
        in.setOnEditorActionListener((x, id, ev) -> yes.performClick());
        yes.setOnClickListener(x -> {
            String e = cb.done(String.valueOf(in.getText()));
            if (e == null) d.dismiss();
            else box.setError(e);
        });
    }

    private void rename() {
        ask("Name of this phone", "Name", Devices.name(a), t -> {
            if (t.length() > 60) return "Use up to 60 letters";
            Devices.name(a, t);
            drawMe();
            return null;
        });
    }

    private void showKey() {
        String shown = Link.showKey(Link.key);
        new MaterialAlertDialogBuilder(a)
                .setTitle(shown)
                .setMessage("Enter this key on your other devices. Anyone on your Tailscale network who has it can "
                        + "open the files you share, so don't give it to others.")
                .setPositiveButton("Copy", (d, w) -> {
                    ClipData c = ClipData.newPlainText("Device key", shown);
                    PersistableBundle hide = new PersistableBundle();
                    hide.putBoolean(Build.VERSION.SDK_INT >= 33 ? ClipDescription.EXTRA_IS_SENSITIVE
                            : "android.content.extra.IS_SENSITIVE", true);
                    c.getDescription().setExtras(hide);
                    a.getSystemService(ClipboardManager.class).setPrimaryClip(c);
                    if (Build.VERSION.SDK_INT < 33) a.toast("Key copied");
                })
                .setNeutralButton("Use another key", (d, w) -> ask("Use another key", "Device key", "", t -> {
                    String k = Link.normKey(t);
                    if (k == null) return "A key has 16 letters and numbers";
                    Devices.key(a, k);
                    refresh();
                    return null;
                }))
                .setNegativeButton("Close", null)
                .show();
    }

    // ---- sharing ---------------------------------------------------------------------------

    private void setSharing(boolean on) {
        if (!on) {
            Devices.sharing(a, false);
            ShareService.sync(a);
            drawMe();
            return;
        }
        if (Devices.canReadFiles(a)) {
            sharingAllowed();
            return;
        }
        drawMe(); // stays off until Android allows it
        if (Build.VERSION.SDK_INT < 30) {
            a.askReadStorage();
            return;
        }
        new MaterialAlertDialogBuilder(a)
                .setIcon(R.drawable.ic_folder)
                .setTitle("Allow access to all files?")
                .setMessage("To let your other devices open any file on this phone, turn on “Allow access to manage all "
                        + "files” on the next screen, then come back.")
                .setPositiveButton("Continue", (d, w) -> {
                    Devices.sharing(a, true); // takes effect on return, once allowed
                    try {
                        a.startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + a.getPackageName())));
                    } catch (Exception e) {
                        a.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    void sharingAllowed() {
        Devices.sharing(a, true);
        ShareService.sync(a);
        drawMe();
        PowerManager pm = a.getSystemService(PowerManager.class);
        if (pm != null && !pm.isIgnoringBatteryOptimizations(a.getPackageName())) {
            new MaterialAlertDialogBuilder(a)
                    .setIcon(R.drawable.ic_battery)
                    .setTitle("Keep sharing with the screen off?")
                    .setMessage("Android stops answering your other devices when this phone sleeps, unless Downloader "
                            + "Ultra may run in the background.")
                    .setPositiveButton("Allow", (d, w) -> a.requestBatteryExemption())
                    .setNegativeButton("Not now", null)
                    .show();
        }
    }

    // ---- browsing --------------------------------------------------------------------------

    private void load() {
        int t = ++turn;
        Link.Peer p = device;
        Entry cur = stack.isEmpty() ? null : stack.get(stack.size() - 1);
        entries = new ArrayList<>();
        adapter.notifyDataSetChanged();
        draw();
        busy(true);
        run(() -> {
            try {
                JSONObject o = cur == null ? Link.get(p, "/v1/roots") : Link.get(p, "/v1/list", "path", cur.path);
                JSONArray l = o.optJSONArray(cur == null ? "places" : "entries");
                List<Entry> got = new ArrayList<>();
                for (int i = 0; l != null && i < l.length(); i++) {
                    JSONObject x = l.getJSONObject(i);
                    Entry e = new Entry();
                    e.place = cur == null;
                    e.name = x.optString(e.place ? "name" : "n");
                    e.path = x.optString(e.place ? "path" : "p");
                    e.dir = e.place || x.optBoolean("d");
                    e.size = x.optLong("s");
                    e.time = x.optLong("m");
                    got.add(e);
                }
                if (cur != null) sort(got);
                ui(t, () -> {
                    busy(false);
                    entries = got;
                    adapter.notifyDataSetChanged();
                    if (cur != null && cur.scroll > 0) layout.scrollToPositionWithOffset(cur.scroll, 0);
                    else files.scrollToPosition(0);
                    if (got.isEmpty()) message("This folder is empty");
                });
            } catch (Exception e) {
                String m = e.getMessage() == null ? "Couldn't open this" : e.getMessage();
                ui(t, () -> {
                    busy(false);
                    message(m);
                });
            }
        });
    }

    private void message(String text) {
        empty.setText(text);
        empty.setVisibility(View.VISIBLE);
    }

    private void sort(List<Entry> l) {
        int how = Prefs.sp(a).getInt("deviceSort", 0);
        Collator c = Collator.getInstance();
        Comparator<Entry> byName = (x, y) -> {
            boolean hx = x.name.startsWith("."), hy = y.name.startsWith(".");
            return hx != hy ? (hx ? 1 : -1) : c.compare(x.name, y.name);
        };
        Comparator<Entry> by = how == 1 ? (x, y) -> Long.compare(y.time, x.time)
                : how == 2 ? ((Comparator<Entry>) (x, y) -> Long.compare(y.size, x.size)).thenComparing(byName) : byName;
        l.sort((x, y) -> x.dir != y.dir ? (x.dir ? -1 : 1) : by.compare(x, y));
    }

    private void pickSort() {
        new MaterialAlertDialogBuilder(a)
                .setTitle("Sort files by")
                .setSingleChoiceItems(SORTS, Prefs.sp(a).getInt("deviceSort", 0), (d, w) -> {
                    d.dismiss();
                    Prefs.sp(a).edit().putInt("deviceSort", w).apply();
                    sort(entries);
                    adapter.notifyDataSetChanged();
                    files.scrollToPosition(0);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void tap(Entry e) {
        if (!e.dir) {
            Option o = new Option(Link.url(device.ip, "/v1/file", "path", e.path, "m", String.valueOf(e.time)), e.name);
            o.name = e.name;
            o.size = e.size;
            o.badge = device.name;
            a.enqueueFromDevice(o);
            return;
        }
        if (!stack.isEmpty()) stack.get(stack.size() - 1).scroll = Math.max(0, layout.findFirstVisibleItemPosition());
        stack.add(e);
        load();
    }

    private void confirmZip() {
        if (device == null || stack.isEmpty()) return;
        Entry e = stack.get(stack.size() - 1);
        Link.Peer p = device;
        new MaterialAlertDialogBuilder(a)
                .setTitle("Download this folder?")
                .setMessage("Everything in “" + e.name + "” is saved as one zip file. A folder download can't be "
                        + "resumed: if it stops, it starts again from the beginning.")
                .setPositiveButton("Download", (d, w) -> {
                    Option o = new Option(Link.url(p.ip, "/v1/zip", "path", e.path), e.name + ".zip");
                    o.name = Http.safeName(e.name) + ".zip";
                    o.badge = p.name;
                    a.enqueueFromDevice(o);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private final class FileAdapter extends RecyclerView.Adapter<FileAdapter.Holder> {
        private final DateFormat date = DateFormat.getDateInstance(DateFormat.MEDIUM);

        final class Holder extends RecyclerView.ViewHolder {
            final ImageView icon = itemView.findViewById(R.id.icon);
            final TextView name = itemView.findViewById(R.id.name), detail = itemView.findViewById(R.id.detail);
            final View save = itemView.findViewById(R.id.save);

            Holder(View v) {
                super(v);
                View.OnClickListener go = x -> {
                    int i = getBindingAdapterPosition();
                    if (i >= 0 && i < entries.size()) tap(entries.get(i));
                };
                v.setOnClickListener(go);
                save.setOnClickListener(go);
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            return new Holder(LayoutInflater.from(a).inflate(R.layout.item_remote, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int i) {
            Entry e = entries.get(i);
            h.name.setText(e.name);
            String when = e.time > 0 ? date.format(new Date(e.time)) : "";
            h.detail.setText(e.place ? e.path : e.dir ? when : Fmt.size(e.size) + " · " + when);
            String mime = e.dir ? null : Opener.fromName(e.name);
            h.icon.setImageResource(e.dir ? R.drawable.ic_folder
                    : mime != null && mime.startsWith("video/") ? R.drawable.ic_video
                    : mime != null && mime.startsWith("audio/") ? R.drawable.ic_audio : R.drawable.ic_file);
            h.save.setVisibility(e.dir ? View.GONE : View.VISIBLE);
            h.save.setContentDescription("Download " + e.name);
        }

        @Override
        public int getItemCount() {
            return entries.size();
        }
    }
}

package bot.paradox.downloader;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;

import java.util.Locale;

/**
 * Takes a download handed over by another app, such as Firefox's "external download manager".
 *
 * <p>It has no screen of its own: the download is queued, a notification says it started (tapping it
 * opens the progress in the app) and the browser stays in front. Anything that needs a screen (a page
 * that lists servers, a link with no file type, missing permissions) goes to the main screen instead.
 */
public final class ExternalDownloadActivity extends Activity {
    private static final String HEADERS = "com.android.browser.headers";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent in = getIntent();
        Uri data = in == null ? null : in.getData();
        String url = data == null ? null : data.toString();
        if (url != null && isFile(in.getType()) && canWorkQuietly()) {
            Option o = new Option(url, null);
            Bundle headers = in.getBundleExtra(HEADERS);
            if (headers != null) {
                o.cookie = headers.getString("Cookie");
                o.referer = headers.getString("Referer");
            }
            String id = DownloadService.add(this, o, url);
            DownloadService.announce(this, id, shownName(url, data));
        } else if (data != null) {
            startActivity(new Intent(Intent.ACTION_VIEW, data).setClass(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        finish();
    }

    /** A real file type (not a web page and not "anything") means the browser is handing over a download. */
    private static boolean isFile(String type) {
        if (type == null) return false;
        String t = type.toLowerCase(Locale.ROOT);
        return !t.contains("html") && !t.equals("*/*");
    }

    private boolean canWorkQuietly() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null || !nm.areNotificationsEnabled()) return false;
        return Build.VERSION.SDK_INT >= 29
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private static String shownName(String url, Uri data) {
        String n = Http.nameFromUrl(url);
        if (n != null && !n.trim().isEmpty()) return n.trim();
        String host = data.getHost();
        return host == null ? "File" : host;
    }
}

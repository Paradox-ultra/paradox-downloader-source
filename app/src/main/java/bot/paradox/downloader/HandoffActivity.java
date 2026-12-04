package bot.paradox.downloader;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.URLUtil;
import android.widget.Toast;

/**
 * Receives downloads that a browser hands over (Firefox: Settings → Downloads → External
 * download manager) and starts them straight away, with no screen in between.
 *
 * <p>This is a separate activity on purpose: Firefox leaves out of its "Download file with"
 * list any activity that also opens ordinary web links, and {@link MainActivity} does that.
 */
public final class HandoffActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent i = getIntent();
        Uri data = i == null ? null : i.getData();
        String scheme = data == null ? null : data.getScheme();
        if (scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            String url = data.toString();
            Option o = new Option(url, URLUtil.guessFileName(url, null, i.getType()));
            DownloadService.add(this, o, url);
            Toast.makeText(this, "Downloading in Downloader Ultra", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "Downloader Ultra can't download this link", Toast.LENGTH_SHORT).show();
        }
        finish();
    }
}

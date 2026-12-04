package bot.paradox.downloader;

import android.app.Application;
import android.os.Build;

import java.io.FileInputStream;

public final class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        // Firefox's engine runs pages in its own processes, which also start this class.
        // Only the app's main process sets up the app.
        if (!isMainProcess()) return;
        CrashReport.install(this); // first, so a crash in anything below is recorded too
        // Keep up to 32 idle sockets so every download connection can be reused for its next piece
        // (the platform default of 5 would close most of them). Must be set before the first request.
        System.setProperty("http.maxConnections", "32");
        // The black-and-white brand theme is used on every Android version
        // (no wallpaper colours), so the app looks the same everywhere.
        Prefs.applyNightMode(this);
        DownloadService.createChannels(this);
    }

    private boolean isMainProcess() {
        String name = null;
        if (Build.VERSION.SDK_INT >= 28) {
            name = Application.getProcessName();
        } else {
            try (FileInputStream in = new FileInputStream("/proc/self/cmdline")) {
                byte[] b = new byte[256];
                int n = in.read(b);
                int end = 0;
                while (end < n && b[end] != 0) end++;
                name = new String(b, 0, end);
            } catch (Exception ignored) {
                // Assume the main process.
            }
        }
        return name == null || name.equals(getPackageName());
    }
}

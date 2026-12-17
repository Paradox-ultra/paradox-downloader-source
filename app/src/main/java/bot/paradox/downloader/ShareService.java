package bot.paradox.downloader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.List;

/** Keeps {@link LinkServer} running on the Tailscale address while sharing is switched on. */
public final class ShareService extends Service implements LinkServer.Host {
    private static final String CHANNEL = "sharing";
    private static final int NOTICE = 9;
    private static final String A_STOP = "stop";
    /** The address being shared on, or null. For the Devices tab. */
    static volatile String address;

    private HandlerThread thread;
    private Handler handler;
    private LinkServer server;
    private String bound, shown;
    private PowerManager.WakeLock wake;
    private int busy;
    private ConnectivityManager.NetworkCallback watcher;
    private volatile boolean stopped;

    /** Starts or stops the service to match the setting. */
    static void sync(Context c) {
        Intent i = new Intent(c, ShareService.class);
        if (Devices.sharing(c) && Devices.canReadFiles(c)) {
            try {
                c.startForegroundService(i);
            } catch (Exception ignored) {
                // Not allowed from the background; it starts when the app opens.
            }
        } else {
            c.stopService(i);
        }
    }

    /** Starts sharing again after a restart or an update. */
    public static final class Boot extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (Intent.ACTION_BOOT_COMPLETED.equals(a) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) sync(c);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Sharing with my devices", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Paradox:share");
        wake.setReferenceCounted(false);
        thread = new HandlerThread("share");
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        shown = "Waiting for Tailscale";
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTICE, notice(shown), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(NOTICE, notice(shown));
        } catch (Exception e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && A_STOP.equals(intent.getAction())) Devices.sharing(this, false);
        if (!Devices.sharing(this) || !Devices.canReadFiles(this)) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        watch();
        handler.removeCallbacks(check);
        handler.post(check);
        return START_STICKY;
    }

    /** Tailscale going on or off is a network change; the slow timer catches anything missed. */
    private void watch() {
        if (watcher != null) return;
        watcher = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                soon();
            }

            @Override
            public void onLost(Network n) {
                soon();
            }

            private void soon() {
                handler.removeCallbacks(check);
                handler.postDelayed(check, 1000);
            }
        };
        NetworkRequest vpn = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
        try {
            getSystemService(ConnectivityManager.class).registerNetworkCallback(vpn, watcher);
        } catch (Exception e) {
            watcher = null;
        }
    }

    private final Runnable check = new Runnable() {
        @Override
        public void run() {
            if (stopped) return;
            String ip = Link.ownAddress();
            if (server != null && (!server.running() || !bound.equals(ip))) {
                server.close();
                server = null;
            }
            if (server == null && ip != null) {
                try {
                    server = new LinkServer(ShareService.this, ip);
                    bound = ip;
                } catch (Exception e) {
                    server = null; // try again at the next check
                }
            }
            address = server == null ? null : bound;
            String text = address != null ? "Your devices can open this phone's files" : "Waiting for Tailscale";
            if (!text.equals(shown)) {
                shown = text;
                getSystemService(NotificationManager.class).notify(NOTICE, notice(text));
            }
            handler.postDelayed(this, 30000);
        }
    };

    private Notification notice(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 90, new Intent(this, MainActivity.class)
                        .setAction(MainActivity.ACTION_SHOW_DEVICES).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getForegroundService(this, 91, new Intent(this, ShareService.class).setAction(A_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_devices)
                .setContentTitle("Sharing with my devices")
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Stop sharing", stop).build())
                .build();
    }

    @Override
    public void onDestroy() {
        stopped = true;
        address = null;
        if (watcher != null) {
            try {
                getSystemService(ConnectivityManager.class).unregisterNetworkCallback(watcher);
            } catch (Exception ignored) {
                // Was never registered.
            }
        }
        handler.removeCallbacksAndMessages(null);
        handler.post(() -> {
            if (server != null) server.close();
            server = null;
            address = null;
        });
        thread.quitSafely();
        if (wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- for the server --------------------------------------------------------------------

    @Override
    public String id() {
        return Devices.id(this);
    }

    @Override
    public String name() {
        return Devices.name(this);
    }

    @Override
    public List<LinkServer.Place> places() {
        return Devices.places(this);
    }

    @Override
    public JSONArray peers() throws JSONException {
        return Devices.json(this);
    }

    @Override
    public void seen(String ip) {
        Devices.seen(getApplicationContext(), ip);
    }

    @Override
    public synchronized void busy(int change) {
        busy += change;
        if (stopped) return;
        // Held through a transfer, and a little longer so the next request finds the phone awake.
        wake.acquire(busy > 0 ? 6 * 60 * 60 * 1000L : 30000L);
    }
}

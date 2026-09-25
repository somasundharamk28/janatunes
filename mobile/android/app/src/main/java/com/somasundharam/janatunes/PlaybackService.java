package com.somasundharam.janatunes;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps JanaTunes running while music plays in the background, and shows the song on the lock screen
 * and in a notification with previous / play-pause / next buttons.
 *
 * The music itself plays in the page (YouTube's player). This service only mirrors what the page
 * reports through {@link NativeMediaPlugin} and sends button presses back to it.
 */
public class PlaybackService extends Service {

    /** What the page is playing. */
    static final class State {

        final String title;
        final String artist;
        final String artworkUrl;
        final boolean playing;
        final long positionMs;
        final long durationMs;

        State(String title, String artist, String artworkUrl, boolean playing, long positionMs, long durationMs) {
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.artworkUrl = artworkUrl == null ? "" : artworkUrl;
            this.playing = playing;
            this.positionMs = positionMs;
            this.durationMs = durationMs;
        }
    }

    private static final String CHANNEL_ID = "playback";
    private static final int NOTIFICATION_ID = 1;
    private static final String BUTTON_ACTION = "com.somasundharam.janatunes.button.";
    private static final long LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L;
    private static final Handler main = new Handler(Looper.getMainLooper());

    // only touched on the main thread
    private static PlaybackService running;
    private static State latest;

    private MediaSessionCompat session;
    private boolean inForeground;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private final ExecutorService artworkLoader = Executors.newSingleThreadExecutor();
    private String artworkUrl = "";
    private Bitmap artwork;

    /** Show this state on the lock screen and in the notification, starting the service if needed. */
    static void update(Context context, State state) {
        main.post(() -> {
            latest = state;
            if (running != null) {
                running.apply(state);
            } else {
                ContextCompat.startForegroundService(context, new Intent(context, PlaybackService.class));
            }
        });
    }

    static void stop(Context context) {
        main.post(() -> {
            latest = null;
            context.stopService(new Intent(context, PlaybackService.class));
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
        createChannel();

        // keep the CPU and Wi-Fi awake while music plays with the screen off
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JanaTunes:playback");
        wakeLock.setReferenceCounted(false);
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "JanaTunes:playback");
        wifiLock.setReferenceCounted(false);

        session = new MediaSessionCompat(this, "JanaTunes");
        session.setCallback(
            new MediaSessionCompat.Callback() {
                @Override
                public void onPlay() {
                    NativeMediaPlugin.sendAction("play", 0);
                }

                @Override
                public void onPause() {
                    NativeMediaPlugin.sendAction("pause", 0);
                }

                @Override
                public void onSkipToNext() {
                    NativeMediaPlugin.sendAction("next", 0);
                }

                @Override
                public void onSkipToPrevious() {
                    NativeMediaPlugin.sendAction("previous", 0);
                }

                @Override
                public void onSeekTo(long positionMs) {
                    NativeMediaPlugin.sendAction("seek", positionMs);
                }
            }
        );
        Intent openApp = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        session.setSessionActivity(
            PendingIntent.getActivity(this, 0, openApp, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
        );
        session.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action != null && action.startsWith(BUTTON_ACTION)) {
            String button = action.substring(BUTTON_ACTION.length());
            if (button.equals("toggle")) {
                button = latest != null && latest.playing ? "pause" : "play";
            }
            NativeMediaPlugin.sendAction(button, 0);
        }

        if (latest != null) {
            apply(latest);
        } else if (!inForeground) {
            // started just as playback stopped: Android still requires a foreground notification first
            startInForeground(buildNotification(new State("JanaTunes", "", "", false, 0, 0)));
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void apply(State state) {
        if (!state.artworkUrl.equals(artworkUrl)) {
            loadArtwork(state.artworkUrl);
        }

        MediaMetadataCompat.Builder metadata = new MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, state.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, state.artist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, state.durationMs);
        if (artwork != null) {
            metadata.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork);
        }
        session.setMetadata(metadata.build());
        session.setPlaybackState(
            new PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY |
                    PlaybackStateCompat.ACTION_PAUSE |
                    PlaybackStateCompat.ACTION_PLAY_PAUSE |
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS |
                    PlaybackStateCompat.ACTION_SEEK_TO
                )
                .setState(
                    state.playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                    state.positionMs,
                    state.playing ? 1f : 0f,
                    SystemClock.elapsedRealtime()
                )
                .build()
        );

        Notification notification = buildNotification(state);
        if (inForeground) {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION_ID, notification);
        } else {
            startInForeground(notification);
        }

        if (state.playing) {
            wakeLock.acquire(LOCK_TIMEOUT_MS);
            wifiLock.acquire();
        } else {
            releaseLocks();
        }
    }

    private void startInForeground(Notification notification) {
        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK : 0;
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type);
        inForeground = true;
    }

    private Notification buildNotification(State state) {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_music)
            .setContentTitle(state.title)
            .setContentText(state.artist)
            .setLargeIcon(artwork)
            .setContentIntent(session.getController().getSessionActivity())
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .addAction(R.drawable.ic_notif_previous, "Previous", buttonIntent("previous"))
            .addAction(
                state.playing ? R.drawable.ic_notif_pause : R.drawable.ic_notif_play,
                state.playing ? "Pause" : "Play",
                buttonIntent("toggle")
            )
            .addAction(R.drawable.ic_notif_next, "Next", buttonIntent("next"))
            .setStyle(
                new androidx.media.app.NotificationCompat.MediaStyle()
                    .setMediaSession(session.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build();
    }

    private PendingIntent buttonIntent(String button) {
        Intent intent = new Intent(this, PlaybackService.class).setAction(BUTTON_ACTION + button);
        return PendingIntent.getService(this, button.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Covers load in the background; the notification updates once the picture arrives. */
    private void loadArtwork(String url) {
        artworkUrl = url;
        artwork = null;
        if (url.isEmpty()) {
            return;
        }
        artworkLoader.execute(() -> {
            Bitmap bitmap = null;
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(10_000);
                try (InputStream in = connection.getInputStream()) {
                    bitmap = BitmapFactory.decodeStream(in);
                } finally {
                    connection.disconnect();
                }
            } catch (Exception ignored) {
                // no cover is fine: the notification just shows without it
            }
            Bitmap loaded = bitmap;
            main.post(() -> {
                if (loaded != null && url.equals(artworkUrl) && running == this) {
                    artwork = loaded;
                    if (latest != null) {
                        apply(latest);
                    }
                }
            });
        });
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Now playing", NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private void releaseLocks() {
        if (wakeLock.isHeld()) {
            wakeLock.release();
        }
        if (wifiLock.isHeld()) {
            wifiLock.release();
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // swiped away from recent apps: the page and its music are gone
        latest = null;
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (running == this) {
            running = null;
        }
        releaseLocks();
        session.setActive(false);
        session.release();
        artworkLoader.shutdownNow();
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

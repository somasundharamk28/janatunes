package com.somasundharam.janatunes;

import android.app.PendingIntent;
import android.content.Intent;
import androidx.annotation.Nullable;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

/**
 * Keeps JanaTunes playing in the background and shows the song, cover and previous / play-pause /
 * next on the lock screen, in the notification and to headphone buttons. Media3 manages the
 * foreground notification from the state of {@link AudioEngine}'s player.
 */
public class PlaybackService extends MediaSessionService {

    private MediaSession session;

    @Override
    public void onCreate() {
        super.onCreate();
        DefaultMediaNotificationProvider notifications = new DefaultMediaNotificationProvider.Builder(this).build();
        notifications.setSmallIcon(R.drawable.ic_stat_music);
        setMediaNotificationProvider(notifications);

        Intent openApp = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        session = new MediaSession.Builder(this, AudioEngine.get(this).sessionPlayer)
            .setSessionActivity(
                PendingIntent.getActivity(this, 0, openApp, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)
            )
            .build();
        addSession(session);
    }

    @Nullable
    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        // swiped away from recent apps: the page and its queue are gone, so stop
        AudioEngine.get(this).stop();
        pauseAllPlayersAndStopSelf();
    }

    @Override
    public void onDestroy() {
        // the player belongs to AudioEngine and outlives this service; only the session ends here
        session.release();
        super.onDestroy();
    }
}

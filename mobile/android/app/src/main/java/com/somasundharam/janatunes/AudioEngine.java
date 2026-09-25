package com.somasundharam.janatunes;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingSimpleBasePlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.dash.manifest.DashManifest;
import androidx.media3.exoplayer.dash.manifest.DashManifestParser;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;

/**
 * Plays songs natively as audio only: from a download when there is one, otherwise streamed from
 * YouTube. The page (public/app.js) owns the queue and decides what plays; this reports state changes
 * and lock-screen previous/next presses back to it. Use on the main thread only.
 */
final class AudioEngine {

    interface Listener {
        void onState(int state, long positionMs, long durationMs);

        void onError(String videoId, String message);

        void onAction(String action);
    }

    // The page's player states (the same numbers YouTube's web player uses)
    static final int UNSTARTED = -1;
    static final int ENDED = 0;
    static final int PLAYING = 1;
    static final int PAUSED = 2;
    static final int BUFFERING = 3;

    private static AudioEngine instance;

    static AudioEngine get(Context context) {
        if (instance == null) {
            instance = new AudioEngine(context.getApplicationContext());
        }
        return instance;
    }

    /** What the lock screen and notification control. */
    final Player sessionPlayer;

    private final Context context;
    private final ExoPlayer exo;
    private final DataSource.Factory youtube;
    private final ExecutorService lookups = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;
    private String currentId;
    private MediaMetadata currentMetadata;
    private int token; // bumped per song, so late stream lookups for an earlier song are ignored
    private boolean retried;

    private AudioEngine(Context context) {
        this.context = context;
        exo = new ExoPlayer.Builder(context)
            .setAudioAttributes(
                new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true // pause for calls and other apps' audio
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_NETWORK) // keep CPU and Wi-Fi awake while playing with the screen off
            .build();
        youtube = new OkHttpDataSource.Factory(YouTubeAudio.http);
        sessionPlayer = new PageQueuePlayer(exo);

        exo.addListener(
            new Player.Listener() {
                @Override
                public void onEvents(Player player, Player.Events events) {
                    if (
                        events.containsAny(
                            Player.EVENT_PLAYBACK_STATE_CHANGED,
                            Player.EVENT_PLAY_WHEN_READY_CHANGED,
                            Player.EVENT_IS_PLAYING_CHANGED,
                            Player.EVENT_POSITION_DISCONTINUITY
                        )
                    ) {
                        report();
                    }
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    String videoId = currentId;
                    if (videoId == null) {
                        return;
                    }
                    if (!retried && Downloads.audioFile(context, videoId) == null) {
                        // the stream URL may have expired: look it up once more and continue where it stopped
                        retried = true;
                        YouTubeAudio.forget(videoId);
                        stream(videoId, currentMetadata, exo.getCurrentPosition());
                    } else if (listener != null) {
                        listener.onError(videoId, error.getMessage());
                    }
                }
            }
        );
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    int state() {
        switch (exo.getPlaybackState()) {
            case Player.STATE_ENDED:
                return ENDED;
            case Player.STATE_READY:
                return exo.getPlayWhenReady() ? PLAYING : PAUSED;
            case Player.STATE_BUFFERING:
                return exo.getPlayWhenReady() ? BUFFERING : PAUSED;
            default: // idle: either nothing loaded yet, or still looking up the stream
                return currentId == null ? UNSTARTED : BUFFERING;
        }
    }

    long positionMs() {
        return exo.getCurrentPosition();
    }

    long durationMs() {
        long duration = exo.getDuration();
        return duration == C.TIME_UNSET ? 0 : duration;
    }

    void play(String videoId, String title, String artist, String artworkUrl) {
        token++;
        currentId = videoId;
        retried = false;
        File cover = Downloads.coverFile(context, videoId);
        Uri artwork = cover != null ? Uri.fromFile(cover) : (artworkUrl == null || artworkUrl.isEmpty() ? null : Uri.parse(artworkUrl));
        currentMetadata = new MediaMetadata.Builder().setTitle(title).setArtist(artist).setArtworkUri(artwork).build();
        exo.stop();
        report();
        startService();

        File audio = Downloads.audioFile(context, videoId);
        if (audio != null) {
            MediaItem item = new MediaItem.Builder()
                .setMediaId(videoId)
                .setUri(Uri.fromFile(audio))
                .setMediaMetadata(currentMetadata)
                .build();
            start(new ProgressiveMediaSource.Factory(new DefaultDataSource.Factory(context)).createMediaSource(item), 0);
        } else {
            stream(videoId, currentMetadata, 0);
        }
    }

    private void stream(String videoId, MediaMetadata metadata, long startMs) {
        int mine = token;
        lookups.execute(() -> {
            try {
                MediaSource source = streamingSource(videoId, metadata, YouTubeAudio.resolve(videoId));
                main.post(() -> {
                    if (mine == token) {
                        start(source, startMs);
                    }
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (mine == token && listener != null) {
                        listener.onError(videoId, String.valueOf(e.getMessage()));
                    }
                });
            }
        });
    }

    private MediaSource streamingSource(String videoId, MediaMetadata metadata, YouTubeAudio.Resolved resolved) throws Exception {
        AudioStream stream = resolved.stream;
        MediaItem.Builder item = new MediaItem.Builder().setMediaId(videoId).setMediaMetadata(metadata).setUri(stream.getContent());
        if (stream.getDeliveryMethod() == DeliveryMethod.PROGRESSIVE_HTTP && stream.getItagItem() != null) {
            // As NewPipe does: describe the file as a one-file DASH stream, so the player fetches it in
            // small ranges, which YouTube serves reliably
            String manifest = YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(
                stream.getContent(),
                stream.getItagItem(),
                resolved.durationSeconds
            );
            DashManifest dash = new DashManifestParser()
                .parse(Uri.parse(stream.getContent()), new ByteArrayInputStream(manifest.getBytes(StandardCharsets.UTF_8)));
            return new DashMediaSource.Factory(youtube).createMediaSource(dash, item.setMimeType(MimeTypes.APPLICATION_MPD).build());
        }
        return new ProgressiveMediaSource.Factory(youtube).createMediaSource(item.build());
    }

    private void start(MediaSource source, long startMs) {
        exo.setMediaSource(source, startMs);
        exo.prepare();
        exo.play();
    }

    void pause() {
        exo.pause();
    }

    void resume() {
        if (exo.getPlaybackState() == Player.STATE_IDLE && exo.getMediaItemCount() > 0) {
            exo.prepare();
        }
        exo.play();
    }

    void seekTo(long positionMs) {
        exo.seekTo(positionMs);
    }

    void stop() {
        token++;
        currentId = null;
        exo.stop();
        exo.clearMediaItems();
    }

    /** Look up the next song's stream early, so it starts without a pause. */
    void prefetch(String videoId) {
        if (Downloads.audioFile(context, videoId) != null) {
            return;
        }
        lookups.execute(() -> {
            try {
                YouTubeAudio.resolve(videoId);
            } catch (Exception ignored) {
                // it'll be looked up again when it plays
            }
        });
    }

    private void report() {
        if (listener != null) {
            listener.onState(state(), positionMs(), durationMs());
        }
    }

    private void startService() {
        try {
            context.startService(new Intent(context, PlaybackService.class));
        } catch (IllegalStateException ignored) {
            // app is in the background and the service stopped: it starts again with the next play from the app
        }
    }

    /**
     * The player behind the lock screen and notification. The page owns the queue, so previous / next
     * are always offered and go to the page instead of the player.
     */
    private final class PageQueuePlayer extends ForwardingSimpleBasePlayer {

        PageQueuePlayer(Player player) {
            super(player);
        }

        @Override
        protected State getState() {
            State state = super.getState();
            return state
                .buildUpon()
                .setAvailableCommands(
                    state.availableCommands
                        .buildUpon()
                        .addAll(
                            Player.COMMAND_SEEK_TO_NEXT,
                            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                            Player.COMMAND_SEEK_TO_PREVIOUS,
                            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
                        )
                        .build()
                )
                .build();
        }

        @Override
        protected ListenableFuture<?> handleSeek(int mediaItemIndex, long positionMs, int seekCommand) {
            switch (seekCommand) {
                case Player.COMMAND_SEEK_TO_NEXT:
                case Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM:
                    sendAction("next");
                    return Futures.immediateVoidFuture();
                case Player.COMMAND_SEEK_TO_PREVIOUS:
                case Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM:
                    sendAction("previous");
                    return Futures.immediateVoidFuture();
                default:
                    return super.handleSeek(mediaItemIndex, positionMs, seekCommand);
            }
        }

        private void sendAction(String action) {
            if (listener != null) {
                listener.onAction(action);
            }
        }
    }
}

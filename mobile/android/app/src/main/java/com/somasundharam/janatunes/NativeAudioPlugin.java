package com.somasundharam.janatunes;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * The page's (public/app.js) connection to native playback and downloads.
 *
 * Methods: play, pause, resume, seekTo, stop, getPosition, prefetch, download, deleteDownload,
 * listDownloads. Events: "state", "error", "mediaAction" (lock-screen previous/next) and "download".
 */
@CapacitorPlugin(name = "NativeAudio")
public class NativeAudioPlugin extends Plugin implements AudioEngine.Listener, Downloads.Listener {

    private AudioEngine engine;

    @Override
    public void load() {
        engine = AudioEngine.get(getContext());
        engine.setListener(this);
    }

    private void onMain(Runnable action) {
        getBridge().executeOnMainThread(action); // the player may only be used on the main thread
    }

    @PluginMethod
    public void play(PluginCall call) {
        String videoId = call.getString("videoId");
        if (videoId == null || videoId.isEmpty()) {
            call.reject("videoId is required");
            return;
        }
        String title = call.getString("title", "");
        String artist = call.getString("artist", "");
        String artwork = call.getString("artwork", "");
        onMain(() -> engine.play(videoId, title, artist, artwork));
        call.resolve();
    }

    @PluginMethod
    public void pause(PluginCall call) {
        onMain(engine::pause);
        call.resolve();
    }

    @PluginMethod
    public void resume(PluginCall call) {
        onMain(engine::resume);
        call.resolve();
    }

    @PluginMethod
    public void seekTo(PluginCall call) {
        long positionMs = Math.round(call.getDouble("seconds", 0.0) * 1000);
        onMain(() -> engine.seekTo(positionMs));
        call.resolve();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        onMain(engine::stop);
        call.resolve();
    }

    @PluginMethod
    public void getPosition(PluginCall call) {
        onMain(() -> call.resolve(stateObject(engine.state(), engine.positionMs(), engine.durationMs())));
    }

    @PluginMethod
    public void prefetch(PluginCall call) {
        String videoId = call.getString("videoId");
        if (videoId != null && !videoId.isEmpty()) {
            engine.prefetch(videoId);
        }
        call.resolve();
    }

    @PluginMethod
    public void download(PluginCall call) {
        JSObject track = call.getObject("track");
        if (track == null || track.optString("videoId").isEmpty()) {
            call.reject("track with a videoId is required");
            return;
        }
        Downloads.download(getContext(), track, this);
        call.resolve();
    }

    @PluginMethod
    public void deleteDownload(PluginCall call) {
        String videoId = call.getString("videoId");
        if (videoId == null || videoId.isEmpty()) {
            call.reject("videoId is required");
            return;
        }
        try {
            Downloads.delete(getContext(), videoId);
            call.resolve();
        } catch (Exception e) {
            call.reject("Could not remove the download", e);
        }
    }

    @PluginMethod
    public void listDownloads(PluginCall call) {
        JSObject result = new JSObject();
        result.put("items", Downloads.list(getContext()));
        result.put("bytes", Downloads.totalBytes(getContext()));
        call.resolve(result);
    }

    private static JSObject stateObject(int state, long positionMs, long durationMs) {
        JSObject data = new JSObject();
        data.put("state", state);
        data.put("position", positionMs / 1000.0);
        data.put("duration", durationMs / 1000.0);
        return data;
    }

    @Override
    public void onState(int state, long positionMs, long durationMs) {
        notifyListeners("state", stateObject(state, positionMs, durationMs));
    }

    @Override
    public void onError(String videoId, String message) {
        JSObject data = new JSObject();
        data.put("videoId", videoId);
        data.put("message", message);
        notifyListeners("error", data);
    }

    @Override
    public void onAction(String action) {
        JSObject data = new JSObject();
        data.put("action", action);
        notifyListeners("mediaAction", data);
    }

    @Override
    public void onDownload(String videoId, String status, double progress) {
        JSObject data = new JSObject();
        data.put("videoId", videoId);
        data.put("status", status);
        data.put("progress", progress);
        notifyListeners("download", data);
    }
}

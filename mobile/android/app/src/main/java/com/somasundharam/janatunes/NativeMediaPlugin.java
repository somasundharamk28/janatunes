package com.somasundharam.janatunes;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Connects the page's player (public/app.js) with Android's media controls in {@link PlaybackService}:
 * the page reports what's playing, and lock-screen / notification / headphone buttons come back to the
 * page as "mediaAction" events.
 */
@CapacitorPlugin(name = "NativeMedia")
public class NativeMediaPlugin extends Plugin {

    private static NativeMediaPlugin instance;

    @Override
    public void load() {
        instance = this;
    }

    @PluginMethod
    public void update(PluginCall call) {
        PlaybackService.update(
            getContext(),
            new PlaybackService.State(
                call.getString("title", ""),
                call.getString("artist", ""),
                call.getString("artwork", ""),
                Boolean.TRUE.equals(call.getBoolean("playing", false)),
                Math.round(call.getDouble("position", 0.0) * 1000),
                Math.round(call.getDouble("duration", 0.0) * 1000)
            )
        );
        call.resolve();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        PlaybackService.stop(getContext());
        call.resolve();
    }

    /** A media button was pressed: "play", "pause", "next", "previous" or "seek" (with a position). */
    static void sendAction(String action, long positionMs) {
        NativeMediaPlugin plugin = instance;
        if (plugin == null) {
            return;
        }
        JSObject data = new JSObject();
        data.put("action", action);
        data.put("position", positionMs / 1000.0);
        plugin.notifyListeners("mediaAction", data);
    }
}

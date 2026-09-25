package com.somasundharam.janatunes;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Songs saved on the phone for offline listening, in the app's private storage:
 * downloads/&lt;videoId&gt;.audio (m4a or webm), &lt;videoId&gt;.jpg (cover) and index.json (song details
 * and lyrics, as the page sent them).
 */
final class Downloads {

    interface Listener {
        /** status: "queued", "progress", "done" or "failed" */
        void onDownload(String videoId, String status, double progress);
    }

    /** YouTube serves large files reliably in ranges; fetch 1 MB at a time. */
    private static final long CHUNK_BYTES = 1024 * 1024;
    private static final int ATTEMPTS_PER_CHUNK = 3;

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(); // one at a time
    private static final Set<String> pending = ConcurrentHashMap.newKeySet();

    private Downloads() {}

    private static File dir(Context context) {
        File dir = new File(context.getFilesDir(), "downloads");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    /** videoIds are [A-Za-z0-9_-]; anything else is dropped so it can't escape the folder */
    private static String name(String videoId) {
        return videoId.replaceAll("[^A-Za-z0-9_-]", "");
    }

    static File audioFile(Context context, String videoId) {
        File file = new File(dir(context), name(videoId) + ".audio");
        return file.isFile() ? file : null;
    }

    static File coverFile(Context context, String videoId) {
        File file = new File(dir(context), name(videoId) + ".jpg");
        return file.isFile() ? file : null;
    }

    static synchronized JSONArray list(Context context) {
        File index = new File(dir(context), "index.json");
        if (!index.isFile()) {
            return new JSONArray();
        }
        try {
            JSONArray saved = new JSONArray(new String(Files.readAllBytes(index.toPath()), StandardCharsets.UTF_8));
            JSONArray present = new JSONArray(); // skip entries whose file went missing
            for (int i = 0; i < saved.length(); i++) {
                JSONObject entry = saved.getJSONObject(i);
                File cover = coverFile(context, entry.optString("videoId"));
                if (audioFile(context, entry.optString("videoId")) != null) {
                    entry.put("coverPath", cover == null ? JSONObject.NULL : cover.getAbsolutePath());
                    present.put(entry);
                }
            }
            return present;
        } catch (IOException | JSONException e) {
            return new JSONArray();
        }
    }

    private static synchronized void writeIndex(Context context, JSONArray entries) throws IOException {
        File tmp = new File(dir(context), "index.json.tmp");
        Files.write(tmp.toPath(), entries.toString().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(new File(dir(context), "index.json"))) {
            throw new IOException("Could not save the downloads list");
        }
    }

    private static synchronized void saveEntry(Context context, JSONObject entry) throws IOException, JSONException {
        JSONArray kept = new JSONArray();
        kept.put(entry); // newest first
        JSONArray all = list(context);
        for (int i = 0; i < all.length(); i++) {
            if (!all.getJSONObject(i).optString("videoId").equals(entry.optString("videoId"))) {
                kept.put(all.getJSONObject(i));
            }
        }
        writeIndex(context, kept);
    }

    static synchronized void delete(Context context, String videoId) throws IOException, JSONException {
        File audio = audioFile(context, videoId);
        File cover = coverFile(context, videoId);
        if (audio != null) {
            //noinspection ResultOfMethodCallIgnored
            audio.delete();
        }
        if (cover != null) {
            //noinspection ResultOfMethodCallIgnored
            cover.delete();
        }
        JSONArray kept = new JSONArray();
        JSONArray all = list(context);
        for (int i = 0; i < all.length(); i++) {
            if (!all.getJSONObject(i).optString("videoId").equals(videoId)) {
                kept.put(all.getJSONObject(i));
            }
        }
        writeIndex(context, kept);
    }

    static long totalBytes(Context context) {
        long total = 0;
        File[] files = dir(context).listFiles();
        if (files != null) {
            for (File file : files) {
                total += file.length();
            }
        }
        return total;
    }

    /** Queue a song for download. track: the page's song object, plus its lyrics if it has any. */
    static void download(Context context, JSONObject track, Listener listener) {
        String videoId = track.optString("videoId");
        if (videoId.isEmpty() || audioFile(context, videoId) != null || !pending.add(videoId)) {
            return;
        }
        listener.onDownload(videoId, "queued", 0);
        worker.execute(() -> {
            File part = new File(dir(context), name(videoId) + ".part");
            try {
                YouTubeAudio.Resolved resolved = YouTubeAudio.resolve(videoId);
                long total = resolved.stream.getItagItem() != null ? resolved.stream.getItagItem().getContentLength() : -1;
                fetch(resolved.stream.getContent(), total, part, (done) ->
                    listener.onDownload(videoId, "progress", total > 0 ? (double) done / total : 0)
                );
                if (!part.renameTo(new File(dir(context), name(videoId) + ".audio"))) {
                    throw new IOException("Could not save the song");
                }
                saveCover(context, videoId, track.optString("thumbnail"));
                JSONObject entry = new JSONObject(track.toString());
                entry.put("savedAt", System.currentTimeMillis());
                saveEntry(context, entry);
                listener.onDownload(videoId, "done", 1);
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                part.delete();
                YouTubeAudio.forget(videoId);
                listener.onDownload(videoId, "failed", 0);
            } finally {
                pending.remove(videoId);
            }
        });
    }

    private interface Progress {
        void onBytes(long done);
    }

    private static void fetch(String url, long total, File target, Progress progress) throws IOException {
        try (OutputStream out = new FileOutputStream(target)) {
            long done = 0;
            while (total <= 0 || done < total) {
                long end = total > 0 ? Math.min(done + CHUNK_BYTES, total) - 1 : done + CHUNK_BYTES - 1;
                byte[] bytes = null;
                int code = 0;
                for (int attempt = 1; bytes == null; attempt++) {
                    okhttp3.Request request = new okhttp3.Request.Builder()
                        .url(url)
                        .header("Range", "bytes=" + done + "-" + end)
                        .build();
                    try (okhttp3.Response response = YouTubeAudio.http.newCall(request).execute()) {
                        code = response.code();
                        ResponseBody body = response.body();
                        if (code == 416) {
                            bytes = new byte[0]; // past the end of a file of unknown size
                        } else if (response.isSuccessful() && body != null) {
                            bytes = body.bytes();
                        } else if (attempt >= ATTEMPTS_PER_CHUNK) {
                            throw new IOException("HTTP " + code);
                        }
                    } catch (IOException e) {
                        if (attempt >= ATTEMPTS_PER_CHUNK) {
                            throw e;
                        }
                    }
                }
                out.write(bytes);
                done += bytes.length;
                progress.onBytes(done);
                // 200 means the server sent the whole file at once; a short or empty reply is the end
                if (code == 200 || bytes.length == 0 || (total <= 0 && bytes.length < CHUNK_BYTES)) {
                    break;
                }
            }
        }
    }

    private static void saveCover(Context context, String videoId, String url) {
        if (url == null || url.isEmpty()) {
            return;
        }
        okhttp3.Request request = new okhttp3.Request.Builder().url(url).build();
        try (okhttp3.Response response = YouTubeAudio.http.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (response.isSuccessful() && body != null) {
                try (InputStream in = body.byteStream(); OutputStream out = new FileOutputStream(new File(dir(context), name(videoId) + ".jpg"))) {
                    byte[] buffer = new byte[16 * 1024];
                    for (int n; (n = in.read(buffer)) > 0; ) {
                        out.write(buffer, 0, n);
                    }
                }
            }
        } catch (IOException ignored) {
            // no cover is fine: the song still plays
        }
    }
}

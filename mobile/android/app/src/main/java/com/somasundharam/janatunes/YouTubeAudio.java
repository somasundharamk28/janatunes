package com.somasundharam.janatunes;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.localization.ContentCountry;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.StreamInfo;

/**
 * Finds a song's audio-only stream on the phone itself with NewPipeExtractor (as the NewPipe app
 * does), and provides the HTTP client that fetches it.
 */
final class YouTubeAudio {

    /** The desktop user agent NewPipe sends; YouTube's servers expect a browser-like client. */
    static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0";

    /** Stream URLs stop working after about 6 hours; look them up again well before that. */
    private static final long URL_LIFETIME_MS = 3 * 60 * 60 * 1000L;

    private static final AtomicInteger requestNumber = new AtomicInteger();

    static final OkHttpClient http = new OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(YouTubeAudio::asYouTubeAppRequest)
        .build();

    static final class Resolved {

        final AudioStream stream;
        final long durationSeconds;
        final long resolvedAt;

        Resolved(AudioStream stream, long durationSeconds) {
            this.stream = stream;
            this.durationSeconds = durationSeconds;
            this.resolvedAt = System.currentTimeMillis();
        }
    }

    private static boolean initialized;

    private static final Map<String, Resolved> cache = new LinkedHashMap<String, Resolved>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Resolved> eldest) {
            return size() > 40;
        }
    };

    private YouTubeAudio() {}

    /**
     * YouTube's streaming servers expect requests the way its own apps make them (see NewPipe's
     * YoutubeHttpDataSource): a POST with a two-byte body and a request counter ("rn").
     */
    private static Response asYouTubeAppRequest(Interceptor.Chain chain) throws IOException {
        Request request = chain.request();
        if (!request.url().encodedPath().startsWith("/videoplayback")) {
            return chain.proceed(request);
        }
        HttpUrl url = request.url();
        if (url.queryParameter("rn") == null) {
            url = url.newBuilder().addQueryParameter("rn", String.valueOf(requestNumber.incrementAndGet())).build();
        }
        return chain.proceed(
            request.newBuilder().url(url).header("User-Agent", USER_AGENT).post(RequestBody.create(new byte[] { 0x78, 0 })).build()
        );
    }

    private static synchronized void init() {
        if (!initialized) {
            NewPipe.init(new OkHttpDownloader(), new Localization("en", "IN"), new ContentCountry("IN"));
            initialized = true;
        }
    }

    /** The audio stream to play or download for a song. Does network work: never call on the main thread. */
    static Resolved resolve(String videoId) throws IOException, ExtractionException {
        synchronized (cache) {
            Resolved cached = cache.get(videoId);
            if (cached != null && System.currentTimeMillis() - cached.resolvedAt < URL_LIFETIME_MS) {
                return cached;
            }
        }
        init();
        StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=" + videoId);
        AudioStream stream = pickAudio(info.getAudioStreams());
        if (stream == null) {
            throw new ExtractionException("No audio stream for " + videoId);
        }
        Resolved resolved = new Resolved(stream, info.getDuration());
        synchronized (cache) {
            cache.put(videoId, resolved);
        }
        return resolved;
    }

    /** Drop a looked-up stream, e.g. after its URL stopped working. */
    static void forget(String videoId) {
        synchronized (cache) {
            cache.remove(videoId);
        }
    }

    /**
     * Prefers a plain file (not a live/segmented stream) in m4a (AAC) at up to ~160 kbps: about
     * 1 MB per minute, and it plays everywhere.
     */
    private static AudioStream pickAudio(List<AudioStream> streams) {
        AudioStream best = null;
        int bestScore = Integer.MIN_VALUE;
        for (AudioStream stream : streams) {
            AudioTrackType track = stream.getAudioTrackType();
            if (!stream.isUrl() || (track != null && track != AudioTrackType.ORIGINAL)) {
                continue; // skip dubbed and audio-description tracks
            }
            int score = 0;
            if (stream.getDeliveryMethod() == DeliveryMethod.PROGRESSIVE_HTTP && stream.getItagItem() != null) {
                score += 1000;
            }
            if (stream.getFormat() == MediaFormat.M4A) {
                score += 500;
            }
            int kbps = stream.getAverageBitrate();
            if (kbps > 0 && kbps <= 160) {
                score += kbps;
            }
            if (score > bestScore) {
                best = stream;
                bestScore = score;
            }
        }
        return best;
    }
}

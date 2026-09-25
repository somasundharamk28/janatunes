package com.somasundharam.janatunes;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;

/** The HTTP layer NewPipeExtractor uses to talk to YouTube (modelled on the NewPipe app's DownloaderImpl). */
final class OkHttpDownloader extends Downloader {

    @Override
    public Response execute(Request request) throws IOException, ReCaptchaException {
        byte[] data = request.dataToSend();
        okhttp3.Request.Builder builder = new okhttp3.Request.Builder()
            .method(request.httpMethod(), data == null ? null : RequestBody.create(data))
            .url(request.url())
            .header("User-Agent", YouTubeAudio.USER_AGENT);
        for (Map.Entry<String, List<String>> header : request.headers().entrySet()) {
            builder.removeHeader(header.getKey());
            for (String value : header.getValue()) {
                builder.addHeader(header.getKey(), value);
            }
        }

        try (okhttp3.Response response = YouTubeAudio.http.newCall(builder.build()).execute()) {
            if (response.code() == 429) {
                throw new ReCaptchaException("reCaptcha Challenge requested", request.url());
            }
            ResponseBody body = response.body();
            return new Response(
                response.code(),
                response.message(),
                response.headers().toMultimap(),
                body == null ? null : body.string(),
                response.request().url().toString()
            );
        }
    }
}

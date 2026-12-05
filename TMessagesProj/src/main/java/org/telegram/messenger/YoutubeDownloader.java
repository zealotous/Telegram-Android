package org.telegram.messenger;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Login-less YouTube downloader modelled after the way yt-dlp resolves a video: ask the
 * InnerTube player endpoint with several clients, fall back to the watch page, prefer a
 * progressive stream and otherwise mux the best video-only and audio-only streams locally.
 */
public final class YoutubeDownloader {

    private static final String TAG = "YoutubeDownloader";
    private static final Pattern URL_PATTERN = Pattern.compile(
            "(?i)(?:youtube\\.com/(?:watch\\?[^\\s]*v=|shorts/|embed/|live/|v/)|youtu\\.be/)([A-Za-z0-9_-]{11})"
    );
    private static final String CACHE_DIR = "youtube";
    private static final String PLAYER_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8";
    private static final String ANDROID_KEY = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w";
    private static final String IOS_KEY = "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc";
    private static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    public interface Callback {
        void onResolved(int count);

        void onError(String message);
    }

    public interface PosterCallback {
        void onPoster(Bitmap bitmap);
    }

    private static final class ClientConfig {
        final String name;
        final JSONObject client;
        final String key;
        final String userAgent;

        ClientConfig(String name, JSONObject client, String key, String userAgent) {
            this.name = name;
            this.client = client;
            this.key = key;
            this.userAgent = userAgent;
        }
    }

    private static final class StreamInfo {
        String url;
        String userAgent;
        int height;
        long size;
        String mimeType;
        boolean audio;
    }

    private static final class PlayerInfo {
        StreamInfo progressive;
        StreamInfo video;
        StreamInfo audio;
        String title;
        String author;
        int durationSeconds;
        String thumbnailUrl;
        String failureReason;
    }

    private YoutubeDownloader() {
    }

    public static boolean isYoutubeUrl(String url) {
        return url != null && URL_PATTERN.matcher(url).find();
    }

    public static boolean isBlockedError(String message) {
        if (message == null) {
            return false;
        }
        final String lower = message.toLowerCase(Locale.US);
        return lower.contains("sign in") || lower.contains("login_required") || lower.contains("bot")
                || lower.contains("http 403") || lower.contains("no downloadable stream")
                || lower.contains("streaming data") || lower.contains("unavailable")
                || lower.contains("precondition") || lower.contains("playability");
    }

    public static String getVideoId(String url) {
        if (url == null) {
            return null;
        }
        final Matcher matcher = URL_PATTERN.matcher(url);
        return matcher.find() ? matcher.group(1) : null;
    }

    public static File getCachedVideo(Context context, String url) {
        final String id = getVideoId(url);
        if (id == null) {
            return null;
        }
        File file = new File(getCacheDir(context), id + ".mp4");
        return file.exists() && file.length() > 0 ? file : null;
    }

    public static boolean openCached(Context context, String url) {
        File cached = getCachedVideo(context, url);
        if (cached == null) {
            return false;
        }
        openPlayer(context, cached.getAbsolutePath());
        return true;
    }

    public static void download(final Context context, final String url, final Callback callback) {
        download(context, url, true, callback);
    }

    public static void download(final Context context, final String url, final boolean openWhenDone, final Callback callback) {
        final Context appContext = context.getApplicationContext();
        final String videoId = getVideoId(url);
        if (videoId == null) {
            callback.onError("Invalid YouTube URL");
            return;
        }
        final File cached = getCachedVideo(appContext, url);
        if (cached != null) {
            if (openWhenDone) {
                AndroidUtilities.runOnUIThread(() -> openPlayer(appContext, cached.getAbsolutePath()));
            }
            callback.onResolved(-1);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            String error = null;
            File result = null;
            try {
                result = downloadBlocking(appContext, videoId);
            } catch (Exception e) {
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                FileLog.e(e);
            }
            final File finalResult = result;
            final String finalError = error;
            AndroidUtilities.runOnUIThread(() -> {
                if (finalError != null || finalResult == null) {
                    callback.onError(finalError == null ? "Could not download this YouTube video" : finalError);
                    return;
                }
                if (openWhenDone) {
                    openPlayer(appContext, finalResult.getAbsolutePath());
                }
                callback.onResolved(1);
            });
        });
    }

    private static File downloadBlocking(Context context, String videoId) throws Exception {
        final PlayerInfo info = resolve(videoId);
        final File dir = getCacheDir(context);
        final File target = new File(dir, videoId + ".mp4");
        final File temp = new File(dir, videoId + ".part.mp4");

        if (info.progressive != null && info.progressive.url != null) {
            downloadUrl(info.progressive.url, info.progressive.userAgent, temp);
        } else if (info.video != null && info.audio != null) {
            final File videoFile = new File(dir, videoId + ".video.mp4");
            final File audioFile = new File(dir, videoId + ".audio.mp4");
            try {
                downloadUrl(info.video.url, info.video.userAgent, videoFile);
                downloadUrl(info.audio.url, info.audio.userAgent, audioFile);
                mux(videoFile, audioFile, temp);
            } finally {
                videoFile.delete();
                audioFile.delete();
            }
        } else {
            throw new Exception(info.failureReason != null ? info.failureReason : "YouTube returned no downloadable stream");
        }

        if (!temp.exists() || temp.length() == 0) {
            throw new Exception("The downloaded file is empty");
        }
        if (target.exists()) {
            target.delete();
        }
        if (!temp.renameTo(target)) {
            copyFile(temp, target);
            temp.delete();
        }
        savePoster(context, videoId, info.thumbnailUrl);
        return target;
    }

    private static PlayerInfo resolve(String videoId) {
        PlayerInfo fallback = null;
        for (ClientConfig config : clients()) {
            try {
                JSONObject response = innertube(videoId, config);
                PlayerInfo info = parsePlayer(response, config.userAgent);
                if (info.progressive != null || info.video != null && info.audio != null) {
                    return info;
                }
                if (fallback == null && info.failureReason != null) {
                    fallback = info;
                }
            } catch (Exception e) {
                Log.d(TAG, "client " + config.name + " failed: " + e.getMessage());
            }
        }
        try {
            final String html = fetchPage("https://www.youtube.com/watch?v=" + videoId + "&hl=en&gl=US");
            final JSONObject response = parseInitialPlayerResponse(html);
            if (response != null) {
                PlayerInfo info = parsePlayer(response, DESKTOP_UA);
                if (info.progressive != null || info.video != null && info.audio != null) {
                    return info;
                }
                if (fallback == null) {
                    fallback = info;
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "watch page failed: " + e.getMessage());
        }
        if (fallback == null) {
            fallback = new PlayerInfo();
            fallback.failureReason = "YouTube did not return a playable stream";
        }
        return fallback;
    }

    private static List<ClientConfig> clients() {
        final List<ClientConfig> list = new ArrayList<>();
        try {
            JSONObject vr = new JSONObject();
            vr.put("clientName", "ANDROID_VR");
            vr.put("clientVersion", "1.60.19");
            vr.put("deviceMake", "Oculus");
            vr.put("deviceModel", "Quest 3");
            vr.put("androidSdkVersion", 32);
            vr.put("osName", "Android");
            vr.put("osVersion", "12");
            vr.put("hl", "en");
            vr.put("gl", "US");
            list.add(new ClientConfig("ANDROID_VR", vr, ANDROID_KEY,
                    "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12; GB) gzip"));

            JSONObject ios = new JSONObject();
            ios.put("clientName", "IOS");
            ios.put("clientVersion", "19.29.1");
            ios.put("deviceModel", "iPhone16,3");
            ios.put("osName", "iPhone");
            ios.put("osVersion", "17.5.1.7");
            ios.put("hl", "en");
            ios.put("gl", "US");
            list.add(new ClientConfig("IOS", ios, IOS_KEY,
                    "com.google.ios.youtube/19.29.1 (iPhone16,3; U; CPU iOS 17_5_1 like Mac OS X)"));

            JSONObject android = new JSONObject();
            android.put("clientName", "ANDROID");
            android.put("clientVersion", "19.09.37");
            android.put("androidSdkVersion", 30);
            android.put("osName", "Android");
            android.put("osVersion", "11");
            android.put("hl", "en");
            android.put("gl", "US");
            list.add(new ClientConfig("ANDROID", android, ANDROID_KEY,
                    "com.google.android.youtube/19.09.37 (Linux; U; Android 11) gzip"));

            JSONObject web = new JSONObject();
            web.put("clientName", "WEB");
            web.put("clientVersion", "2.20241126.01.00");
            web.put("hl", "en");
            web.put("gl", "US");
            list.add(new ClientConfig("WEB", web, PLAYER_KEY, DESKTOP_UA));
        } catch (Exception e) {
            FileLog.e(e);
        }
        return list;
    }

    private static JSONObject innertube(String videoId, ClientConfig config) throws Exception {
        final JSONObject body = new JSONObject();
        final JSONObject context = new JSONObject();
        context.put("client", config.client);
        body.put("context", context);
        body.put("videoId", videoId);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        final HttpURLConnection connection = (HttpURLConnection) new URL(
                "https://www.youtube.com/youtubei/v1/player?key=" + config.key + "&prettyPrint=false").openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(30_000);
        connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        connection.setRequestProperty("User-Agent", config.userAgent);
        connection.setRequestProperty("X-YouTube-Client-Name", clientNameNumber(config.name));
        connection.setRequestProperty("X-YouTube-Client-Version", config.client.optString("clientVersion"));
        try (OutputStream out = connection.getOutputStream()) {
            out.write(body.toString().getBytes("UTF-8"));
        }
        final int code = connection.getResponseCode();
        if (code >= 400) {
            throw new Exception("HTTP " + code);
        }
        final String text = readAll(connection.getInputStream());
        return new JSONObject(text);
    }

    private static String clientNameNumber(String name) {
        switch (name) {
            case "ANDROID_VR":
                return "28";
            case "IOS":
                return "5";
            case "ANDROID":
                return "3";
            default:
                return "1";
        }
    }

    private static PlayerInfo parsePlayer(JSONObject response, String userAgent) throws Exception {
        final PlayerInfo info = new PlayerInfo();
        final JSONObject status = response.optJSONObject("playabilityStatus");
        if (status != null) {
            final String state = status.optString("status");
            if (!"OK".equalsIgnoreCase(state) && !state.isEmpty()) {
                String reason = status.optString("reason");
                if (reason.isEmpty()) {
                    final JSONObject errorScreen = status.optJSONObject("errorScreen");
                    if (errorScreen != null) {
                        final JSONObject renderer = errorScreen.optJSONObject("playerErrorMessageRenderer");
                        if (renderer != null) {
                            final JSONObject title = renderer.optJSONObject("reason");
                            if (title != null) {
                                reason = title.optString("simpleText");
                            }
                        }
                    }
                }
                info.failureReason = reason.isEmpty() ? "YouTube returned " + state : reason;
            }
        }
        final JSONObject details = response.optJSONObject("videoDetails");
        if (details != null) {
            info.title = details.optString("title");
            info.author = details.optString("author");
            info.durationSeconds = details.optInt("lengthSeconds");
            final JSONObject thumbnail = details.optJSONObject("thumbnail");
            if (thumbnail != null) {
                info.thumbnailUrl = lastThumbnailUrl(thumbnail.optJSONArray("thumbnails"));
            }
        }
        final JSONObject streaming = response.optJSONObject("streamingData");
        if (streaming == null) {
            if (info.failureReason == null) {
                info.failureReason = "YouTube returned no streaming data";
            }
            return info;
        }
        if (info.thumbnailUrl == null) {
            final JSONObject micro = response.optJSONObject("microformat");
            if (micro != null) {
                final JSONObject renderer = micro.optJSONObject("playerMicroformatRenderer");
                if (renderer != null) {
                    info.thumbnailUrl = lastThumbnailUrl(renderer.optJSONArray("thumbnail"));
                }
            }
        }

        final JSONArray formats = streaming.optJSONArray("formats");
        if (formats != null) {
            for (int i = 0; i < formats.length(); i++) {
                final StreamInfo stream = parseStream(formats.optJSONObject(i), userAgent, false);
                if (stream != null && (info.progressive == null || stream.height > info.progressive.height)) {
                    info.progressive = stream;
                }
            }
        }
        final JSONArray adaptive = streaming.optJSONArray("adaptiveFormats");
        if (adaptive != null) {
            for (int i = 0; i < adaptive.length(); i++) {
                final StreamInfo stream = parseStream(adaptive.optJSONObject(i), userAgent, true);
                if (stream == null) {
                    continue;
                }
                if (stream.audio) {
                    if (info.audio == null || stream.size > info.audio.size) {
                        info.audio = stream;
                    }
                } else if (info.video == null || stream.height > info.video.height) {
                    if (stream.height <= 1080) {
                        info.video = stream;
                    }
                }
            }
        }
        return info;
    }

    private static StreamInfo parseStream(JSONObject format, String userAgent, boolean requireAdaptive) {
        if (format == null) {
            return null;
        }
        final String mime = format.optString("mimeType");
        final boolean audio = mime.startsWith("audio/");
        final boolean video = mime.startsWith("video/");
        if (!audio && !video) {
            return null;
        }
        if (video && !mime.contains("mp4") && !mime.contains("avc1")) {
            return null;
        }
        if (audio && !mime.contains("mp4")) {
            return null;
        }
        String direct = format.optString("url");
        if (direct.isEmpty()) {
            direct = urlFromCipher(format.optString("signatureCipher"));
        }
        if (direct.isEmpty()) {
            direct = urlFromCipher(format.optString("cipher"));
        }
        if (direct.isEmpty()) {
            return null;
        }
        final StreamInfo info = new StreamInfo();
        info.url = direct;
        info.userAgent = userAgent;
        info.mimeType = mime;
        info.audio = audio;
        info.height = format.optInt("height");
        info.size = format.optLong("contentLength");
        return info;
    }

    private static String urlFromCipher(String cipher) {
        if (cipher == null || cipher.isEmpty()) {
            return "";
        }
        for (String part : cipher.split("&")) {
            final int eq = part.indexOf('=');
            if (eq > 0 && "url".equals(part.substring(0, eq))) {
                try {
                    return android.net.Uri.decode(part.substring(eq + 1));
                } catch (Exception e) {
                    return part.substring(eq + 1);
                }
            }
        }
        return "";
    }

    private static String lastThumbnailUrl(JSONArray thumbnails) {
        if (thumbnails == null || thumbnails.length() == 0) {
            return null;
        }
        final JSONObject last = thumbnails.optJSONObject(thumbnails.length() - 1);
        return last == null ? null : last.optString("url");
    }

    private static JSONObject parseInitialPlayerResponse(String html) {
        final int marker = html.indexOf("ytInitialPlayerResponse");
        if (marker < 0) {
            return null;
        }
        final int start = html.indexOf('{', marker);
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < html.length(); i++) {
            final char c = html.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    try {
                        return new JSONObject(html.substring(start, i + 1));
                    } catch (Exception ignore) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private static String fetchPage(String url) throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(30_000);
        connection.setRequestProperty("User-Agent", DESKTOP_UA);
        connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        connection.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI");
        final int code = connection.getResponseCode();
        if (code >= 400) {
            throw new Exception("HTTP " + code);
        }
        return readAll(connection.getInputStream());
    }

    private static String readAll(InputStream input) throws Exception {
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            final byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toString("UTF-8");
        }
    }

    private static void downloadUrl(String url, String userAgent, File target) throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(60_000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", userAgent == null ? DESKTOP_UA : userAgent);
        connection.setRequestProperty("Referer", "https://www.youtube.com/");
        final int code = connection.getResponseCode();
        if (code >= 400) {
            throw new Exception("HTTP " + code + " while downloading the stream");
        }
        try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(target)) {
            final byte[] buffer = new byte[64 * 1024];
            int read;
            long total = 0;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                total += read;
                if (total > 1024L * 1024L * 900L) {
                    throw new Exception("The stream is too large");
                }
            }
        }
    }

    private static void mux(File videoFile, File audioFile, File target) throws Exception {
        final MediaExtractor videoExtractor = new MediaExtractor();
        final MediaExtractor audioExtractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            videoExtractor.setDataSource(videoFile.getAbsolutePath());
            audioExtractor.setDataSource(audioFile.getAbsolutePath());
            final int videoTrack = findTrack(videoExtractor, "video/");
            final int audioTrack = findTrack(audioExtractor, "audio/");
            if (videoTrack < 0 || audioTrack < 0) {
                throw new Exception("The streams have no video or audio track");
            }
            final MediaFormat videoFormat = videoExtractor.getTrackFormat(videoTrack);
            final MediaFormat audioFormat = audioExtractor.getTrackFormat(audioTrack);
            muxer = new MediaMuxer(target.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            final int videoOut = muxer.addTrack(videoFormat);
            final int audioOut = muxer.addTrack(audioFormat);
            muxer.start();
            copyTrack(videoExtractor, videoTrack, muxer, videoOut);
            copyTrack(audioExtractor, audioTrack, muxer, audioOut);
            muxer.stop();
        } finally {
            try {
                videoExtractor.release();
            } catch (Exception ignore) {
            }
            try {
                audioExtractor.release();
            } catch (Exception ignore) {
            }
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Exception ignore) {
                }
            }
        }
    }

    private static int findTrack(MediaExtractor extractor, String prefix) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            final MediaFormat format = extractor.getTrackFormat(i);
            final String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) {
                return i;
            }
        }
        return -1;
    }

    private static void copyTrack(MediaExtractor extractor, int track, MediaMuxer muxer, int outTrack) {
        extractor.selectTrack(track);
        final ByteBuffer buffer = ByteBuffer.allocateDirect(4 * 1024 * 1024);
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            final int size = extractor.readSampleData(buffer, 0);
            if (size < 0) {
                break;
            }
            info.offset = 0;
            info.size = size;
            info.presentationTimeUs = extractor.getSampleTime();
            info.flags = extractor.getSampleFlags();
            muxer.writeSampleData(outTrack, buffer, info);
            if (!extractor.advance()) {
                break;
            }
        }
    }

    private static void savePoster(Context context, String videoId, String posterUrl) {
        if (posterUrl == null || posterUrl.isEmpty()) {
            return;
        }
        final File poster = new File(getCacheDir(context), videoId + ".jpg");
        if (poster.exists() && poster.length() > 0) {
            return;
        }
        try {
            final HttpURLConnection connection = (HttpURLConnection) new URL(posterUrl).openConnection();
            connection.setConnectTimeout(20_000);
            connection.setReadTimeout(20_000);
            connection.setRequestProperty("User-Agent", DESKTOP_UA);
            if (connection.getResponseCode() >= 400) {
                return;
            }
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(poster)) {
                final byte[] buffer = new byte[32 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void loadPoster(final Context context, final String url, final PosterCallback callback) {
        final Context appContext = context.getApplicationContext();
        final String id = getVideoId(url);
        if (id == null) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            final File poster = new File(getCacheDir(appContext), id + ".jpg");
            Bitmap bitmap = null;
            if (poster.exists() && poster.length() > 0) {
                bitmap = BitmapFactory.decodeFile(poster.getAbsolutePath());
            }
            if (bitmap == null) {
                final File video = getCachedVideo(appContext, url);
                if (video != null) {
                    final MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                    try {
                        retriever.setDataSource(video.getAbsolutePath());
                        bitmap = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    } catch (Exception ignore) {
                    } finally {
                        try {
                            retriever.release();
                        } catch (Exception ignore) {
                        }
                    }
                }
            }
            final Bitmap result = bitmap;
            if (result != null) {
                AndroidUtilities.runOnUIThread(() -> callback.onPoster(result));
            }
        });
    }

    public static void saveCachedToDownloads(final Context context, final String url, final Callback callback) {
        final Context appContext = context.getApplicationContext();
        final File cached = getCachedVideo(appContext, url);
        final String id = getVideoId(url);
        if (cached == null || id == null) {
            download(appContext, url, false, callback);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                final String name = "youtube_" + id + ".mp4";
                if (Build.VERSION.SDK_INT >= 29) {
                    final ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/YouTube");
                    final Uri destination = appContext.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (destination == null) {
                        throw new Exception("Could not create the Downloads file");
                    }
                    try (InputStream in = new FileInputStream(cached);
                         OutputStream out = appContext.getContentResolver().openOutputStream(destination)) {
                        if (out == null) {
                            throw new Exception("Could not open the Downloads file");
                        }
                        copy(in, out);
                    }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "YouTube");
                    if (!dir.exists()) {
                        dir.mkdirs();
                    }
                    try (InputStream in = new FileInputStream(cached);
                         OutputStream out = new FileOutputStream(new File(dir, name))) {
                        copy(in, out);
                    }
                }
                AndroidUtilities.runOnUIThread(() -> callback.onResolved(1));
            } catch (Exception e) {
                FileLog.e(e);
                final String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                AndroidUtilities.runOnUIThread(() -> callback.onError(message));
            }
        });
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        final byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
    }

    private static void copyFile(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            copy(in, out);
        }
    }

    private static File getCacheDir(Context context) {
        File dir = new File(context.getCacheDir(), CACHE_DIR);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private static void openPlayer(Context context, String path) {
        try {
            Intent intent = new Intent(context, org.telegram.ui.InstagramVideoPlayerActivity.class);
            intent.putExtra(org.telegram.ui.InstagramVideoPlayerActivity.EXTRA_VIDEO_PATH, path);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}

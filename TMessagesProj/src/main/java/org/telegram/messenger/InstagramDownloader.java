package org.telegram.messenger;

import android.app.DownloadManager;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import android.os.Build;
import android.os.Environment;
import android.util.Log;

import org.telegram.tgnet.TLRPC;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal, login-less downloader for public Instagram video posts.
 * <p>
 * Instagram serves embed data inside <code>&lt;script data-sjs&gt;</code> JSON blobs. We fetch the
 * post page with a Googlebot user agent, locate the blob containing the media id derived from the
 * shortcode and pick the progressive mp4 out of {@code video_versions}. Mirrors the approach used
 * by the InstaDownload project (https://github.com/Orang-Studio/InstaDownload).
 */
public final class InstagramDownloader {

    public static final String BOT_UA = "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)";
    public static final String MOBILE_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";
    private static final String DOWNLOAD_DIR = "Instagram";
    private static final Pattern MEDIA_URL = Pattern.compile("(?i)(?:instagram\\.com|instagr\\.am)/(reel|reels|p|tv)/([A-Za-z0-9_-]+)");
    private static final String SCRIPT_CLOSE = "</script>";

    public interface Callback {
        void onResolved(int count);
        void onError(String message);
    }

    public interface InlineCallback {
        void onReady(File file);
        void onError(String message);
    }

    public interface PosterCallback {
        void onPoster(Bitmap bitmap);
    }

    public static final class MediaItem {
        public final String url;
        public final String fileName;
        public final String username;

        public MediaItem(String url, String fileName, String username) {
            this.url = url;
            this.fileName = fileName;
            this.username = username;
        }
    }

    private InstagramDownloader() {
    }

    public static boolean isInstagramMediaUrl(String url) {
        if (url == null) {
            return false;
        }
        return MEDIA_URL.matcher(url).find();
    }

    public static boolean isBlockedError(String message) {
        return message != null && (message.contains("Could not read the media")
                || message.contains("require_login")
                || message.contains("Please wait a few minutes")
                || message.contains("HTTP 401")
                || message.contains("HTTP 403"));
    }

    public static void download(final Context context, final String url, final Callback callback) {
        download(context, url, true, callback);
    }

    public static File getCachedVideo(Context context, String url) {
        final Matcher matcher = MEDIA_URL.matcher(url == null ? "" : url);
        if (!matcher.find()) {
            return null;
        }
        File file = new File(getCacheDir(context), matcher.group(2) + ".mp4");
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

    /**
     * Opens the video inside the chat bubble. Uses the cached file when it exists, otherwise starts
     * a download and reports the finished file back to the caller.
     */
    public static void playInline(final Context context, final String url, final InlineCallback callback) {
        final Context appContext = context.getApplicationContext();
        if (callback == null) {
            return;
        }
        final File cached = getCachedVideo(appContext, url);
        if (cached != null) {
            AndroidUtilities.runOnUIThread(() -> callback.onReady(cached));
            return;
        }
        final Matcher matcher = MEDIA_URL.matcher(url == null ? "" : url);
        if (!matcher.find()) {
            AndroidUtilities.runOnUIThread(() -> callback.onError("Invalid Instagram URL"));
            return;
        }
        final String shortcode = matcher.group(2);
        synchronized (INLINE_CALLBACKS) {
            INLINE_CALLBACKS.put(shortcode, callback);
        }
        download(appContext, url, false, new Callback() {
            @Override
            public void onResolved(int count) {
            }

            @Override
            public void onError(String message) {
                InlineCallback removed;
                synchronized (INLINE_CALLBACKS) {
                    removed = INLINE_CALLBACKS.remove(shortcode);
                }
                if (removed != null) {
                    AndroidUtilities.runOnUIThread(() -> removed.onError(message));
                }
            }
        });
    }

    private static File getCacheDir(Context context) {
        File dir = new File(context.getCacheDir(), "instagram");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    /**
     * @param openWhenDone open the built-in player as soon as the download finishes; when false the
     *                     file is only saved to the Downloads folder.
     */
    public static void download(final Context context, final String url, final boolean openWhenDone, final Callback callback) {
        final Context appContext = context.getApplicationContext();
        if (openWhenDone) {
            // Already played once: open the cached copy instead of resolving/downloading again.
            File cached = getCachedVideo(appContext, url);
            if (cached != null) {
                AndroidUtilities.runOnUIThread(() -> openPlayer(appContext, cached.getAbsolutePath()));
                callback.onResolved(-1);
                return;
            }
        }
        Utilities.globalQueue.postRunnable(() -> {
            List<MediaItem> items = null;
            String error = null;
            try {
                items = resolveVideos(url);
                error = null;
            } catch (Exception e) {
                items = null;
                error = e.getClass().getName() + ": " + e.getMessage();
                FileLog.e(e);
            }
            final List<MediaItem> finalItems = items;
            final String finalError = error;
            AndroidUtilities.runOnUIThread(() -> {
                if (finalError != null) {
                    callback.onError(finalError);
                    return;
                }
                HashMap<Long, String> enqueued = null;
                try {
                    enqueued = enqueueDownloads(appContext, finalItems);
                } catch (Exception e) {
                    FileLog.e(e);
                }
                final int resolvedCount = enqueued == null ? 0 : enqueued.size();
                if (resolvedCount > 0) {
                    registerDownloadCompleteReceiver(appContext, enqueued, openWhenDone);
                    callback.onResolved(resolvedCount);
                } else {
                    callback.onError(ApplicationLoader.applicationContext.getString(R.string.InstagramDownloadFailed));
                }
            });
        });
    }

    public static void saveCachedToDownloads(final Context context, final String url, final Callback callback) {
        final Context appContext = context.getApplicationContext();
        final Matcher matcher = MEDIA_URL.matcher(url == null ? "" : url);
        if (!matcher.find()) {
            callback.onError("Invalid Instagram URL");
            return;
        }
        final String shortcode = matcher.group(2);
        final File cached = getCachedVideo(appContext, url);
        if (cached == null) {
            download(appContext, url, false, callback);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                final String name = "instagram_" + shortcode + ".mp4";
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Instagram");
                    Uri destination = appContext.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (destination == null) {
                        throw new Exception("Could not create the Downloads file");
                    }
                    try (InputStream in = new FileInputStream(cached);
                         OutputStream out = appContext.getContentResolver().openOutputStream(destination)) {
                        if (out == null) {
                            throw new Exception("Could not open the Downloads file");
                        }
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            out.write(buffer, 0, read);
                        }
                    }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Instagram");
                    if (!dir.exists()) {
                        dir.mkdirs();
                    }
                    File destination = new File(dir, name);
                    try (InputStream in = new FileInputStream(cached);
                         OutputStream out = new FileOutputStream(destination)) {
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            out.write(buffer, 0, read);
                        }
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

    public static boolean convertToVideo(MessageObject messageObject, File file, int account) {
        if (messageObject == null || file == null || !file.exists() || !(messageObject.messageOwner instanceof TLRPC.TL_message)) {
            return false;
        }
        if (messageObject.type == MessageObject.TYPE_VIDEO || messageObject.getDocument() != null) {
            return false;
        }
        final TLRPC.TL_message owner = (TLRPC.TL_message) messageObject.messageOwner;

        int duration = 0;
        int width = 0;
        int height = 0;
        Bitmap frame = null;
        final MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            final String durationValue = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (durationValue != null) {
                duration = (int) Math.max(0, Long.parseLong(durationValue) / 1000);
            }
            final String widthValue = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            final String heightValue = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (widthValue != null) {
                width = Integer.parseInt(widthValue);
            }
            if (heightValue != null) {
                height = Integer.parseInt(heightValue);
            }
            frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            try {
                retriever.release();
            } catch (Exception ignore) {
            }
        }

        final TLRPC.TL_document document = new TLRPC.TL_document();
        document.id = (System.currentTimeMillis() << 20) ^ Utilities.random.nextLong() & 0x7fffffffffffffffL;
        document.access_hash = 0;
        document.dc_id = 4;
        document.mime_type = "video/mp4";
        document.file_name = file.getName();
        document.size = file.length();
        document.date = owner.date;

        final TLRPC.TL_documentAttributeVideo video = new TLRPC.TL_documentAttributeVideo();
        video.duration = duration;
        video.w = width > 0 ? width : (frame != null ? frame.getWidth() : 0);
        video.h = height > 0 ? height : (frame != null ? frame.getHeight() : 0);
        video.supports_streaming = true;
        document.attributes.add(video);
        final TLRPC.TL_documentAttributeFilename filename = new TLRPC.TL_documentAttributeFilename();
        filename.file_name = document.file_name;
        document.attributes.add(filename);

        if (frame != null) {
            try {
                final int frameWidth = frame.getWidth();
                final int frameHeight = frame.getHeight();
                final float scale = Math.min(1f, 320f / Math.max(frameWidth, frameHeight));
                final Bitmap thumb = Bitmap.createScaledBitmap(frame, Math.max(1, (int) (frameWidth * scale)), Math.max(1, (int) (frameHeight * scale)), true);
                final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                thumb.compress(Bitmap.CompressFormat.JPEG, 80, bytes);
                final byte[] data = bytes.toByteArray();

                final TLRPC.TL_photoSize size = new TLRPC.TL_photoSize();
                size.type = "x";
                size.w = thumb.getWidth();
                size.h = thumb.getHeight();
                size.size = data.length;
                final TLRPC.TL_fileLocationToBeDeprecated location = new TLRPC.TL_fileLocationToBeDeprecated();
                location.dc_id = 4;
                location.volume_id = Utilities.random.nextLong();
                location.local_id = Utilities.random.nextInt() & 0x7fffffff;
                size.location = location;
                document.thumbs.add(size);

                final File thumbFile = FileLoader.getInstance(account).getPathToAttach(size, false);
                final File parent = thumbFile.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                try (FileOutputStream out = new FileOutputStream(thumbFile)) {
                    out.write(data);
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }

        final TLRPC.TL_messageMediaDocument media = new TLRPC.TL_messageMediaDocument();
        media.document = document;
        media.flags |= 1;
        owner.media = media;
        owner.flags |= TLRPC.MESSAGE_FLAG_HAS_MEDIA;
        owner.attachPath = file.getAbsolutePath();

        messageObject.setType();
        messageObject.generateLayout(null);
        messageObject.checkMediaExistance();
        messageObject.attachPathExists = true;
        messageObject.mediaExists = true;
        messageObject.forceUpdate = true;
        return true;
    }

    public static void loadPoster(final Context context, final String url, final PosterCallback callback) {
        final Context appContext = context.getApplicationContext();
        final Matcher matcher = MEDIA_URL.matcher(url == null ? "" : url);
        if (!matcher.find()) {
            return;
        }
        final String shortcode = matcher.group(2);
        Utilities.globalQueue.postRunnable(() -> {
            File posterFile = new File(getCacheDir(appContext), shortcode + ".jpg");
            Bitmap bitmap = null;
            if (posterFile.exists() && posterFile.length() > 0) {
                bitmap = BitmapFactory.decodeFile(posterFile.getAbsolutePath());
            }
            if (bitmap == null) {
                File video = getCachedVideo(appContext, url);
                if (video != null) {
                    bitmap = videoFrame(video);
                }
            }
            if (bitmap == null) {
                try {
                    String posterUrl = resolvePosterUrl(url);
                    if (posterUrl != null) {
                        bitmap = downloadBitmap(posterUrl);
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            if (bitmap != null) {
                try (FileOutputStream out = new FileOutputStream(posterFile)) {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out);
                } catch (Exception ignore) {
                }
            }
            final Bitmap result = bitmap;
            if (result != null) {
                AndroidUtilities.runOnUIThread(() -> callback.onPoster(result));
            }
        });
    }

    private static Bitmap videoFrame(File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            return retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        } catch (Exception e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignore) {
            }
        }
    }

    private static String resolvePosterUrl(String url) throws Exception {
        final Matcher matcher = MEDIA_URL.matcher(url);
        if (!matcher.find()) {
            return null;
        }
        final String route = matcher.group(1);
        final String shortcode = matcher.group(2);
        final String mediaId = shortcodeToMediaId(shortcode);
        final String html = fetchHtml("https://www.instagram.com/" + route + "/" + shortcode + "/");
        final List<String> scripts = findScriptsContainingMedia(html, mediaId);
        for (String scriptBody : scripts) {
            try {
                JSONObject product = findProduct(new JSONObject(scriptBody), mediaId, "");
                if (product != null) {
                    String poster = extractPosterUrl(product);
                    if (poster != null) {
                        return poster;
                    }
                }
            } catch (Exception ignore) {
            }
        }
        return null;
    }

    private static String extractPosterUrl(JSONObject product) {
        JSONObject images = product.optJSONObject("image_versions2");
        if (images != null) {
            JSONArray candidates = images.optJSONArray("candidates");
            if (candidates != null) {
                for (int i = 0; i < candidates.length(); i++) {
                    JSONObject candidate = candidates.optJSONObject(i);
                    String candidateUrl = candidate == null ? null : candidate.optString("url");
                    if (candidateUrl != null && !candidateUrl.isEmpty()) {
                        return candidateUrl;
                    }
                }
            }
        }
        String fallback = product.optString("thumbnail_src");
        if (fallback.isEmpty()) {
            fallback = product.optString("display_url");
        }
        if (!fallback.isEmpty()) {
            return fallback;
        }
        JSONArray carousel = product.optJSONArray("carousel_media");
        if (carousel != null && carousel.length() > 0) {
            JSONObject first = carousel.optJSONObject(0);
            if (first != null) {
                return extractPosterUrl(first);
            }
        }
        return null;
    }

    private static Bitmap downloadBitmap(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("User-Agent", MOBILE_UA);
        connection.setRequestProperty("Referer", "https://www.instagram.com/");
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(30_000);
        int responseCode = connection.getResponseCode();
        if (responseCode >= 400) {
            return null;
        }
        try (InputStream inputStream = connection.getInputStream()) {
            return BitmapFactory.decodeStream(inputStream);
        }
    }

    public static List<MediaItem> resolveVideos(String url) throws Exception {
        Matcher matcher = MEDIA_URL.matcher(url);
        if (!matcher.find()) {
            throw new IllegalArgumentException("Invalid Instagram URL: " + url);
        }
        String route = matcher.group(1);
        String shortcode = matcher.group(2);
        String mediaId = shortcodeToMediaId(shortcode);
        String html = fetchHtml("https://www.instagram.com/" + route + "/" + shortcode + "/");
        List<String> scripts = findScriptsContainingMedia(html, mediaId);
        if (scripts.isEmpty()) {
            throw new Exception("Could not read the media of this Instagram post");
        }
        JSONObject product = null;
        for (String scriptBody : scripts) {
            try {
                JSONObject candidate = findProduct(new JSONObject(scriptBody), mediaId, "");
                if (candidate != null) {
                    product = candidate;
                    break;
                }
            } catch (Exception ignore) {
            }
        }
        if (product == null) {
            throw new Exception("Could not find the media of this Instagram post");
        }
        String username = "";
        JSONObject user = product.optJSONObject("user");
        if (user != null) {
            username = user.optString("username");
        }
        List<MediaItem> items = new ArrayList<>();
        collectVideos(product, items, username, shortcode);
        if (items.isEmpty()) {
            throw new Exception("No video found in this post");
        }
        return items;
    }

    private static String fetchHtml(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod("GET");
        connection.setRequestProperty("User-Agent", BOT_UA);
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(30_000);
        int responseCode = connection.getResponseCode();
        InputStream inputStream = responseCode < 400 ? connection.getInputStream() : connection.getErrorStream();
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        if (inputStream != null) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = inputStream.read(buffer)) > 0) {
                outputStream.write(buffer, 0, read);
            }
        }
        inputStream.close();
        connection.disconnect();
        if (responseCode >= 400) {
            throw new Exception("Instagram HTTP " + responseCode);
        }
        return new String(outputStream.toByteArray(), "UTF-8");
    }

    private static List<String> findScriptsContainingMedia(String html, String mediaId) throws Exception {
        List<String> result = new ArrayList<>();
        int position = 0;
        while (true) {
            int start = html.indexOf("<script", position);
            if (start < 0) {
                break;
            }
            int tagEnd = html.indexOf('>', start);
            if (tagEnd < 0) {
                break;
            }
            String tag = html.substring(start, tagEnd);
            if (tag.contains("data-sjs")) {
                int end = html.indexOf(SCRIPT_CLOSE, tagEnd);
                if (end < 0) {
                    break;
                }
                String body = html.substring(tagEnd + 1, end);
                if (body != null && body.contains(mediaId)) {
                    result.add(body);
                }
            }
            position = tagEnd + 1;
        }
        return result;
    }

    private static JSONObject findProduct(Object value, String mediaId, String path) {
        boolean isObj = value instanceof JSONObject;
        boolean isArr = value instanceof JSONArray;
        String desc = "other";
        String pk = "";
        boolean hasMedia = false;
        if (isObj) {
            JSONObject obj = (JSONObject) value;
            pk = obj.optString("pk");
            hasMedia = obj.has("video_versions") || obj.has("carousel_media") || obj.has("image_versions2");
            desc = "obj";
        } else if (isArr) {
            desc = "arr";
        }
        if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            JSONObject gated = obj.optJSONObject("if_not_gated_logged_out");
            if (gated != null && (mediaId.equals(gated.optString("pk")) || mediaId.equals(gated.optString("id")))) {
                return gated;
            }
            if ((mediaId.equals(obj.optString("pk")) || mediaId.equals(obj.optString("id")))
                    && (obj.has("video_versions") || obj.has("carousel_media") || obj.has("image_versions2"))) {
                return obj;
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                JSONObject found = findProduct(obj.opt(key), mediaId, path + "." + key);
                if (found != null) {
                    return found;
                }
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                JSONObject found = findProduct(array.opt(i), mediaId, path + "[" + i + "]");
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void collectVideos(JSONObject product, List<MediaItem> out, String username, String shortcode) {
        JSONArray carousel = product.optJSONArray("carousel_media");
        if (carousel == null) {
            addVideo(out, product, shortcode);
            return;
        }
        for (int i = 0; i < carousel.length(); i++) {
            addVideo(out, carousel.optJSONObject(i), i == 0 ? shortcode : shortcode + "_" + (i + 1));
        }
    }

    private static void addVideo(List<MediaItem> out, JSONObject item, String baseName) {
        if (item == null) {
            return;
        }
        JSONArray versions = item.optJSONArray("video_versions");
        if (versions == null || versions.length() == 0) {
            return;
        }
        JSONObject best = null;
        long bestScore = -1;
        for (int i = 0; i < versions.length(); i++) {
            JSONObject version = versions.optJSONObject(i);
            if (version == null) {
                continue;
            }
            int width = version.optInt("width");
            int height = version.optInt("height");
            if (width > 0 && height > 0) {
                long score = (long) width * height;
                if (score > bestScore) {
                    bestScore = score;
                    best = version;
                }
            }
        }
        if (best == null) {
            best = versions.optJSONObject(versions.length() - 1);
        }
        String url = best.optString("url");
        if (url.isEmpty()) {
            return;
        }
        String name = baseName.replaceAll("[^A-Za-z0-9_. ]", "_") + ".mp4";
        out.add(new MediaItem(url, name, baseName.replaceAll("[^A-Za-z0-9_. ]", "_")));
    }

    private static String shortcodeToMediaId(String shortcode) {
        final String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        long id = 0;
        for (int i = 0; i < shortcode.length(); i++) {
            int digit = alphabet.indexOf(shortcode.charAt(i));
            if (digit < 0) {
                throw new IllegalArgumentException("Invalid Instagram shortcode");
            }
            id = id * 64 + digit;
        }
        return Long.toString(id);
    }

    private static HashMap<Long, String> enqueueDownloads(Context context, List<MediaItem> items) {
        HashMap<Long, String> enqueued = new HashMap<>();
        DownloadManager downloadManager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
        if (downloadManager == null) {
            return enqueued;
        }
        for (MediaItem item : items) {
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(item.url));
            request.addRequestHeader("User-Agent", MOBILE_UA);
            request.addRequestHeader("Referer", "https://www.instagram.com/");
            request.setMimeType("video/mp4");
            request.setTitle("Instagram");
            request.setDescription(context.getString(R.string.InstagramDownloadFailed));
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, item.fileName);
            request.allowScanningByMediaScanner();
            try {
                long id = downloadManager.enqueue(request);
                if (id != 0) {
                    enqueued.put(id, item.fileName);
                }
            } catch (Exception e) {
                Log.d("InstagramDownloader", "enqueue exception", e);
            }
        }
        return enqueued;
    }

    private static final HashMap<String, InlineCallback> INLINE_CALLBACKS = new HashMap<>();
    private static final HashMap<Long, String> PENDING_DOWNLOADS = new HashMap<>();
    private static final HashMap<Long, Boolean> PENDING_OPEN_WHEN_DONE = new HashMap<>();
    private static BroadcastReceiver downloadCompleteReceiver;
    private static Context receiverAppContext;

    private static void registerDownloadCompleteReceiver(Context appContext, HashMap<Long, String> ids, boolean openWhenDone) {
        synchronized (PENDING_DOWNLOADS) {
            PENDING_DOWNLOADS.putAll(ids);
            for (Long id : ids.keySet()) {
                PENDING_OPEN_WHEN_DONE.put(id, openWhenDone);
            }
            if (downloadCompleteReceiver != null) {
                return;
            }
            receiverAppContext = appContext;
            downloadCompleteReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null || !DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(intent.getAction())) {
                        return;
                    }
                    long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                    if (id == -1) {
                        return;
                    }
                    String fileName;
                    boolean openWhenDone = true;
                    synchronized (PENDING_DOWNLOADS) {
                        fileName = PENDING_DOWNLOADS.remove(id);
                        Boolean open = PENDING_OPEN_WHEN_DONE.remove(id);
                        if (open != null) {
                            openWhenDone = open;
                        }
                        if (PENDING_DOWNLOADS.isEmpty()) {
                            unregisterDownloadCompleteReceiver();
                        }
                    }
                    if (fileName != null) {
                        handleDownloadCompleted(context.getApplicationContext(), id, fileName, openWhenDone);
                    }
                }
            };
            IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    appContext.registerReceiver(downloadCompleteReceiver, filter, Context.RECEIVER_EXPORTED);
                } else {
                    appContext.registerReceiver(downloadCompleteReceiver, filter);
                }
            } catch (Exception e) {
                FileLog.e(e);
                downloadCompleteReceiver = null;
                receiverAppContext = null;
            }
        }
    }

    private static void unregisterDownloadCompleteReceiver() {
        if (downloadCompleteReceiver == null) {
            return;
        }
        try {
            if (receiverAppContext != null) {
                receiverAppContext.unregisterReceiver(downloadCompleteReceiver);
            }
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            downloadCompleteReceiver = null;
            receiverAppContext = null;
        }
    }

    private static void handleDownloadCompleted(final Context appContext, final long downloadId, final String fileName, final boolean openWhenDone) {
        Utilities.globalQueue.postRunnable(() -> {
            try {
                if (!isDownloadSuccessful(appContext, downloadId)) {
                    return;
                }
                DownloadManager downloadManager = (DownloadManager) appContext.getSystemService(Context.DOWNLOAD_SERVICE);
                if (downloadManager == null) {
                    return;
                }
                Uri uri = downloadManager.getUriForDownloadedFile(downloadId);
                if (uri == null) {
                    return;
                }
                // Copy through the DownloadManager URI: on Android 13+ the public Downloads
                // directory is not directly readable by path without media permissions.
                // The name is derived from the Instagram shortcode, so the next play reuses it.
                File target = new File(getCacheDir(appContext), fileName);
                if (!target.exists() || target.length() == 0) {
                    try (InputStream in = appContext.getContentResolver().openInputStream(uri);
                         java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                        if (in == null) {
                            return;
                        }
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            out.write(buffer, 0, read);
                        }
                    }
                }
                if (target.length() == 0) {
                    return;
                }
                if (openWhenDone) {
                    final String path = target.getAbsolutePath();
                    AndroidUtilities.runOnUIThread(() -> openPlayer(appContext, path));
                } else {
                    InlineCallback inline;
                    final String cacheName = fileName.endsWith(".mp4") ? fileName.substring(0, fileName.length() - 4) : fileName;
                    synchronized (INLINE_CALLBACKS) {
                        inline = INLINE_CALLBACKS.remove(cacheName);
                    }
                    if (inline != null) {
                        final File file = target;
                        AndroidUtilities.runOnUIThread(() -> inline.onReady(file));
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    private static boolean isDownloadSuccessful(Context context, long downloadId) {
        DownloadManager downloadManager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
        if (downloadManager == null) {
            return false;
        }
        Cursor cursor = null;
        try {
            cursor = downloadManager.query(new DownloadManager.Query().setFilterById(downloadId));
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS);
                return column != -1 && cursor.getInt(column) == DownloadManager.STATUS_SUCCESSFUL;
            }
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return false;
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

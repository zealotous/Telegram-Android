package org.telegram.messenger;

import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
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

    public static void download(final Context context, final String url, final Callback callback) {
        final Context appContext = context.getApplicationContext();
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
                final int[] enqueuedRef = new int[1];
                try {
                    enqueuedRef[0] = enqueueDownloads(appContext, finalItems);
                } catch (Exception e) {
                    FileLog.e(e);
                    enqueuedRef[0] = 0;
                }
                final int resolvedCount = enqueuedRef[0];
                AndroidUtilities.runOnUIThread(() -> {
                    if (resolvedCount > 0) {
                        callback.onResolved(resolvedCount);
                    } else {
                        callback.onError(ApplicationLoader.applicationContext.getString(R.string.InstagramDownloadFailed));
                    }
                });
            });
        });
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
            addVideo(out, product, username + "_" + shortcode);
            return;
        }
        for (int i = 0; i < carousel.length(); i++) {
            addVideo(out, carousel.optJSONObject(i), username + "_" + shortcode + "_" + (i + 1));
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

    private static int enqueueDownloads(Context context, List<MediaItem> items) {
        DownloadManager downloadManager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
        int enqueued = 0;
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
            if (downloadManager != null) {
                try {
                    long id = downloadManager.enqueue(request);
                    if (id != 0) {
                        enqueued++;
                    }
                } catch (Exception e) {
                    Log.d("InstagramDownloader", "enqueue exception", e);
                }
            }
        }
        return enqueued;
    }
}

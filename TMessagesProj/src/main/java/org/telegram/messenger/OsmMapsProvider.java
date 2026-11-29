package org.telegram.messenger;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.drawable.Drawable;
import android.location.Location;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.LruCache;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Map backend built on OpenStreetMap tiles rendered by Leaflet inside a WebView.
 *
 * The Google Maps backend is bound to Telegram's own API key, which only works for
 * Telegram's package name and signing certificate, so it can never authenticate in a
 * rebuilt client. This provider needs no key at all.
 */
public class OsmMapsProvider implements IMapsProvider {

    @Override
    public void initializeMaps(Context context) {
        // nothing to initialize: tiles are plain https requests made by the web view
    }

    @Override
    public IMapView onCreateMapView(Context context) {
        return new OsmMapView(context);
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLng(LatLng latLng) {
        OsmCameraUpdate update = new OsmCameraUpdate();
        update.target = latLng;
        return update;
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLngZoom(LatLng latLng, float zoom) {
        OsmCameraUpdate update = new OsmCameraUpdate();
        update.target = latLng;
        update.zoom = zoom;
        update.hasZoom = true;
        return update;
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLngBounds(ILatLngBounds bounds, int padding) {
        OsmCameraUpdate update = new OsmCameraUpdate();
        if (bounds instanceof OsmLatLngBounds) {
            OsmLatLngBounds b = (OsmLatLngBounds) bounds;
            update.south = b.south;
            update.west = b.west;
            update.north = b.north;
            update.east = b.east;
            update.hasBounds = true;
            update.padding = padding;
            update.target = b.getCenter();
        } else if (bounds != null) {
            update.target = bounds.getCenter();
        }
        return update;
    }

    @Override
    public ILatLngBoundsBuilder onCreateLatLngBoundsBuilder() {
        return new OsmLatLngBoundsBuilder();
    }

    @Override
    public IMapStyleOptions loadRawResourceStyle(Context context, int resId) {
        // the only style Telegram ships is the night one; treat any style as dark
        return new OsmMapStyleOptions(true);
    }

    @Override
    public String getMapsAppPackageName() {
        // maps are built in, so the "install Google Maps" checks must always pass
        return ApplicationLoader.applicationContext.getPackageName();
    }

    @Override
    public int getInstallMapsString() {
        return R.string.InstallGoogleMaps;
    }

    @Override
    public IMarkerOptions onCreateMarkerOptions() {
        return new OsmMarkerOptions();
    }

    @Override
    public ICircleOptions onCreateCircleOptions() {
        return new OsmCircleOptions();
    }

    private static String num(double value) {
        return String.format(Locale.US, "%.7f", value);
    }

    private static String cssColor(int color) {
        int a = (color >>> 24) & 0xFF;
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        return String.format(Locale.US, "rgba(%d,%d,%d,%.3f)", r, g, b, a / 255.0f);
    }

    public static final class OsmMapImpl implements IMap {

        private final OsmMapView mapView;
        private final Handler handler = new Handler(Looper.getMainLooper());

        private double lat = 20.659322;
        private double lng = -11.40625;
        private float zoom = 3;

        private float paddingLeft, paddingTop, paddingRight, paddingBottom;

        private Runnable onCameraIdleListener;
        private Runnable onCameraMoveListener;
        private Runnable onMapLoadedListener;
        private OnCameraMoveStartedListener onCameraMoveStartedListener;
        private OnMarkerClickListener onMarkerClickListener;
        private Consumer<Location> myLocationListener;

        private boolean mapLoaded;

        private final Map<String, OsmMarker> markers = new HashMap<>();
        private final Map<String, OsmCircle> circles = new HashMap<>();

        private final LruCache<Integer, OsmIcon> resourceIcons = new LruCache<>(32);

        private boolean myLocationEnabled;
        private boolean locationUpdatesStarted;
        private ILocationServiceProvider.ILocationListener locationListener;
        private Location lastLocation;

        private int nextObjectId = 1;

        OsmMapImpl(OsmMapView mapView) {
            this.mapView = mapView;
        }

        // ---- js plumbing ----------------------------------------------------

        private void run(String js) {
            mapView.runJs(js);
        }

        private void updateCameraState(double lat, double lng, float zoom) {
            this.lat = lat;
            this.lng = lng;
            this.zoom = zoom;
        }

        // ---- camera ---------------------------------------------------------

        private void applyCameraUpdate(ICameraUpdate update, boolean animate) {
            if (!(update instanceof OsmCameraUpdate)) {
                return;
            }
            OsmCameraUpdate u = (OsmCameraUpdate) update;
            if (u.hasBounds) {
                int pad = u.padding;
                run("TGM.fitBounds(" + num(u.south) + "," + num(u.west) + "," + num(u.north) + "," + num(u.east)
                        + "," + pad + "," + pad + "," + pad + "," + pad + "," + (animate ? "true" : "false") + ")");
            } else if (u.target != null) {
                if (u.hasZoom) {
                    run("TGM.setView(" + num(u.target.latitude) + "," + num(u.target.longitude) + "," + num(u.zoom) + "," + (animate ? "true" : "false") + ")");
                } else {
                    run("TGM.setView(" + num(u.target.latitude) + "," + num(u.target.longitude) + ",null," + (animate ? "true" : "false") + ")");
                }
            }
        }

        @Override
        public void moveCamera(ICameraUpdate update) {
            applyCameraUpdate(update, false);
        }

        @Override
        public void animateCamera(ICameraUpdate update) {
            applyCameraUpdate(update, true);
        }

        @Override
        public void animateCamera(ICameraUpdate update, ICancelableCallback callback) {
            applyCameraUpdate(update, true);
            if (callback != null) {
                handler.postDelayed(callback::onFinish, 300);
            }
        }

        @Override
        public void animateCamera(ICameraUpdate update, int duration, ICancelableCallback callback) {
            applyCameraUpdate(update, true);
            if (callback != null) {
                handler.postDelayed(callback::onFinish, Math.max(0, duration));
            }
        }

        @Override
        public CameraPosition getCameraPosition() {
            return new CameraPosition(new LatLng(lat, lng), zoom);
        }

        @Override
        public float getMaxZoomLevel() {
            return 19f;
        }

        @Override
        public float getMinZoomLevel() {
            return 2f;
        }

        @Override
        public void setPadding(int left, int top, int right, int bottom) {
            paddingLeft = left;
            paddingTop = top;
            paddingRight = right;
            paddingBottom = bottom;
            run("TGM.setPadding(" + left + "," + top + "," + right + "," + bottom + ")");
        }

        @Override
        public void setMapType(int mapType) {
            int type = 0;
            if (mapType == MAP_TYPE_SATELLITE) {
                type = 1;
            } else if (mapType == MAP_TYPE_HYBRID) {
                type = 2;
            }
            run("TGM.setMapType(" + type + ")");
        }

        @Override
        public void setMapStyle(IMapStyleOptions style) {
            boolean dark = style instanceof OsmMapStyleOptions && ((OsmMapStyleOptions) style).dark;
            run("TGM.setDark(" + (dark ? "true" : "false") + ")");
        }

        @Override
        public IUISettings getUiSettings() {
            return new OsmUISettings();
        }

        @Override
        public IProjection getProjection() {
            return this::toScreenLocation;
        }

        private Point toScreenLocation(LatLng target) {
            int width = mapView.getWidth();
            int height = mapView.getHeight();
            double worldSize = 256.0 * Math.pow(2, zoom);
            double x = (target.longitude + 180.0) / 360.0 * worldSize;
            double y = (1.0 - Math.log(Math.tan(Math.toRadians(target.latitude)) + 1.0 / Math.cos(Math.toRadians(target.latitude))) / Math.PI) / 2.0 * worldSize;
            double cx = (lng + 180.0) / 360.0 * worldSize;
            double cy = (1.0 - Math.log(Math.tan(Math.toRadians(lat)) + 1.0 / Math.cos(Math.toRadians(lat))) / Math.PI) / 2.0 * worldSize;
            return new Point((int) (width / 2.0 + (x - cx)), (int) (height / 2.0 + (y - cy)));
        }

        // ---- callbacks ------------------------------------------------------

        @Override
        public void setOnCameraIdleListener(Runnable callback) {
            onCameraIdleListener = callback;
        }

        @Override
        public void setOnCameraMoveListener(Runnable callback) {
            onCameraMoveListener = callback;
        }

        @Override
        public void setOnCameraMoveStartedListener(OnCameraMoveStartedListener listener) {
            onCameraMoveStartedListener = listener;
        }

        @Override
        public void setOnMapLoadedCallback(Runnable callback) {
            onMapLoadedListener = callback;
            if (mapLoaded && callback != null) {
                handler.post(callback);
            }
        }

        @Override
        public void setOnMarkerClickListener(OnMarkerClickListener listener) {
            onMarkerClickListener = listener;
        }

        @Override
        public void setOnMyLocationChangeListener(Consumer<Location> callback) {
            myLocationListener = callback;
            if (callback != null && lastLocation != null && myLocationEnabled) {
                callback.accept(lastLocation);
            }
        }

        // ---- markers --------------------------------------------------------

        @Override
        public IMarker addMarker(IMarkerOptions markerOptions) {
            OsmMarkerOptions options = (OsmMarkerOptions) markerOptions;
            OsmMarker marker = new OsmMarker("m" + (nextObjectId++));
            marker.position = options.position != null ? options.position : new LatLng(0, 0);
            marker.anchorX = options.anchorX;
            marker.anchorY = options.anchorY;
            marker.icon = resolveIcon(options.bitmap, options.iconResId);
            markers.put(marker.id, marker);
            pushMarker(marker, true);
            return marker;
        }

        private void pushMarker(OsmMarker marker, boolean add) {
            OsmIcon icon = marker.icon != null ? marker.icon : resolveIcon(null, R.drawable.map_pin2);
            if (icon == null) {
                return;
            }
            // web view css pixels are density independent, bitmaps are not
            float cssWidth = icon.width / AndroidUtilities.density;
            float cssHeight = icon.height / AndroidUtilities.density;
            int anchorX = Math.round(cssWidth * marker.anchorX);
            int anchorY = Math.round(cssHeight * marker.anchorY);
            if (add) {
                run("TGM.addMarker('" + marker.id + "'," + num(marker.position.latitude) + "," + num(marker.position.longitude)
                        + ",'" + icon.uri + "'," + num(cssWidth) + "," + num(cssHeight) + "," + anchorX + "," + anchorY + "," + marker.rotation + ")");
            } else {
                run("TGM.updateMarker('" + marker.id + "'," + num(marker.position.latitude) + "," + num(marker.position.longitude)
                        + ",'" + icon.uri + "'," + num(cssWidth) + "," + num(cssHeight) + "," + anchorX + "," + anchorY + "," + marker.rotation + ")");
            }
        }

        private OsmIcon resolveIcon(Bitmap bitmap, int resId) {
            if (bitmap != null) {
                return new OsmIcon(bitmapToUri(bitmap), bitmap.getWidth(), bitmap.getHeight());
            }
            if (resId != 0) {
                OsmIcon cached = resourceIcons.get(resId);
                if (cached != null) {
                    return cached;
                }
                OsmIcon icon = loadDrawableIcon(resId);
                if (icon != null) {
                    resourceIcons.put(resId, icon);
                }
                return icon;
            }
            return null;
        }

        private OsmIcon loadDrawableIcon(int resId) {
            try {
                Drawable drawable = ContextCompat.getDrawable(ApplicationLoader.applicationContext, resId);
                if (drawable == null) {
                    return null;
                }
                int width = drawable.getIntrinsicWidth();
                int height = drawable.getIntrinsicHeight();
                if (width <= 0 || height <= 0) {
                    width = AndroidUtilities.dp(24);
                    height = AndroidUtilities.dp(24);
                }
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bitmap);
                drawable.setBounds(0, 0, width, height);
                drawable.draw(canvas);
                String uri = bitmapToUri(bitmap);
                bitmap.recycle();
                return new OsmIcon(uri, width, height);
            } catch (Throwable e) {
                FileLog.e(e);
                return null;
            }
        }

        private String bitmapToUri(Bitmap bitmap) {
            ByteArrayOutputStream stream = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
            return "data:image/png;base64," + Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP);
        }

        // ---- circles --------------------------------------------------------

        @Override
        public ICircle addCircle(ICircleOptions circleOptions) {
            OsmCircleOptions options = (OsmCircleOptions) circleOptions;
            OsmCircle circle = new OsmCircle("c" + (nextObjectId++));
            circle.center = options.center != null ? options.center : new LatLng(0, 0);
            circle.radius = options.radius;
            circle.strokeColor = options.strokeColor;
            circle.fillColor = options.fillColor;
            circle.strokeWidth = options.strokeWidth;
            circles.put(circle.id, circle);
            pushCircle(circle, true);
            return circle;
        }

        private void pushCircle(OsmCircle circle, boolean add) {
            String stroke = cssColor(circle.strokeColor);
            String fill = cssColor(circle.fillColor);
            if (add) {
                run("TGM.addCircle('" + circle.id + "'," + num(circle.center.latitude) + "," + num(circle.center.longitude)
                        + "," + num(circle.radius) + ",'" + stroke + "','" + fill + "'," + circle.strokeWidth + ")");
            } else {
                run("TGM.updateCircle('" + circle.id + "'," + num(circle.center.latitude) + "," + num(circle.center.longitude)
                        + "," + num(circle.radius) + ",'" + stroke + "','" + fill + "'," + circle.strokeWidth + ")");
            }
        }

        // ---- my location ----------------------------------------------------

        @Override
        public void setMyLocationEnabled(boolean enabled) {
            myLocationEnabled = enabled;
            if (!enabled) {
                stopLocationUpdates();
                run("TGM.setMyLocation(false)");
                return;
            }
            startLocationUpdates();
            if (lastLocation != null) {
                pushMyLocation(lastLocation);
            }
        }

        private boolean hasLocationPermission() {
            Context context = ApplicationLoader.applicationContext;
            return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }

        private void startLocationUpdates() {
            if (locationUpdatesStarted || !hasLocationPermission()) {
                return;
            }
            try {
                ILocationServiceProvider provider = ApplicationLoader.getLocationServiceProvider();
                if (provider == null) {
                    return;
                }
                if (locationListener == null) {
                    locationListener = this::onLocationChanged;
                }
                ILocationServiceProvider.ILocationRequest request = provider.onCreateLocationRequest();
                request.setPriority(ILocationServiceProvider.PRIORITY_BALANCED_POWER_ACCURACY);
                request.setInterval(3000);
                request.setFastestInterval(1500);
                provider.requestLocationUpdates(request, locationListener);
                locationUpdatesStarted = true;
                provider.getLastLocation(this::onLocationChanged);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }

        private void stopLocationUpdates() {
            if (!locationUpdatesStarted) {
                return;
            }
            try {
                ILocationServiceProvider provider = ApplicationLoader.getLocationServiceProvider();
                if (provider != null && locationListener != null) {
                    provider.removeLocationUpdates(locationListener);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            locationUpdatesStarted = false;
        }

        private void onLocationChanged(Location location) {
            if (location == null) {
                return;
            }
            lastLocation = location;
            if (!myLocationEnabled) {
                return;
            }
            pushMyLocation(location);
        }

        private void pushMyLocation(Location location) {
            run("TGM.setMyLocation(true," + num(location.getLatitude()) + "," + num(location.getLongitude()) + "," + num(Math.max(0, location.getAccuracy())) + ")");
            if (myLocationListener != null) {
                myLocationListener.accept(location);
            }
        }

        // ---- events from the web view ---------------------------------------

        void onJsCameraMove(double lat, double lng, float zoom) {
            updateCameraState(lat, lng, zoom);
            if (onCameraMoveListener != null) {
                onCameraMoveListener.run();
            }
        }

        void onJsCameraIdle(double lat, double lng, float zoom) {
            updateCameraState(lat, lng, zoom);
            if (onCameraIdleListener != null) {
                onCameraIdleListener.run();
            }
        }

        void onJsCameraMoveStarted(int reason) {
            if (onCameraMoveStartedListener != null) {
                onCameraMoveStartedListener.onCameraMoveStarted(reason);
            }
        }

        void onJsMarkerClick(String id) {
            OsmMarker marker = markers.get(id);
            if (marker != null && onMarkerClickListener != null) {
                onMarkerClickListener.onClick(marker);
            }
        }

        void onJsMapLoaded() {
            mapLoaded = true;
            if (onMapLoadedListener != null) {
                onMapLoadedListener.run();
            }
        }

        void shutdown() {
            stopLocationUpdates();
            handler.removeCallbacksAndMessages(null);
        }

        // ---- object implementations -----------------------------------------

        private final class OsmMarker implements IMarker {
            private final String id;
            private LatLng position = new LatLng(0, 0);
            private Object tag;
            private OsmIcon icon;
            private int rotation;
            private float anchorX = 0.5f;
            private float anchorY = 1f;

            private OsmMarker(String id) {
                this.id = id;
            }

            @Override
            public Object getTag() {
                return tag;
            }

            @Override
            public void setTag(Object tag) {
                this.tag = tag;
            }

            @Override
            public LatLng getPosition() {
                return position;
            }

            @Override
            public void setPosition(LatLng latLng) {
                position = latLng;
                pushMarker(this, false);
            }

            @Override
            public void setRotation(int rotation) {
                this.rotation = rotation;
                pushMarker(this, false);
            }

            @Override
            public void setIcon(Bitmap bitmap) {
                icon = resolveIcon(bitmap, 0);
                pushMarker(this, false);
            }

            @Override
            public void setIcon(int resId) {
                icon = resolveIcon(null, resId);
                pushMarker(this, false);
            }

            @Override
            public void remove() {
                markers.remove(id);
                run("TGM.removeMarker('" + id + "')");
            }
        }

        private final class OsmCircle implements ICircle {
            private final String id;
            private LatLng center = new LatLng(0, 0);
            private double radius;
            private int strokeColor = Color.BLACK;
            private int fillColor = Color.TRANSPARENT;
            private int strokeWidth = 2;

            private OsmCircle(String id) {
                this.id = id;
            }

            @Override
            public void setStrokeColor(int color) {
                strokeColor = color;
                pushCircle(this, false);
            }

            @Override
            public void setFillColor(int color) {
                fillColor = color;
                pushCircle(this, false);
            }

            @Override
            public void setRadius(double radius) {
                this.radius = radius;
                pushCircle(this, false);
            }

            @Override
            public double getRadius() {
                return radius;
            }

            @Override
            public void setCenter(LatLng latLng) {
                center = latLng;
                pushCircle(this, false);
            }

            @Override
            public void remove() {
                circles.remove(id);
                run("TGM.removeCircle('" + id + "')");
            }
        }
    }

    public static final class OsmMapView implements IMapView {

        private final OsmMapHost host;
        private final MapWebView webView;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final ArrayList<String> pendingJs = new ArrayList<>();

        private ITouchInterceptor dispatchInterceptor;
        private ITouchInterceptor interceptInterceptor;
        private Runnable onLayoutListener;

        private boolean pageReady;
        private boolean destroyed;
        private boolean resumed = true;

        private OsmMapImpl mapImpl;
        private Consumer<IMap> pendingMapCallback;

        private final class JsBridge {
            @JavascriptInterface
            public void onReady() {
                handler.post(() -> {
                    if (destroyed || pageReady) {
                        return;
                    }
                    pageReady = true;
                    for (String js : pendingJs) {
                        webView.evaluateJavascript(js, null);
                    }
                    pendingJs.clear();
                    if (pendingMapCallback != null) {
                        Consumer<IMap> callback = pendingMapCallback;
                        pendingMapCallback = null;
                        callback.accept(mapImpl);
                    }
                });
            }

            @JavascriptInterface
            public void onMapLoaded() {
                handler.post(() -> {
                    if (!destroyed && mapImpl != null) {
                        mapImpl.onJsMapLoaded();
                    }
                });
            }

            @JavascriptInterface
            public void onCameraMove(double lat, double lng, double zoom) {
                handler.post(() -> {
                    if (!destroyed && mapImpl != null) {
                        mapImpl.onJsCameraMove(lat, lng, (float) zoom);
                    }
                });
            }

            @JavascriptInterface
            public void onCameraIdle(double lat, double lng, double zoom) {
                handler.post(() -> {
                    if (!destroyed && mapImpl != null) {
                        mapImpl.onJsCameraIdle(lat, lng, (float) zoom);
                    }
                });
            }

            @JavascriptInterface
            public void onCameraMoveStarted(int reason) {
                handler.post(() -> {
                    if (!destroyed && mapImpl != null) {
                        mapImpl.onJsCameraMoveStarted(reason);
                    }
                });
            }

            @JavascriptInterface
            public void onMarkerClick(String id) {
                handler.post(() -> {
                    if (!destroyed && mapImpl != null) {
                        mapImpl.onJsMarkerClick(id);
                    }
                });
            }

            @JavascriptInterface
            public void log(String message) {
                FileLog.d("osm-map: " + message);
            }
        }

        OsmMapView(Context context) {
            host = new OsmMapHost(context);
            webView = new MapWebView(context);

            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setAllowFileAccess(true);
            settings.setAllowContentAccess(false);
            settings.setSupportZoom(false);
            settings.setBuiltInZoomControls(false);
            settings.setDisplayZoomControls(false);
            settings.setLoadWithOverviewMode(false);
            settings.setUseWideViewPort(false);
            settings.setMediaPlaybackRequiresUserGesture(true);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            settings.setCacheMode(WebSettings.LOAD_DEFAULT);
            try {
                settings.setUserAgentString(settings.getUserAgentString() + " TelegramLight/13.2");
            } catch (Throwable ignore) {
            }

            webView.setBackgroundColor(Color.TRANSPARENT);
            webView.setVerticalScrollBarEnabled(false);
            webView.setHorizontalScrollBarEnabled(false);
            webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
            webView.setLongClickable(false);
            webView.setHapticFeedbackEnabled(false);
            webView.addJavascriptInterface(new JsBridge(), "TgMap");

            host.addView(webView, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));

            webView.loadUrl("file:///android_asset/osm/map.html");
        }

        void runJs(String js) {
            if (destroyed) {
                return;
            }
            Runnable action = () -> {
                if (destroyed) {
                    return;
                }
                if (!pageReady) {
                    pendingJs.add(js);
                    return;
                }
                try {
                    webView.evaluateJavascript(js, null);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run();
            } else {
                handler.post(action);
            }
        }

        int getWidth() {
            return host.getWidth();
        }

        int getHeight() {
            return host.getHeight();
        }

        @Override
        public View getView() {
            return host;
        }

        @Override
        public void getMapAsync(Consumer<IMap> callback) {
            if (destroyed) {
                return;
            }
            if (mapImpl == null) {
                mapImpl = new OsmMapImpl(this);
            }
            Runnable action = () -> {
                if (destroyed) {
                    return;
                }
                if (pageReady) {
                    callback.accept(mapImpl);
                } else {
                    pendingMapCallback = callback;
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run();
            } else {
                handler.post(action);
            }
        }

        @Override
        public void setOnDispatchTouchEventInterceptor(ITouchInterceptor touchInterceptor) {
            dispatchInterceptor = touchInterceptor;
        }

        @Override
        public void setOnInterceptTouchEventInterceptor(ITouchInterceptor touchInterceptor) {
            interceptInterceptor = touchInterceptor;
        }

        @Override
        public void setOnLayoutListener(Runnable callback) {
            onLayoutListener = callback;
        }

        @Override
        public void onCreate(Bundle savedInstance) {
            // the web view is created with the layout, nothing to restore
        }

        @Override
        public void onResume() {
            if (destroyed) {
                return;
            }
            resumed = true;
            if (webView != null) {
                try {
                    webView.onResume();
                } catch (Throwable ignore) {
                }
            }
        }

        @Override
        public void onPause() {
            if (destroyed) {
                return;
            }
            resumed = false;
            if (webView != null) {
                try {
                    webView.onPause();
                } catch (Throwable ignore) {
                }
            }
        }

        @Override
        public void onLowMemory() {
            if (destroyed) {
                return;
            }
            try {
                webView.freeMemory();
            } catch (Throwable ignore) {
            }
        }

        @Override
        public void onDestroy() {
            if (destroyed) {
                return;
            }
            destroyed = true;
            pendingJs.clear();
            pendingMapCallback = null;
            if (mapImpl != null) {
                mapImpl.shutdown();
            }
            try {
                host.removeView(webView);
                webView.removeJavascriptInterface("TgMap");
                webView.stopLoading();
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }

        private final class OsmMapHost extends android.widget.FrameLayout {
            OsmMapHost(Context context) {
                super(context);
            }

            @Override
            protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                super.onLayout(changed, left, top, right, bottom);
                if (onLayoutListener != null) {
                    onLayoutListener.run();
                }
                if (mapImpl != null && right - left > 0 && bottom - top > 0) {
                    runJs("TGM.invalidate()");
                }
            }
        }

        private final class MapWebView extends WebView {
            MapWebView(Context context) {
                super(context);
            }

            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                if (dispatchInterceptor != null) {
                    return dispatchInterceptor.onInterceptTouchEvent(ev, super::dispatchTouchEvent);
                }
                return super.dispatchTouchEvent(ev);
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (interceptInterceptor != null) {
                    return interceptInterceptor.onInterceptTouchEvent(ev, super::onInterceptTouchEvent);
                }
                return super.onInterceptTouchEvent(ev);
            }
        }
    }

    // ---- option / value types ------------------------------------------------

    private static final class OsmCameraUpdate implements ICameraUpdate {
        LatLng target;
        float zoom;
        boolean hasZoom;
        double south, west, north, east;
        boolean hasBounds;
        int padding;
    }

    private static final class OsmIcon {
        final String uri;
        final int width;
        final int height;

        OsmIcon(String uri, int width, int height) {
            this.uri = uri;
            this.width = width;
            this.height = height;
        }
    }

    private static final class OsmMapStyleOptions implements IMapStyleOptions {
        final boolean dark;

        OsmMapStyleOptions(boolean dark) {
            this.dark = dark;
        }
    }

    private static final class OsmUISettings implements IUISettings {
        @Override
        public void setZoomControlsEnabled(boolean enabled) {
        }

        @Override
        public void setMyLocationButtonEnabled(boolean enabled) {
        }

        @Override
        public void setCompassEnabled(boolean enabled) {
        }
    }

    private static final class OsmMarkerOptions implements IMarkerOptions {
        LatLng position;
        Bitmap bitmap;
        int iconResId;
        float anchorX = 0.5f;
        float anchorY = 1f;
        String title;
        String snippet;
        boolean flat;

        @Override
        public IMarkerOptions position(LatLng latLng) {
            position = latLng;
            return this;
        }

        @Override
        public IMarkerOptions icon(Bitmap bitmap) {
            this.bitmap = bitmap;
            iconResId = 0;
            return this;
        }

        @Override
        public IMarkerOptions icon(int resId) {
            iconResId = resId;
            bitmap = null;
            return this;
        }

        @Override
        public IMarkerOptions anchor(float lat, float lng) {
            anchorX = lat;
            anchorY = lng;
            return this;
        }

        @Override
        public IMarkerOptions title(String title) {
            this.title = title;
            return this;
        }

        @Override
        public IMarkerOptions snippet(String snippet) {
            this.snippet = snippet;
            return this;
        }

        @Override
        public IMarkerOptions flat(boolean flat) {
            this.flat = flat;
            return this;
        }
    }

    private static final class OsmCircleOptions implements ICircleOptions {
        LatLng center;
        double radius;
        int strokeColor = Color.BLACK;
        int fillColor = Color.TRANSPARENT;
        int strokeWidth = 2;

        @Override
        public ICircleOptions center(LatLng latLng) {
            center = latLng;
            return this;
        }

        @Override
        public ICircleOptions radius(double radius) {
            this.radius = radius;
            return this;
        }

        @Override
        public ICircleOptions strokeColor(int color) {
            strokeColor = color;
            return this;
        }

        @Override
        public ICircleOptions fillColor(int color) {
            fillColor = color;
            return this;
        }

        @Override
        public ICircleOptions strokePattern(List<PatternItem> patternItems) {
            return this;
        }

        @Override
        public ICircleOptions strokeWidth(int width) {
            strokeWidth = width;
            return this;
        }
    }

    private static final class OsmLatLngBoundsBuilder implements ILatLngBoundsBuilder {
        double south = Double.MAX_VALUE, west = Double.MAX_VALUE, north = -Double.MAX_VALUE, east = -Double.MAX_VALUE;

        @Override
        public ILatLngBoundsBuilder include(LatLng latLng) {
            south = Math.min(south, latLng.latitude);
            north = Math.max(north, latLng.latitude);
            west = Math.min(west, latLng.longitude);
            east = Math.max(east, latLng.longitude);
            return this;
        }

        @Override
        public ILatLngBounds build() {
            if (south > north) {
                south = north = 0;
            }
            if (west > east) {
                west = east = 0;
            }
            return new OsmLatLngBounds(south, west, north, east);
        }
    }

    private static final class OsmLatLngBounds implements ILatLngBounds {
        final double south, west, north, east;

        OsmLatLngBounds(double south, double west, double north, double east) {
            this.south = south;
            this.west = west;
            this.north = north;
            this.east = east;
        }

        @Override
        public LatLng getCenter() {
            return new LatLng((south + north) / 2.0, (west + east) / 2.0);
        }
    }
}

/*
 * Leaflet bridge used by OsmMapsProvider.
 * Java calls window.TGM.*; Leaflet events call back into the "TgMap" JS interface.
 */
(function () {
    'use strict';

    var bridge = window.TgMap || null;

    function call(name) {
        if (!bridge) return;
        var fn = bridge[name];
        if (typeof fn !== 'function') return;
        try {
            fn.apply(bridge, Array.prototype.slice.call(arguments, 1));
        } catch (e) {
            /* the Java side can be gone while the page is tearing down */
        }
    }

    var map = L.map('map', {
        zoomControl: false,
        attributionControl: true,
        inertia: true,
        worldCopyJump: true,
        zoomAnimation: true,
        fadeAnimation: true,
        markerZoomAnimation: true,
        tap: false
    });

    var osm = L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
        maxZoom: 19,
        maxNativeZoom: 19,
        attribution: '&copy; OpenStreetMap'
    });
    var satellite = L.tileLayer('https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}', {
        maxZoom: 19,
        maxNativeZoom: 19,
        attribution: '&copy; Esri'
    });
    var satelliteLabels = L.tileLayer('https://server.arcgisonline.com/ArcGIS/rest/services/Reference/World_Boundaries_and_Places/MapServer/tile/{z}/{y}/{x}', {
        maxZoom: 19,
        maxNativeZoom: 19
    });

    var currentLayer = osm.addTo(map);
    var padding = {l: 0, t: 0, r: 0, b: 0};
    var programmatic = false;
    var mapLoaded = false;
    var markers = {};
    var circles = {};
    var myDot = null;
    var myAccuracy = null;

    map.setView([20.659322, -11.40625], 3, {animate: false});

    function pushCamera() {
        var c = map.getCenter();
        return [c.lat, c.lng, map.getZoom()];
    }

    map.on('move', function () {
        var p = pushCamera();
        call('onCameraMove', p[0], p[1], p[2]);
    });

    map.on('dragstart', function () {
        if (!programmatic) call('onCameraMoveStarted', 1);
    });

    map.on('zoomstart', function () {
        if (!programmatic) call('onCameraMoveStarted', 1);
    });

    map.on('moveend', function () {
        var p = pushCamera();
        call('onCameraIdle', p[0], p[1], p[2]);
        programmatic = false;
    });

    map.whenReady(function () {
        call('onReady');
        map.invalidateSize();
        setTimeout(function () { map.invalidateSize(); }, 120);
        setTimeout(function () { map.invalidateSize(); }, 500);
    });

    map.once('tilesloaded', function () {
        if (!mapLoaded) {
            mapLoaded = true;
            call('onMapLoaded');
        }
    });

    // never leave the loading spinner on screen if tiles are slow or offline
    setTimeout(function () {
        if (!mapLoaded) {
            mapLoaded = true;
            call('onMapLoaded');
        }
    }, 1800);

    window.addEventListener('resize', function () {
        map.invalidateSize();
    });

    function applyPadding(animate) {
        var dx = (padding.l - padding.r) / 2;
        var dy = (padding.b - padding.t) / 2;
        if (dx !== 0 || dy !== 0) {
            map.panBy([dx, dy], {animate: !!animate});
        }
    }

    function iconFor(url, w, h, ax, ay, rot) {
        return L.divIcon({
            className: 'tgm-icon',
            html: '<img src="' + url + '" style="width:' + w + 'px;height:' + h + 'px;transform:rotate(' + (rot || 0) + 'deg)">',
            iconSize: [w, h],
            iconAnchor: [ax, ay]
        });
    }

    function setMyLocation(enabled, lat, lng, accuracy) {
        if (!enabled) {
            if (myDot) { map.removeLayer(myDot); myDot = null; }
            if (myAccuracy) { map.removeLayer(myAccuracy); myAccuracy = null; }
            return;
        }
        if (lat === null || lat === undefined || isNaN(lat)) return;
        if (!myAccuracy) {
            myAccuracy = L.circle([lat, lng], {
                radius: accuracy || 0,
                color: '#2f7cf6',
                weight: 1,
                opacity: 0.35,
                fillColor: '#2f7cf6',
                fillOpacity: 0.12,
                interactive: false
            }).addTo(map);
        } else {
            myAccuracy.setLatLng([lat, lng]);
            myAccuracy.setRadius(accuracy || 0);
        }
        if (!myDot) {
            myDot = L.circleMarker([lat, lng], {
                radius: 7,
                color: '#ffffff',
                weight: 2,
                fillColor: '#2f7cf6',
                fillOpacity: 1,
                interactive: false
            }).addTo(map);
        } else {
            myDot.setLatLng([lat, lng]);
        }
    }

    window.TGM = {
        setView: function (lat, lng, zoom, animate) {
            programmatic = true;
            var opts = {animate: !!animate, duration: animate ? 0.25 : 0};
            if (zoom === null || zoom === undefined || isNaN(zoom)) {
                map.setView([lat, lng], map.getZoom(), opts);
            } else {
                map.setView([lat, lng], zoom, opts);
            }
            if (!animate) applyPadding(false);
            setTimeout(function () { programmatic = false; }, 450);
        },
        fitBounds: function (south, west, north, east, pl, pt, pr, pb, animate) {
            programmatic = true;
            map.fitBounds([[south, west], [north, east]], {
                paddingTopLeft: [pl, pt],
                paddingBottomRight: [pr, pb],
                animate: !!animate,
                duration: animate ? 0.25 : 0
            });
            setTimeout(function () { programmatic = false; }, 450);
        },
        setPadding: function (l, t, r, b) {
            padding.l = l;
            padding.t = t;
            padding.r = r;
            padding.b = b;
        },
        setMapType: function (type) {
            document.body.classList.toggle('satellite', type === 1 || type === 2);
            if (currentLayer) map.removeLayer(currentLayer);
            if (type === 1) {
                currentLayer = satellite;
            } else if (type === 2) {
                currentLayer = L.layerGroup([satellite, satelliteLabels]);
            } else {
                currentLayer = osm;
            }
            currentLayer.addTo(map);
        },
        setDark: function (dark) {
            document.body.classList.toggle('dark', !!dark);
        },
        addMarker: function (id, lat, lng, url, w, h, ax, ay, rot) {
            var marker = L.marker([lat, lng], {
                icon: iconFor(url, w, h, ax, ay, rot),
                keyboard: false,
                riseOnHover: false,
                autoPanOnFocus: false
            });
            marker.on('click', function () { call('onMarkerClick', id); });
            marker.addTo(map);
            markers[id] = {m: marker, url: url, w: w, h: h, ax: ax, ay: ay, rot: rot || 0};
        },
        updateMarker: function (id, lat, lng, url, w, h, ax, ay, rot) {
            var o = markers[id];
            if (!o) return;
            o.m.setLatLng([lat, lng]);
            if (url !== null && url !== undefined) {
                o.url = url; o.w = w; o.h = h; o.ax = ax; o.ay = ay; o.rot = rot || 0;
                o.m.setIcon(iconFor(url, w, h, ax, ay, rot));
            } else if (rot !== null && rot !== undefined && rot !== o.rot) {
                o.rot = rot;
                o.m.setIcon(iconFor(o.url, o.w, o.h, o.ax, o.ay, rot));
            }
        },
        removeMarker: function (id) {
            var o = markers[id];
            if (!o) return;
            map.removeLayer(o.m);
            delete markers[id];
        },
        addCircle: function (id, lat, lng, radius, stroke, fill, width) {
            circles[id] = L.circle([lat, lng], {
                radius: radius,
                color: stroke,
                fillColor: fill,
                fillOpacity: 1,
                weight: width,
                dashArray: '8,8'
            }).addTo(map);
        },
        updateCircle: function (id, lat, lng, radius, stroke, fill, width) {
            var c = circles[id];
            if (!c) return;
            c.setLatLng([lat, lng]);
            c.setRadius(radius);
            if (stroke !== null) c.setStyle({color: stroke});
            if (fill !== null) c.setStyle({fillColor: fill});
            if (width > 0) c.setStyle({weight: width});
        },
        removeCircle: function (id) {
            var c = circles[id];
            if (!c) return;
            map.removeLayer(c);
            delete circles[id];
        },
        setMyLocation: setMyLocation,
        invalidate: function () {
            map.invalidateSize();
        }
    };

    call('onReady');
})();

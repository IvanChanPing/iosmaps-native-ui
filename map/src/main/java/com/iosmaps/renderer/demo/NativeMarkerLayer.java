package com.iosmaps.renderer.demo;

import android.content.Context;
import android.graphics.Bitmap;

import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Purpose: UI-owned browse pin/preview model and stable public Marker/Polyline handles.
 * Invocation: NativeMapHost owns this nondrawing View facade; app artwork/animation callers are unchanged.
 * Contract: UI thread setters coalesce one immutable browse publication through NativeMapView. Map, navigation,
 * browse pins/lines and blue location bitmap draw in the same GL frame. Published bitmaps are never recycled.
 * Visual: default upright billboards with screen sway, or bitmap-sized ground discs; anchors and alpha retained;
 * lines below markers, then stable zIndex/insertion order within each category. Height remains z=0.
 * Hit testing: the frame's exact quads/segments, stable handle IDs and current UI eligibility; alpha-zero markers
 * remain clickable. Info-window API still stores/logs its flag only. Surface-height attachment is deferred.
 * Verification: literal-patch, syntax and geometry checks; device drawing/taps are separate acceptance work.
 */
public final class NativeMarkerLayer extends View {
    public interface MarkerClickListener { boolean onMarkerClick(Marker marker); }

    /** Geometry only: BILLBOARD retains screen-space artwork; GROUND_DISC attaches its bitmap to z=0.
     * The app keeps artwork, physical-pixel size, position, permissions and lifecycle ownership. */
    public enum Geometry { BILLBOARD, GROUND_DISC }

    public static final class Marker {
        private final NativeMarkerLayer layer;
        private final long seq;
        private double lat, lng;
        private Bitmap icon, occludedIcon;
        private Geometry geometry = Geometry.BILLBOARD;
        private float anchorX = 0.5f, anchorY = 1f, alpha = 1f, rotation, zIndex;
        private boolean visible = true, clickable = true, infoWindow, removed;
        private Object tag;
        private String title;

        private Marker(NativeMarkerLayer layer, long seq, double lat, double lng, Bitmap icon) {
            this.layer = layer; this.seq = seq; this.lat = lat; this.lng = lng; this.icon = icon;
        }
        public double getLatitude() { return lat; }
        public double getLongitude() { return lng; }
        public void setPosition(double lat, double lng) { this.lat = lat; this.lng = lng; layer.changed(false); }
        public Bitmap getIcon() { return icon; }
        public void setIcon(Bitmap icon) { this.icon = icon; layer.changed(false); }
        /** Optional same-size/anchor artwork behind buildings. UI publication freezes it exactly like icon.
         * Null preserves always-on-top rendering; the layer never recycles published normal or hidden pixels. */
        public Bitmap getOccludedIcon() { return occludedIcon; }
        public void setOccludedIcon(Bitmap icon) { occludedIcon = icon; layer.changed(false); }
        /** UI-thread geometry publication; ground corners use bitmap pixels / frame unit, with no screen sway.
         * Verification: literal-patch and projection arithmetic checks; this setter owns no location state. */
        public Geometry getGeometry() { return geometry; }
        public void setGeometry(Geometry value) {
            geometry = java.util.Objects.requireNonNull(value, "geometry"); layer.changed(false);
        }
        public void setAnchor(float x, float y) { anchorX = x; anchorY = y; layer.changed(false); }
        public float getAnchorX() { return anchorX; }
        public float getAnchorY() { return anchorY; }
        public float getAlpha() { return alpha; }
        public void setAlpha(float a) { alpha = Math.max(0f, Math.min(1f, a)); layer.changed(false); }
        public float getRotation() { return rotation; }
        public void setRotation(float degrees) { rotation = degrees; layer.changed(false); }
        public float getZIndex() { return zIndex; }
        public void setZIndex(float z) { zIndex = z; layer.changed(true); }
        public boolean isVisible() { return visible; }
        public void setVisible(boolean v) { visible = v; layer.changed(false); }
        /** My Location artwork draws normally but never intercepts pin/route taps.
         * Existing markers remain clickable by default; hit() alone consults this flag. */
        public boolean isClickable() { return clickable; }
        public void setClickable(boolean c) { clickable = c; layer.changed(false); }
        public Object getTag() { return tag; }
        public void setTag(Object t) { tag = t; }
        public String getTitle() { return title; }
        public void setTitle(String t) { title = t; }
        public void showInfoWindow() { infoWindow = true; DiagLog.log("marker infoWindow show title=" + title + " (not drawn: iOS title look not yet from REA)"); }
        public void hideInfoWindow() { infoWindow = false; }
        public boolean isInfoWindowShown() { return infoWindow; }
        public boolean isRemoved() { return removed; }
        public void remove() {
            if (removed) return;
            removed = true; infoWindow = false;
            layer.markers.remove(this); layer.changed(false);
        }
    }

    private final NativeMapView map;
    /**
     * App-owned Directions preview casing/stroke handles; immutable geometry is published to the browse GL channel.
     * Contract (Google Polyline semantics the app relies on): geometry replaced per
     * reveal frame via setPoints; colour ARGB; width in screen pixels; round caps and joins; zIndex then insertion
     * order; all polylines draw BELOW all markers (Google draws markers above other overlays); invisible lines are
     * neither drawn nor hit. Points behind the camera/horizon break the path rather than joining across.
     */
    public interface PolylineClickListener { void onPolylineClick(Polyline line); }

    public static final class Polyline {
        private final NativeMarkerLayer layer;
        private final long seq;
        private double[] ll = new double[0];   // lat0,lng0,lat1,lng1,...
        private int color = 0xFF000000;
        private float width = 10f, zIndex;
        private boolean visible = true, clickable, removed;
        private Object tag;

        private Polyline(NativeMarkerLayer layer, long seq) { this.layer = layer; this.seq = seq; }
        /** Copies the points; {lat, lng} pairs. */
        public void setPoints(List<double[]> points) {
            double[] next = new double[points.size() * 2];
            for (int i = 0; i < points.size(); i++) { double[] p = points.get(i); next[2 * i] = p[0]; next[2 * i + 1] = p[1]; }
            ll = next; layer.changed(false);
        }
        public int getPointCount() { return ll.length / 2; }
        public int getColor() { return color; }
        public void setColor(int argb) { color = argb; layer.changed(false); }
        public float getWidth() { return width; }
        public void setWidth(float px) { width = px; layer.changed(false); }
        public float getZIndex() { return zIndex; }
        public void setZIndex(float z) { zIndex = z; layer.changed(true); }
        public boolean isVisible() { return visible; }
        public void setVisible(boolean v) { visible = v; layer.changed(false); }
        public boolean isClickable() { return clickable; }
        public void setClickable(boolean c) { clickable = c; layer.changed(false); }
        public Object getTag() { return tag; }
        public void setTag(Object t) { tag = t; }
        public boolean isRemoved() { return removed; }
        public void remove() {
            if (removed) return;
            removed = true; layer.polylines.remove(this); layer.changed(false);
        }
    }

    private final List<Polyline> polylines = new ArrayList<>();

    private static final Comparator<Polyline> LINE_ORDER = (a, b) -> {
        int z = Float.compare(a.zIndex, b.zIndex);
        return z != 0 ? z : Long.compare(a.seq, b.seq);
    };

    public Polyline addPolyline(List<double[]> points) {
        Polyline p = new Polyline(this, nextSeq++);
        p.setPoints(points);
        polylines.add(p);
        changed(true);
        return p;
    }

    /** Purpose: compatibility helpers for package callers; use one published frame, never the mutable camera.
     * NativeMapHost uses pick() below to request a fresh frame for confirmed taps. */
    Polyline hitPolyline(float x, float y) {
        NavGlLayer.HitFrame frame = map.browseHitFrame();
        return frame == null ? null : resolveLine(frame, x, y);
    }

    /** False from nav start (incl. the 0.45 s fade-out) until End Route: hidden or fading pins/lines are not tappable. */
    private boolean tappable = true;
    void setTappable(boolean t) {
        if (tappable == t) return;
        tappable = t; pickTicket++; changed(false);
    }

    private final List<Marker> markers = new ArrayList<>();

    private long nextSeq;
    private boolean sortDirty;
    private static final Comparator<Marker> ORDER = (a, b) -> {
        int z = Float.compare(a.zIndex, b.zIndex);
        return z != 0 ? z : Long.compare(a.seq, b.seq);
    };

    NativeMarkerLayer(Context context, NativeMapView map) {
        super(context);
        this.map = map;
        setWillNotDraw(true);
    }

    /** Adds a visible, opaque marker anchored at the bottom centre (Google MarkerOptions defaults). */
    public Marker addMarker(double lat, double lng, Bitmap icon) {
        Marker m = new Marker(this, nextSeq++, lat, lng, icon);
        markers.add(m);
        changed(true);
        return m;
    }

    public int size() { return markers.size(); }

    private boolean publicationPending, released;
    private long revision, publishedRevision = -1, pickTicket;
    private final IdentityHashMap<Bitmap, Frozen> frozen = new IdentityHashMap<>();
    private static final class Frozen {
        final int generation;
        final Bitmap image;
        Frozen(int generation, Bitmap image) { this.generation = generation; this.image = image; }
    }
    private final Runnable publishStep = () -> { publicationPending = false; publishNow(); };

    /** Purpose: freeze one UI-frame's setter burst, including stationary-map artwork/alpha updates.
     * Invocation: all handle setters, host fade and visibility/tappability changes.
     * Contract: post on the ATTACHED map, not this unattached facade; latest-only immutable publication.
     * No GL names, recycling or camera projection on UI. Verification: setter/caller and lifecycle review. */
    private void changed(boolean reorder) {
        if (map == null || released) return; // View construction can invoke overridden properties before map is assigned
        if (reorder) sortDirty = true;
        revision++;
        if (!publicationPending) { publicationPending = true; map.postOnAnimation(publishStep); }
    }

    /** Camera motion already wakes GL and reprojects the retained browse list with that frame's matrix. */
    void onCamera() { }

    @Override public void setAlpha(float alpha) { super.setAlpha(alpha); changed(false); }
    @Override public void setVisibility(int visibility) {
        int old = getVisibility();
        super.setVisibility(visibility);
        if (old != visibility) { pickTicket++; changed(false); }
    }

    private Bitmap freeze(Bitmap source, IdentityHashMap<Bitmap, Frozen> live) {
        if (source == null || source.isRecycled()) return null;
        if (!source.isMutable() && source.getConfig() != Bitmap.Config.HARDWARE) return source;
        int generation = source.getGenerationId();
        Frozen value = frozen.get(source);
        if (value == null || value.generation != generation)
            value = new Frozen(generation, source.copy(Bitmap.Config.ARGB_8888, false));
        if (value.image == null) throw new IllegalStateException("Cannot snapshot browse artwork");
        live.put(source, value);
        return value.image;
    }

    private static double longitude(double lng) { return ((lng + 180.0) % 360.0 + 360.0) % 360.0 - 180.0; }

    /** Geographic data stays geographic until GL captures the map frame. Width/anchors are physical pixels. */
    // Paint.setAlpha used the same 8-bit per-marker opacity; group opacity remains independent.
    private void publishNow() {
        if (released) return;
        map.removeCallbacks(publishStep); publicationPending = false;
        ArrayList<NavGlLayer.Item> items = new ArrayList<>();
        IdentityHashMap<Bitmap, Frozen> live = new IdentityHashMap<>();
        boolean enabled = getVisibility() == VISIBLE;
        if (enabled) {
            Collections.sort(polylines, LINE_ORDER);
            for (Polyline p : polylines) {
                if (p.removed || !p.visible || p.ll.length < 4 || !Float.isFinite(p.width) || p.width < 0 || !Float.isFinite(p.zIndex)) continue;
                // Invalid input is a path break; finite longitudes use the same nearest-world-copy policy as pins.
                double[] ll = p.ll.clone();
                for (int i = 0; i < ll.length; i += 2)
                    if (Double.isFinite(ll[i + 1])) ll[i + 1] = longitude(ll[i + 1]);
                NavGlLayer.Polyline geometry = new NavGlLayer.Polyline(ll);
                items.add(new NavGlLayer.Line(geometry, 0, geometry.size(), p.color, p.width, 0, 0, 0,
                        p.seq + 1, p.clickable));
            }
            if (sortDirty) { Collections.sort(markers, ORDER); sortDirty = false; }
            for (Marker m : markers) {
                if (m.removed || !m.visible || !Double.isFinite(m.lat) || !Double.isFinite(m.lng)
                        || !Float.isFinite(m.anchorX) || !Float.isFinite(m.anchorY) || !Float.isFinite(m.alpha)
                        || !Float.isFinite(m.rotation) || !Float.isFinite(m.zIndex)) continue;
                Bitmap image = freeze(m.icon, live);
                if (image == null) continue;
                items.add(new NavGlLayer.Marker(image, m.lat, longitude(m.lng), m.anchorX, m.anchorY,
                        Math.round(m.alpha * 255f) / 255f, m.rotation, m.seq + 1, m.clickable,
                        m.geometry == Geometry.GROUND_DISC, freeze(m.occludedIcon, live)));
            }
        }
        frozen.clear(); frozen.putAll(live); // bound defensive snapshots to live artwork, not historical frames
        publishedRevision = revision;
        float alpha = Float.isFinite(getAlpha()) ? Math.max(0, Math.min(1, getAlpha())) : 0;
        map.setBrowseDrawList(new NavGlLayer.DrawList(enabled, items, alpha, tappable, publishedRevision));
    }

    interface PickCallback { void onPick(Marker marker, Polyline line); }

    /** Purpose: resolve a confirmed tap from a newly requested GL draw, then dispatch the original handle on UI.
     * Invocation: host's confirmed-single-tap path. Contract: one latest request; changed lists request another
     * frame rather than project a newer mutable camera. Nav/visibility/release invalidates old callbacks.
     * Resize invalidates the tap's coordinate space. A draw completion is explicitly not a presentation fence.
     * Verification: frame-generation/source and hit arithmetic checks; device click-path acceptance is separate. */
    void pick(float x, float y, PickCallback callback) {
        final long ticket = ++pickTicket;
        if (released || !tappable || getVisibility() != VISIBLE) { callback.onPick(null, null); return; }
        publishNow();
        final int viewW = map.getWidth(), viewH = map.getHeight();
        map.requestBrowseHit(frame -> {
            if (released || ticket != pickTicket) return;
            if (map.getWidth() != viewW || map.getHeight() != viewH) return;
            if (publicationPending || frame.generation != publishedRevision) { pick(x, y, callback); return; }
            float sx = x * frame.frame.width / viewW, sy = y * frame.frame.height / viewH;
            Marker marker = resolveMarker(frame, sx, sy);
            Polyline line = marker == null ? resolveLine(frame, sx, sy) : null;
            NavGlLayer.trace("markerHit draw=" + frame.frame.id + " scene=" + frame.frame.scene.id
                    + " surface=" + frame.frame.surface + " browseGen=" + frame.generation
                    + " id=" + (marker != null ? marker.seq + 1 : line != null ? line.seq + 1 : 0));
            callback.onPick(marker, line);
        });
    }

    private Marker resolveMarker(NavGlLayer.HitFrame frame, float x, float y) {
        if (!frame.tappable || !tappable || getVisibility() != VISIBLE) return null;
        for (int i = frame.hits.size() - 1; i >= 0; i--) {
            NavGlLayer.Hit h = frame.hits.get(i);
            if (!h.marker || !h.contains(x, y, 0)) continue;
            for (Marker m : markers)
                if (m.seq + 1 == h.id && !m.removed && m.visible && m.clickable) return m;
        }
        return null;
    }

    private Polyline resolveLine(NavGlLayer.HitFrame frame, float x, float y) {
        if (!frame.tappable || !tappable || getVisibility() != VISIBLE) return null;
        float scale = Math.max(frame.frame.width / (float) Math.max(1, map.getWidth()),
                frame.frame.height / (float) Math.max(1, map.getHeight()));
        float slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop() * scale;
        for (int i = frame.hits.size() - 1; i >= 0; i--) {
            NavGlLayer.Hit h = frame.hits.get(i);
            if (h.marker || !h.contains(x, y, slop)) continue;
            for (Polyline p : polylines)
                if (p.seq + 1 == h.id && !p.removed && p.visible && p.clickable) return p;
        }
        return null;
    }

    /** Compatibility helper; confirmed host taps use pick() so a pending frame is never guessed. */
    Marker hit(float x, float y) {
        NavGlLayer.HitFrame frame = map.browseHitFrame();
        return frame == null ? null : resolveMarker(frame, x, y);
    }

    void cancelPick() { pickTicket++; map.cancelBrowseHit(); }

    /** Stop only this publisher; navigation retains its independently owned draw list. */
    void release() {
        cancelPick();
        released = true; map.removeCallbacks(publishStep); publicationPending = false;
        frozen.clear();
        map.setBrowseDrawList(new NavGlLayer.DrawList(false, Collections.emptyList(), 0f, false, ++revision));
    }
}

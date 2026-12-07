package com.iosmaps.renderer.demo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Purpose: app-owned browse markers (search results, marked pin, favourites, Home/Work, route time labels) on the
 * native map, with the per-marker state the iosmaps-rea UI animates: position, bitmap, anchor, alpha, screen
 * rotation, z order, visibility, tag/title and hit testing.
 *
 * Why a View and not NavGlLayer (slice 2, 2026-12-07): NativeMapView has ONE NavGlLayer draw list and NavMapOverlay
 * already publishes it (it replaces the whole list on every nav update); NavGlLayer.Marker also has no alpha or
 * free screen rotation, and NativeMapView is final, so a second GL list would mean editing renderer-core (kept
 * byte-identical to upstream). This layer instead uses the same pattern as NavMapOverlay's own Canvas mode
 * (NAV_GL_LAYER=0): project every marker with NativeMapView.latLngToScreen and redraw on each camera publication.
 *
 * Invocation: NativeMapHost adds it above the map and below NavMapOverlay, invalidates it from onCameraPublished,
 * and asks hit() on a confirmed single tap before the map tap listener.
 * Contract: UI thread only. Bitmaps are drawn at their pixel size (density ignored, like Google fromBitmap) and are
 * never recycled by the layer. Marker rotation = clockwise degrees in screen space around the anchor (Google flat=false
 * semantics, which ResultPinMotion's captured sway uses). Invisible or removed markers are neither drawn nor hit;
 * alpha 0 markers are still hit (Google semantics; callers clear tags on retiring pins). Order = zIndex, then insertion.
 * Info window: only a flag is stored and logged; the iOS presentation of the selected-pin title is not yet read from
 * REA, so nothing is drawn for it (journal open item).
 * Known limit: a View redraws on the UI frame after the GL camera frame, so pins can trail the map by up to one frame
 * while panning (same as NavMapOverlay Canvas mode). Verification: javac/CI only; on-device drawing UNVERIFIED.
 */
public final class NativeMarkerLayer extends View {
    public interface MarkerClickListener { boolean onMarkerClick(Marker marker); }

    public static final class Marker {
        private final NativeMarkerLayer layer;
        private final long seq;
        private double lat, lng;
        private Bitmap icon;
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
        public void setClickable(boolean c) { clickable = c; }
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
     * Slice 3a (2026-12-07): app-owned route polyline (Directions preview casing + stroke). Same reason as markers for
     * living here instead of NavGlLayer. Contract (Google Polyline semantics the app relies on): geometry replaced per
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
        public void setClickable(boolean c) { clickable = c; }
        public Object getTag() { return tag; }
        public void setTag(Object t) { tag = t; }
        public boolean isRemoved() { return removed; }
        public void remove() {
            if (removed) return;
            removed = true; layer.polylines.remove(this); layer.changed(false);
        }
    }

    private final List<Polyline> polylines = new ArrayList<>();
    private final Path path = new Path();
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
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

    private void drawPolylines(Canvas c) {
        if (polylines.isEmpty()) return;
        Collections.sort(polylines, LINE_ORDER);
        for (Polyline l : polylines) {
            if (!l.visible || l.ll.length < 4 || (l.color >>> 24) == 0 || !(l.width > 0f)) continue;
            path.rewind();
            boolean open = false;
            for (int i = 0; i < l.ll.length; i += 2) {
                if (!map.latLngToScreen(l.ll[i], l.ll[i + 1], xy) || !Float.isFinite(xy[0]) || !Float.isFinite(xy[1])) { open = false; continue; }
                if (open) path.lineTo(xy[0], xy[1]); else { path.moveTo(xy[0], xy[1]); open = true; }
            }
            stroke.setColor(l.color); stroke.setStrokeWidth(l.width);
            c.drawPath(path, stroke);
        }
    }

    /** Topmost visible clickable polyline within half its width plus the touch slop of (x, y), or null. */
    Polyline hitPolyline(float x, float y) {
        if (polylines.isEmpty() || !tappable || getVisibility() != VISIBLE) return null;   // nav (fading or hidden): not tappable
        Collections.sort(polylines, LINE_ORDER);
        float slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
        for (int k = polylines.size() - 1; k >= 0; k--) {
            Polyline l = polylines.get(k);
            if (!l.visible || !l.clickable || l.ll.length < 4) continue;
            double tol = l.width / 2f + slop, best = Double.POSITIVE_INFINITY;
            float px = 0, py = 0; boolean have = false;
            for (int i = 0; i < l.ll.length; i += 2) {
                if (!map.latLngToScreen(l.ll[i], l.ll[i + 1], xy)) { have = false; continue; }
                if (have) best = Math.min(best, segmentDistance(x, y, px, py, xy[0], xy[1]));
                px = xy[0]; py = xy[1]; have = true;
            }
            if (best <= tol) return l;
        }
        return null;
    }

    private static double segmentDistance(float x, float y, float ax, float ay, float bx, float by) {
        double dx = bx - ax, dy = by - ay, len = dx * dx + dy * dy;
        double t = len == 0 ? 0 : Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy) / len));
        double cx = ax + t * dx - x, cy = ay + t * dy - y;
        return Math.sqrt(cx * cx + cy * cy);
    }

    /** False from nav start (incl. the 0.45 s fade-out) until End Route: hidden or fading pins/lines are not tappable. */
    private boolean tappable = true;
    void setTappable(boolean t) { tappable = t; }

    private final List<Marker> markers = new ArrayList<>();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final RectF dst = new RectF();
    private final float[] xy = new float[2];
    private long nextSeq;
    private boolean sortDirty;
    private static final Comparator<Marker> ORDER = (a, b) -> {
        int z = Float.compare(a.zIndex, b.zIndex);
        return z != 0 ? z : Long.compare(a.seq, b.seq);
    };

    NativeMarkerLayer(Context context, NativeMapView map) {
        super(context);
        this.map = map;
        setWillNotDraw(false);
        stroke.setStyle(Paint.Style.STROKE); stroke.setStrokeCap(Paint.Cap.ROUND); stroke.setStrokeJoin(Paint.Join.ROUND);
    }

    /** Adds a visible, opaque marker anchored at the bottom centre (Google MarkerOptions defaults). */
    public Marker addMarker(double lat, double lng, Bitmap icon) {
        Marker m = new Marker(this, nextSeq++, lat, lng, icon);
        markers.add(m);
        changed(true);
        return m;
    }

    public int size() { return markers.size(); }

    private void changed(boolean reorder) { if (reorder) sortDirty = true; postInvalidateOnAnimation(); }

    /** Camera moved: every marker must be re-projected on the next frame. */
    void onCamera() { postInvalidateOnAnimation(); }

    @Override protected void onDraw(Canvas c) {
        drawPolylines(c);   // slice 3a: every polyline below every marker
        if (markers.isEmpty()) return;
        if (sortDirty) { Collections.sort(markers, ORDER); sortDirty = false; }
        for (Marker m : markers) {
            if (!m.visible || m.icon == null || m.icon.isRecycled() || m.alpha <= 0f) continue;
            if (!map.latLngToScreen(m.lat, m.lng, xy) || !Float.isFinite(xy[0]) || !Float.isFinite(xy[1])) continue;
            float w = m.icon.getWidth(), h = m.icon.getHeight();
            dst.set(-m.anchorX * w, -m.anchorY * h, (1f - m.anchorX) * w, (1f - m.anchorY) * h);
            int save = c.save();
            c.translate(xy[0], xy[1]);
            if (m.rotation != 0f) c.rotate(m.rotation);
            paint.setAlpha(Math.round(m.alpha * 255f));
            c.drawBitmap(m.icon, null, dst, paint);
            c.restoreToCount(save);
        }
    }

    /** Topmost visible marker whose rotated bitmap box contains (x, y), or null. */
    Marker hit(float x, float y) {
        if (!tappable || getVisibility() != VISIBLE) return null;   // nav (fading or hidden, host attachLive): not tappable
        if (sortDirty) { Collections.sort(markers, ORDER); sortDirty = false; }
        for (int i = markers.size() - 1; i >= 0; i--) {
            Marker m = markers.get(i);
            if (!m.visible || !m.clickable || m.icon == null) continue;
            if (!map.latLngToScreen(m.lat, m.lng, xy)) continue;
            double dx = x - xy[0], dy = y - xy[1];
            double r = Math.toRadians(-m.rotation), cos = Math.cos(r), sin = Math.sin(r);
            double lx = dx * cos - dy * sin, ly = dx * sin + dy * cos;
            float w = m.icon.getWidth(), h = m.icon.getHeight();
            if (lx >= -m.anchorX * w && lx <= (1f - m.anchorX) * w && ly >= -m.anchorY * h && ly <= (1f - m.anchorY) * h) return m;
        }
        return null;
    }
}

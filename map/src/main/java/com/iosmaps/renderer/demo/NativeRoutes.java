package com.iosmaps.renderer.demo;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Purpose (slice 5d, user 2026-12-07 "It should definitely match the route you picked"): the app's Directions DRIVE
 * previews and the native live trip use the SAME route objects. Previews come from the native route service
 * (NavRoute.fetch -> AppleDirections -> iOS Maps' directions.arpc), and GO hands the exact picked route to the trip
 * (NativeMapHost.startNavigation with routes + index -> NavSession.startWithRoutes), so the driven line, steps and
 * voice are the previewed ones, not a second independent request.
 * Invocation: app Directions (Drive) on a worker-backed fetch; results are delivered on the main thread.
 * Contract: Option values are immutable copies for UI use; the underlying NavRoute stays package-private and is only
 * handed back to the native session. Errors arrive as onError(reason) — never an empty silent success.
 * Verification: javac/CI only; live route request and on-device trip UNVERIFIED.
 */
public final class NativeRoutes {
    private NativeRoutes() {}

    /** One previewed drive route. points are {lat, lng}; label e.g. "Fastest"; name e.g. "Bay Bridge" (may be null). */
    public static final class Option {
        public final long seconds;
        public final int meters;
        public final String name, label;
        public final List<double[]> points;
        public final int steps;
        final NavRoute route;

        private Option(NavRoute r) {
            route = r;
            seconds = r.expectedTimeSec;
            meters = (int) Math.round(r.distanceMeters);
            name = r.name; label = r.label;
            List<double[]> copy = new ArrayList<>(r.polyline.size());
            for (double[] p : r.polyline) copy.add(new double[]{p[0], p[1]});
            points = Collections.unmodifiableList(copy);
            steps = r.steps.size();
        }
    }

    public interface Callback {
        void onRoutes(List<Option> routes);   // main thread; first = the service's main route
        void onError(String reason);          // main thread
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Drive routes from (fromLat,fromLng) to (toLat,toLng) with the same avoid options the native trip uses. */
    public static void fetchDrive(double fromLat, double fromLng, double toLat, double toLng,
                                  boolean avoidTolls, boolean avoidHighways, Callback cb) {
        NavRoute.Options o = new NavRoute.Options();
        o.avoidTolls = avoidTolls; o.avoidHighways = avoidHighways;
        NavRoute.fetch(fromLat, fromLng, toLat, toLng, "drive", o, new NavRoute.Callback() {
            @Override public void onRoutes(List<NavRoute> routes) {
                List<Option> out = new ArrayList<>();
                for (NavRoute r : routes) if (!r.steps.isEmpty() && r.polyline.size() >= 2) out.add(new Option(r));
                DiagLog.log("native routes preview n=" + out.size() + " of " + routes.size());
                MAIN.post(() -> { if (out.isEmpty()) cb.onError("no route in the reply"); else cb.onRoutes(Collections.unmodifiableList(out)); });
            }
            @Override public void onError(String reason) { MAIN.post(() -> cb.onError(reason)); }
        });
    }

    /** picked first, then the others in their original order (NavSession: routes[0] driven, rest = alternates). */
    static List<NavRoute> ordered(List<Option> all, int picked) {
        List<NavRoute> out = new ArrayList<>();
        out.add(all.get(picked).route);
        for (int i = 0; i < all.size(); i++) if (i != picked) out.add(all.get(i).route);
        return out;
    }
}

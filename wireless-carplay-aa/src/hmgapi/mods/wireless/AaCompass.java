package hmgapi.mods.wireless;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.Location;
import android.location.LocationListener;
import android.os.Bundle;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import hmgapi.hook.LoadedApp;
import hmgapi.hook.MethodHook;
import hmgapi.hook.ModContext;

/**
 * Feeds the car navigation's dead-reckoned dash compass heading into Android Auto
 * ({@code SENSOR_COMPASS = 2}, {@code SensorSource.nativeReportCompassData}) so Google Maps
 * knows which direction the car is facing while parked or pulling out, instead of spinning
 * on noisy stationary GPS bearings or defaulting to North/South on cold boot:
 *
 * <ul>
 *   <li>Reads {@code NavigationCluster.updateTBTSubInfo} {@code CompassDegree} ({@code directionErr == 0})
 *       only — never {@code updateTBTInfo(DisplayType = 8)}'s neutral {@code 180.0} arrow angle.</li>
 *   <li>Persists the last valid car heading in {@code HKMC_GPM}'s files dir so cold boots have
 *       the exact parked heading at {@code t = 0 ms} (even inside garages or before stock
 *       navigation finishes booting), and ignores uninitialized {@code 0.0 deg} stationary wake
 *       resets when a prior non-North heading is cached.</li>
 *   <li>Falls back to {@code NAVI_GPS_CHANGED} / {@code Location} course while moving
 *       ({@code >= 2 m/s}) if stock navigation has not emitted cluster sub-info within 5 s.</li>
 *   <li>Advertises {@code COMPASS_FUSION} ({@code 8}) alongside {@code DEAD_RECKONED} ({@code 128})
 *       in {@code SensorSource.init}, discovers all per-{@code ContextImpl} {@code LocationManager}
 *       instances across {@code ActivityThread.mServices} (including {@code GalReceiverService}) and
 *       {@code SensorSource}, and stamps the active car compass heading onto stationary
 *       ({@code < 2 m/s}) {@code Location} updates so 1 Hz parked GPS ticks lock Google Maps to
 *       the car's exact heading instead of overriding {@code SENSOR_COMPASS}.</li>
 * </ul>
 *
 * Stock {@code libautoreceiver_infobank.so} already accepts sensor types 1..21, so this
 * requires no native library patch and works on every mapped Gen5W build.
 */
final class AaCompass {
    static final int SENSOR_COMPASS = 2;
    static final int LOC_CHAR_COMPASS_FUSION = 8;
    static final int LOC_CHAR_DEAD_RECKONED = 128;
    static final int LOC_CHAR_RAW_GNSS_ONLY = 256;
    static final long WARMUP_MS = 250L;
    static final int WARMUP_SENDS = 6;
    static final long REPEAT_MS = 900L;
    static final long PERSIST_MIN_INTERVAL_MS = 3000L;
    static final long SUB_COMPASS_FRESH_MS = 5000L;
    static final long MOVING_FRESH_MS = 4000L;
    static final float STATIONARY_SPEED_MPS = 2.0f;
    static final float ZERO_RESET_GUARD_DEG = 30.0f;
    static final String PERSIST_FILE_NAME = "aa_car_compass.txt";
    static final String PROP_AA_COMPASS_E6 = "hmgapi.aa.compass_e6";

    static final String ACTION_CAR_COMPASS = "hmgapi.mods.wireless.CAR_COMPASS";
    static final String ACTION_REQUEST_COMPASS = "hmgapi.mods.wireless.REQUEST_COMPASS";
    static final String EXTRA_BEARING_DEG = "bearing_deg";

    static final String NAVI_GPS_ACTION = "com.hkmc.telematics.gis.action.NAVI_GPS_CHANGED";
    static final String NAVI_HEADING_EXTRA = "com.hkmc.telematics.gis.extra.HEADING";

    /** Host tests can override monotonic milliseconds; {@code < 0} uses {@code System.nanoTime()}. */
    static long testNow = -1L;

    static long nowMs() {
        return testNow >= 0L ? testNow : System.nanoTime() / 1000000L;
    }

    private AaCompass() {}

    interface Sink {
        int sendCompass(int bearingE6) throws Exception;
    }

    /**
     * Converts Gen5W's counter-clockwise cluster {@code CompassDegree} ({@code 0..360}) into
     * clockwise degrees from true North ({@code [0, 360)}), or {@code Float.NaN} if invalid.
     */
    static float clusterToBearingDeg(float clusterDeg) {
        if (Float.isNaN(clusterDeg) || Float.isInfinite(clusterDeg) || clusterDeg < 0f || clusterDeg > 360f) {
            return Float.NaN;
        }
        double cw = (360.0d - (clusterDeg % 360.0d)) % 360.0d;
        if (cw <= 0.0d || cw >= 360.0d) return 0f;
        float out = (float) cw;
        return out >= 360f ? 0f : out;
    }

    /**
     * Extracts clockwise true bearing from {@code NavigationCluster.updateTBTSubInfo} args
     * (9- or 10-parameter overload): {@code args[7]} is {@code CompassDegree} (7.5 deg steps)
     * when {@code args[8]} ({@code directionErr}) is {@code 0}.
     */
    static float extractSubInfoBearing(Object[] args) {
        if (args == null || args.length < 9) return Float.NaN;
        if (!(args[8] instanceof Integer) || ((Integer) args[8]).intValue() != 0) return Float.NaN;
        if (!(args[7] instanceof Number)) return Float.NaN;
        return clusterToBearingDeg(((Number) args[7]).floatValue());
    }

    /** Converts clockwise degrees into Android Auto {@code bearing_e6} in {@code [0, 359_999_999]}, or {@code -1}. */
    static int toBearingE6(float bearingDeg) {
        if (Float.isNaN(bearingDeg) || Float.isInfinite(bearingDeg)) return -1;
        double norm = ((bearingDeg % 360.0d) + 360.0d) % 360.0d;
        long e6 = Math.round(norm * 1000000.0d);
        if (e6 < 0L || e6 >= 360000000L) e6 = 0L;
        return (int) e6;
    }

    static float angularDiffDeg(float a, float b) {
        float d = Math.abs(a - b) % 360f;
        return d > 180f ? 360f - d : d;
    }

    /** Returns {@code in} with {@code type} appended once if not already present. */
    static int[] withSensor(int[] in, int type) {
        if (in == null) return new int[] { type };
        for (int i = 0; i < in.length; i++) {
            if (in[i] == type) return in;
        }
        int[] out = new int[in.length + 1];
        System.arraycopy(in, 0, out, 0, in.length);
        out[in.length] = type;
        return out;
    }

    /**
     * Adds {@code COMPASS_FUSION (8)} and {@code DEAD_RECKONED (128)} to {@code SensorSource.init}'s
     * {@code locationCharacterization} bitmask while clearing mutually exclusive {@code RAW_GNSS_ONLY (256)}.
     */
    static int withCompassFusion(int locChar) {
        return (locChar & ~LOC_CHAR_RAW_GNSS_ONLY) | LOC_CHAR_DEAD_RECKONED | LOC_CHAR_COMPASS_FUSION;
    }

    static void publishCompassPropertyE6(int bearingE6) {
        try {
            System.setProperty(PROP_AA_COMPASS_E6,
                    (bearingE6 >= 0 && bearingE6 < 360000000) ? Integer.toString(bearingE6) : "");
        } catch (Throwable ignored) {
        }
    }

    /** Resolves {@code SensorSource.nativeReportCompassData(int, boolean, int, boolean, int)}. */
    static Method findReportCompassMethod(Object sensorSource) throws NoSuchMethodException {
        for (Class<?> c = sensorSource.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod("nativeReportCompassData",
                        int.class, boolean.class, int.class, boolean.class, int.class);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                // check superclass
            }
        }
        throw new NoSuchMethodException("SensorSource.nativeReportCompassData(IZIZI)I");
    }

    static File resolvePersistFile(Context context) {
        if (context == null) return null;
        try {
            Context appCtx = context.getApplicationContext();
            Context base = appCtx != null ? appCtx : context;
            File dir = base.getFilesDir();
            if (dir == null) dir = base.getCacheDir();
            return dir != null ? new File(dir, PERSIST_FILE_NAME) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    static int readPersistedBearingE6(File file) {
        if (file == null || !file.isFile()) return -1;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"));
            String line = br.readLine();
            if (line == null) return -1;
            int e6 = Integer.parseInt(line.trim());
            return (e6 >= 0 && e6 < 360000000) ? e6 : -1;
        } catch (Throwable t) {
            return -1;
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static boolean writePersistedBearingE6(File file, int bearingE6) {
        if (file == null || bearingE6 < 0 || bearingE6 >= 360000000) return false;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            byte[] data = (Integer.toString(bearingE6) + "\n").getBytes("UTF-8");
            File tmp = new File(file.getPath() + ".tmp");
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(data);
                out.getFD().sync();
            } finally {
                out.close();
            }
            if (tmp.renameTo(file)) return true;
            FileOutputStream direct = new FileOutputStream(file);
            try {
                direct.write(data);
                direct.getFD().sync();
            } finally {
                direct.close();
            }
            tmp.delete();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Broadcasts a clockwise true bearing from {@code com.mnsoft.navi} to {@code HKMC_GPM}. */
    static void broadcastCarCompass(Context context, float bearingDeg) {
        if (context == null || Float.isNaN(bearingDeg) || Float.isInfinite(bearingDeg)) return;
        try {
            Intent i = new Intent(ACTION_CAR_COMPASS);
            i.setPackage(Wireless.GPM);
            i.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY);
            i.putExtra(EXTRA_BEARING_DEG, bearingDeg);
            context.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    /** Asks {@code com.mnsoft.navi} to immediately broadcast its latest cached car compass heading. */
    static void requestCarCompass(Context context) {
        if (context == null) return;
        try {
            Intent i = new Intent(ACTION_REQUEST_COMPASS);
            i.setPackage(Wireless.NAVIGATION);
            i.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY);
            context.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    static Coordinator installGpm(final ModContext mod, final LoadedApp app) {
        final Coordinator coord = new Coordinator(WARMUP_MS, REPEAT_MS);
        final ClassLoader cl = app.classLoader;
        coord.bindMod(mod);
        coord.initPersistence(resolvePersistFile(app.context));
        ensureReceiver(app.context, coord);
        wrapLocationListeners(app.context, null, coord, mod);
        requestCarCompass(app.context);

        mod.hook(cl, "gpm.sensor_source.init", new MethodHook() {
            @Override
            protected void beforeHookedMethod(Param p) {
                if (!mod.enabled() || !mod.settingBoolean("aa_compass", true)) {
                    publishCompassPropertyE6(-1);
                    return;
                }
                coord.bindMod(mod);
                coord.initPersistence(resolvePersistFile(app.context));
                ensureReceiver(app.context, coord);
                if (p.args != null && p.args.length >= 3 && p.args[2] instanceof int[]) {
                    p.args[2] = withSensor((int[]) p.args[2], SENSOR_COMPASS);
                }
                if (p.args != null && p.args.length >= 4 && p.args[3] instanceof Integer) {
                    p.args[3] = Integer.valueOf(withCompassFusion(((Integer) p.args[3]).intValue()));
                }
            }

            @Override
            protected void afterHookedMethod(Param p) {
                if (!Boolean.TRUE.equals(p.getResult())) return;
                if (!mod.enabled() || !mod.settingBoolean("aa_compass", true) || p.thisObject == null) return;
                try {
                    final Object sensorSource = p.thisObject;
                    final Method report = findReportCompassMethod(sensorSource);
                    wrapLocationListeners(app.context, sensorSource, coord, mod);
                    coord.startSession(mod, app.context, sensorSource, new Sink() {
                        @Override
                        public int sendCompass(int bearingE6) throws Exception {
                            Object r = report.invoke(sensorSource,
                                    Integer.valueOf(bearingE6),
                                    Boolean.FALSE, Integer.valueOf(0),
                                    Boolean.FALSE, Integer.valueOf(0));
                            return r instanceof Integer ? ((Integer) r).intValue() : 0;
                        }
                    });
                    requestCarCompass(app.context);
                } catch (Throwable t) {
                    mod.error("Android Auto compass init",
                            t instanceof InvocationTargetException ? ((InvocationTargetException) t).getCause() : t);
                }
            }
        });

        MethodHook ended = new MethodHook() {
            @Override
            protected void beforeHookedMethod(Param p) {
                coord.stopSession();
            }
        };
        mod.hook(cl, "gpm.receiver.destroy", ended);
        mod.hook(cl, "gpm.receiver_service.disconnected", ended);
        mod.log("Android Auto: car compass hook in " + app.processName);
        return coord;
    }

    private static void ensureReceiver(Context context, final Coordinator coord) {
        if (context == null || !coord.claimReceiverRegistration()) return;
        Context appCtx = context.getApplicationContext();
        final Context regCtx = appCtx != null ? appCtx : context;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(ACTION_CAR_COMPASS);
            f.addAction(NAVI_GPS_ACTION);
            regCtx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    if (i == null) return;
                    String act = i.getAction();
                    if (ACTION_CAR_COMPASS.equals(act)) {
                        if (!i.hasExtra(EXTRA_BEARING_DEG)) return;
                        coord.onCarBearing(i.getFloatExtra(EXTRA_BEARING_DEG, Float.NaN));
                    } else if (NAVI_GPS_ACTION.equals(act)) {
                        int hdg = i.getIntExtra(NAVI_HEADING_EXTRA, -1);
                        if (hdg >= 0 && hdg <= 360) {
                            coord.onNaviGpsHeading((float) hdg);
                        }
                    }
                }
            }, f);
        } catch (Throwable t) {
            coord.resetReceiverRegistration();
        }
    }

    static int wrapLocationListeners(Context context, Coordinator coord, ModContext mod) {
        return wrapLocationListeners(context, null, coord, mod);
    }

    /**
     * Wraps active {@link LocationListener} transports across all {@code LocationManager}
     * instances in {@code HKMC_GPM} (including per-{@code ContextImpl} managers owned by
     * {@code GalReceiverService} in {@code ActivityThread.mServices} and collectors referenced
     * from {@code sensorSource}), while preserving {@code mListeners} keys so
     * {@code removeUpdates(listener)} succeeds cleanly on teardown.
     */
    static int wrapLocationListeners(Context context, Object sensorSource, Coordinator coord, ModContext mod) {
        if (coord == null || mod == null) return 0;
        List<Context> contexts = new ArrayList<Context>();
        List<Object> managers = new ArrayList<Object>();

        addContextCandidate(contexts, context);
        collectActivityThreadContexts(contexts);
        collectSensorSourceCandidates(sensorSource, contexts, managers);

        for (int i = 0; i < contexts.size(); i++) {
            Context c = contexts.get(i);
            try {
                Object lm = c.getSystemService(Context.LOCATION_SERVICE);
                addIdentityUnique(managers, lm);
            } catch (Throwable ignored) {
            }
        }

        int wrapped = 0;
        for (int i = 0; i < managers.size(); i++) {
            wrapped += wrapSingleLocationManager(managers.get(i), coord, mod);
        }
        return wrapped;
    }

    private static void addIdentityUnique(List<Object> list, Object item) {
        if (item == null) return;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == item) return;
        }
        list.add(item);
    }

    private static void addContextCandidate(List<Context> list, Context ctx) {
        if (ctx == null) return;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == ctx) return;
        }
        list.add(ctx);
        try {
            Context appCtx = ctx.getApplicationContext();
            if (appCtx != null && appCtx != ctx) {
                addContextCandidate(list, appCtx);
            }
        } catch (Throwable ignored) {
        }
        try {
            Method base = ctx.getClass().getMethod("getBaseContext");
            Object b = base.invoke(ctx);
            if (b instanceof Context && b != ctx) {
                addContextCandidate(list, (Context) b);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void collectActivityThreadContexts(List<Context> out) {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method cur = atCls.getDeclaredMethod("currentActivityThread");
            cur.setAccessible(true);
            Object at = cur.invoke(null);
            if (at == null) return;

            try {
                Field initApp = atCls.getDeclaredField("mInitialApplication");
                initApp.setAccessible(true);
                Object v = initApp.get(at);
                if (v instanceof Context) addContextCandidate(out, (Context) v);
            } catch (Throwable ignored) {
            }

            try {
                Field svcs = atCls.getDeclaredField("mServices");
                svcs.setAccessible(true);
                Object raw = svcs.get(at);
                if (raw instanceof Map) {
                    Collection<?> vals = ((Map<?, ?>) raw).values();
                    for (Object svc : vals.toArray()) {
                        if (svc instanceof Context) addContextCandidate(out, (Context) svc);
                    }
                }
            } catch (Throwable ignored) {
            }

            try {
                Field acts = atCls.getDeclaredField("mActivities");
                acts.setAccessible(true);
                Object raw = acts.get(at);
                if (raw instanceof Map) {
                    Collection<?> vals = ((Map<?, ?>) raw).values();
                    for (Object rec : vals.toArray()) {
                        if (rec == null) continue;
                        if (rec instanceof Context) {
                            addContextCandidate(out, (Context) rec);
                            continue;
                        }
                        try {
                            Field af = rec.getClass().getDeclaredField("activity");
                            af.setAccessible(true);
                            Object act = af.get(rec);
                            if (act instanceof Context) addContextCandidate(out, (Context) act);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    private static void collectSensorSourceCandidates(Object root, List<Context> contexts, List<Object> managers) {
        if (root == null) return;
        List<Object> level1 = new ArrayList<Object>();
        scanObjectFields(root, contexts, managers, level1);
        for (int i = 0; i < level1.size(); i++) {
            scanObjectFields(level1.get(i), contexts, managers, null);
        }
    }

    private static void scanObjectFields(Object obj, List<Context> contexts, List<Object> managers, List<Object> nextHop) {
        if (obj == null) return;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            String cname = c.getName();
            if (cname.startsWith("java.") || cname.startsWith("android.")) break;
            Field[] fields;
            try {
                fields = c.getDeclaredFields();
            } catch (Throwable t) {
                break;
            }
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null) continue;
                    if (val instanceof Context) {
                        addContextCandidate(contexts, (Context) val);
                    } else if ("android.location.LocationManager".equals(val.getClass().getName())
                            || hasListenersMapField(val.getClass())) {
                        addIdentityUnique(managers, val);
                    } else if (nextHop != null) {
                        String vname = val.getClass().getName();
                        if (vname.startsWith("com.google.android.projection.")
                                || vname.startsWith("com.hkmc.")
                                || vname.startsWith("com.infobank.")) {
                            addIdentityUnique(nextHop, val);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean hasListenersMapField(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("mListeners");
                if (Map.class.isAssignableFrom(f.getType())) return true;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static int wrapSingleLocationManager(Object lm, Coordinator coord, ModContext mod) {
        if (lm == null) return 0;
        try {
            Field mapField = findListenersMapField(lm.getClass());
            if (mapField == null) return 0;
            Object rawMap = mapField.get(lm);
            if (!(rawMap instanceof Map)) return 0;
            Map<Object, Object> map = (Map<Object, Object>) rawMap;
            int wrapped = 0;
            synchronized (map) {
                for (Object transport : map.values()) {
                    if (transport == null) continue;
                    Field lf = findTransportListenerField(transport.getClass());
                    if (lf == null) continue;
                    Object cur = lf.get(transport);
                    if (cur instanceof LocationListener && !(cur instanceof StationaryBearingFilter)) {
                        lf.set(transport, new StationaryBearingFilter((LocationListener) cur, coord, mod));
                        wrapped++;
                    }
                }
            }
            return wrapped;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Field findListenersMapField(Class<?> lmClass) {
        for (Class<?> c = lmClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("mListeners");
                if (Map.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
            }
        }
        for (Class<?> c = lmClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (Map.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        return null;
    }

    private static Field findTransportListenerField(Class<?> transportClass) {
        for (Class<?> c = transportClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("mListener");
                if (LocationListener.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
            }
        }
        for (Class<?> c = transportClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (LocationListener.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        return null;
    }

    /**
     * Stamps the car's dead-reckoned compass bearing onto stationary ({@code < 2 m/s}) GPS
     * {@code Location} updates (defensive copy, never mutating the caller's instance) so
     * 1 Hz parked {@code SENSOR_LOCATION} packets reinforce {@code SENSOR_COMPASS} in Google Maps
     * instead of unlocking or spinning the map heading while parked or creeping in a stall.
     */
    static final class StationaryBearingFilter implements LocationListener {
        private final LocationListener delegate;
        private final Coordinator coord;
        private final ModContext mod;

        StationaryBearingFilter(LocationListener delegate, Coordinator coord, ModContext mod) {
            this.delegate = delegate;
            this.coord = coord;
            this.mod = mod;
        }

        @Override
        public void onLocationChanged(Location loc) {
            if (loc != null && mod.enabled() && mod.settingBoolean("aa_compass", true)) {
                boolean hasSpd = loc.hasSpeed();
                float spd = hasSpd ? loc.getSpeed() : 0f;
                boolean hasBrg = loc.hasBearing();
                float brg = hasBrg ? loc.getBearing() : Float.NaN;
                coord.onGpsSample(hasSpd, spd, hasBrg, brg);
                int cachedE6 = coord.cachedBearingE6();
                if ((!hasSpd || spd < STATIONARY_SPEED_MPS) && cachedE6 >= 0) {
                    Location stamped = new Location(loc);
                    stamped.setBearing(cachedE6 / 1000000.0f);
                    delegate.onLocationChanged(stamped);
                    return;
                }
            }
            delegate.onLocationChanged(loc);
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {
            delegate.onStatusChanged(provider, status, extras);
        }

        @Override
        public void onProviderEnabled(String provider) {
            delegate.onProviderEnabled(provider);
        }

        @Override
        public void onProviderDisabled(String provider) {
            delegate.onProviderDisabled(provider);
        }
    }

    /**
     * Per-process Android Auto compass session coordinator. Runs a daemon sender thread
     * strictly while an Android Auto session is active, waking immediately on car heading
     * changes and repeating every {@code repeatMs} while stationary so Google Maps never
     * expires the compass reading (~1.5 s staleness window).
     */
    static final class Coordinator {
        private final Object lock = new Object();
        private final long warmupMs;
        private final long repeatMs;

        private ModContext boundMod;
        private int bearingE6 = -1;
        private int bearingSeq;
        private long lastSubCompassAt = -1000000L;
        private long lastMovingAt = -1000000L;
        private boolean movingSeenThisBoot;

        private File persistFile;
        private boolean persistenceLoaded;
        private int lastPersistedE6 = -1;
        private long lastPersistAt = -1000000L;
        private boolean asyncSaveRunning;

        private Sink sink;
        private Context sessionContext;
        private Object sessionSensorSource;
        private long sessionGen;
        private Thread worker;
        private boolean receiverRegistered;

        Coordinator(long warmupMs, long repeatMs) {
            this.warmupMs = Math.max(1L, warmupMs);
            this.repeatMs = Math.max(1L, repeatMs);
        }

        void bindMod(ModContext mod) {
            int toPublish;
            synchronized (lock) {
                boundMod = mod;
                toPublish = isCompassEnabledLocked() ? bearingE6 : -1;
            }
            publishCompassPropertyE6(toPublish);
        }

        private boolean isCompassEnabledLocked() {
            return boundMod == null || (boundMod.enabled() && boundMod.settingBoolean("aa_compass", true));
        }

        void initPersistence(File file) {
            if (file == null) return;
            int loaded = -1;
            synchronized (lock) {
                if (persistenceLoaded) return;
                persistFile = file;
                persistenceLoaded = true;
            }
            loaded = readPersistedBearingE6(file);
            if (loaded < 0) return;
            int toPublish = -1;
            synchronized (lock) {
                lastPersistedE6 = loaded;
                if (bearingE6 < 0) {
                    bearingE6 = loaded;
                    bearingSeq++;
                    lock.notifyAll();
                }
                if (isCompassEnabledLocked()) toPublish = bearingE6;
            }
            if (toPublish >= 0) publishCompassPropertyE6(toPublish);
        }

        boolean claimReceiverRegistration() {
            synchronized (lock) {
                if (receiverRegistered) return false;
                receiverRegistered = true;
                return true;
            }
        }

        void resetReceiverRegistration() {
            synchronized (lock) {
                receiverRegistered = false;
            }
        }

        int cachedBearingE6() {
            synchronized (lock) {
                return bearingE6;
            }
        }

        boolean isSessionActive() {
            synchronized (lock) {
                return sink != null && worker != null && worker.isAlive();
            }
        }

        void onCarBearing(float bearingDeg) {
            int e6 = toBearingE6(bearingDeg);
            if (e6 < 0) return;
            long now = nowMs();
            boolean spawnIdleSave = false;
            int toPublish = -1;
            boolean changedHeading = false;
            synchronized (lock) {
                if (e6 == 0 && bearingE6 >= 0 && !isMovingLocked(now) && !movingSeenThisBoot) {
                    float prevDeg = bearingE6 / 1000000.0f;
                    if (angularDiffDeg(0f, prevDeg) > ZERO_RESET_GUARD_DEG) {
                        return;
                    }
                }
                if (bearingE6 >= 0 && e6 > 0 && e6 != bearingE6) {
                    movingSeenThisBoot = true;
                }
                lastSubCompassAt = now;
                if (e6 != bearingE6) {
                    bearingE6 = e6;
                    bearingSeq++;
                    changedHeading = true;
                    lock.notifyAll();
                    spawnIdleSave = shouldSpawnIdleSaveLocked(now);
                }
                if (isCompassEnabledLocked()) toPublish = bearingE6;
            }
            if (changedHeading) publishCompassPropertyE6(toPublish);
            if (spawnIdleSave) triggerAsyncSave();
        }

        void onNaviGpsHeading(float headingDeg) {
            long now = nowMs();
            boolean spawnIdleSave = false;
            int toPublish = -1;
            boolean changedHeading = false;
            synchronized (lock) {
                if (!isMovingLocked(now)) return;
                if (now - lastSubCompassAt < SUB_COMPASS_FRESH_MS) return;
                int e6 = toBearingE6(headingDeg);
                if (e6 < 0) return;
                if (e6 != bearingE6) {
                    bearingE6 = e6;
                    bearingSeq++;
                    changedHeading = true;
                    lock.notifyAll();
                    spawnIdleSave = shouldSpawnIdleSaveLocked(now);
                }
                if (isCompassEnabledLocked()) toPublish = bearingE6;
            }
            if (changedHeading) publishCompassPropertyE6(toPublish);
            if (spawnIdleSave) triggerAsyncSave();
        }

        void onGpsSample(boolean hasSpeed, float speedMps, boolean hasBearing, float bearingDeg) {
            long now = nowMs();
            boolean spawnIdleSave = false;
            int toPublish = -1;
            boolean changedHeading = false;
            synchronized (lock) {
                if (hasSpeed && speedMps >= STATIONARY_SPEED_MPS) {
                    lastMovingAt = now;
                    movingSeenThisBoot = true;
                    if (hasBearing && now - lastSubCompassAt >= SUB_COMPASS_FRESH_MS) {
                        int e6 = toBearingE6(bearingDeg);
                        if (e6 >= 0 && e6 != bearingE6) {
                            bearingE6 = e6;
                            bearingSeq++;
                            changedHeading = true;
                            lock.notifyAll();
                            spawnIdleSave = shouldSpawnIdleSaveLocked(now);
                        }
                    }
                }
                if (isCompassEnabledLocked()) toPublish = bearingE6;
            }
            if (changedHeading) publishCompassPropertyE6(toPublish);
            if (spawnIdleSave) triggerAsyncSave();
        }

        private boolean isMovingLocked(long now) {
            return now - lastMovingAt <= MOVING_FRESH_MS;
        }

        private boolean shouldSpawnIdleSaveLocked(long now) {
            if (persistFile == null || bearingE6 < 0 || bearingE6 == lastPersistedE6) return false;
            if (sink != null && worker != null && worker.isAlive()) return false;
            if (asyncSaveRunning || now - lastPersistAt < PERSIST_MIN_INTERVAL_MS) return false;
            asyncSaveRunning = true;
            return true;
        }

        private void triggerAsyncSave() {
            Thread saver = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        flushPersistenceIfDirty(true);
                    } finally {
                        synchronized (lock) {
                            asyncSaveRunning = false;
                        }
                    }
                }
            }, "hmgapi-aa-compass-save");
            saver.setDaemon(true);
            saver.start();
        }

        void flushPersistenceIfDirty(boolean force) {
            File target;
            int e6;
            long now = nowMs();
            synchronized (lock) {
                if (persistFile == null || bearingE6 < 0 || bearingE6 == lastPersistedE6) return;
                if (!force && now - lastPersistAt < PERSIST_MIN_INTERVAL_MS) return;
                target = persistFile;
                e6 = bearingE6;
            }
            if (writePersistedBearingE6(target, e6)) {
                synchronized (lock) {
                    lastPersistedE6 = e6;
                    lastPersistAt = nowMs();
                }
            }
        }

        void startSession(final ModContext mod, Sink newSink) {
            startSession(mod, null, null, newSink);
        }

        void startSession(final ModContext mod, Context context, Sink newSink) {
            startSession(mod, context, null, newSink);
        }

        void startSession(final ModContext mod, Context context, Object sensorSource, Sink newSink) {
            if (newSink == null) return;
            stopSession();
            final long myGen;
            final Thread t;
            int toPublish;
            synchronized (lock) {
                boundMod = mod;
                myGen = ++sessionGen;
                sink = newSink;
                sessionContext = context;
                sessionSensorSource = sensorSource;
                toPublish = isCompassEnabledLocked() ? bearingE6 : -1;
                t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        workerLoop(mod, myGen);
                    }
                }, "hmgapi-aa-compass");
                t.setDaemon(true);
                worker = t;
            }
            publishCompassPropertyE6(toPublish);
            t.start();
        }

        void stopSession() {
            Thread toJoin;
            int toPublish;
            synchronized (lock) {
                sessionGen++;
                sink = null;
                sessionContext = null;
                sessionSensorSource = null;
                toJoin = worker;
                worker = null;
                toPublish = isCompassEnabledLocked() ? bearingE6 : -1;
                lock.notifyAll();
            }
            publishCompassPropertyE6(toPublish);
            if (toJoin != null && toJoin != Thread.currentThread()) {
                try {
                    toJoin.join(500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            flushPersistenceIfDirty(true);
        }

        private void workerLoop(ModContext mod, long myGen) {
            int lastSentSeq = -1;
            long lastSentAt = 0L;
            int sentCount = 0;
            int wrapChecks = 0;
            int wrappedTotal = 0;
            boolean loggedFirstSend = false;
            boolean loggedWrap = false;
            boolean loggedError = false;

            while (true) {
                Sink currentSink;
                Context ctxSnapshot;
                Object ssSnapshot;
                int e6ToSend;
                int seqSnapshot;
                boolean missingBearing;
                synchronized (lock) {
                    if (sessionGen != myGen || sink == null
                            || !mod.enabled() || !mod.settingBoolean("aa_compass", true)) {
                        boolean clearProp = !mod.enabled() || !mod.settingBoolean("aa_compass", true);
                        if (sessionGen == myGen) {
                            sink = null;
                            sessionContext = null;
                            sessionSensorSource = null;
                            worker = null;
                        }
                        if (clearProp) publishCompassPropertyE6(-1);
                        return;
                    }
                    missingBearing = (bearingE6 < 0);
                    ctxSnapshot = sessionContext;
                    ssSnapshot = sessionSensorSource;
                }

                if (missingBearing && (ctxSnapshot != null || ssSnapshot != null)
                        && (wrappedTotal == 0 || (wrapChecks % 8) == 0)) {
                    wrapChecks++;
                    int w = wrapLocationListeners(ctxSnapshot, ssSnapshot, this, mod);
                    if (w > 0) {
                        wrappedTotal += w;
                        if (!loggedWrap) {
                            loggedWrap = true;
                            mod.log("Android Auto: stationary GPS bearing locked to car compass");
                        }
                    }
                }

                synchronized (lock) {
                    if (sessionGen != myGen || sink == null
                            || !mod.enabled() || !mod.settingBoolean("aa_compass", true)) {
                        boolean clearProp = !mod.enabled() || !mod.settingBoolean("aa_compass", true);
                        if (sessionGen == myGen) {
                            sink = null;
                            sessionContext = null;
                            sessionSensorSource = null;
                            worker = null;
                        }
                        if (clearProp) publishCompassPropertyE6(-1);
                        return;
                    }
                    if (bearingE6 < 0) {
                        waitQuietly(repeatMs);
                        continue;
                    }
                    long clockMs = System.nanoTime() / 1000000L;
                    long interval = sentCount < WARMUP_SENDS ? warmupMs : repeatMs;
                    boolean changed = (bearingSeq != lastSentSeq);
                    long elapsed = clockMs - lastSentAt;
                    if (!changed && sentCount > 0 && elapsed < interval) {
                        waitQuietly(interval - elapsed);
                        continue;
                    }
                    currentSink = sink;
                    ctxSnapshot = sessionContext;
                    ssSnapshot = sessionSensorSource;
                    e6ToSend = bearingE6;
                    seqSnapshot = bearingSeq;
                }

                if ((ctxSnapshot != null || ssSnapshot != null)
                        && (wrappedTotal == 0 || (wrapChecks % 8) == 0)) {
                    wrapChecks++;
                    int w = wrapLocationListeners(ctxSnapshot, ssSnapshot, this, mod);
                    if (w > 0) {
                        wrappedTotal += w;
                        if (!loggedWrap) {
                            loggedWrap = true;
                            mod.log("Android Auto: stationary GPS bearing locked to car compass");
                        }
                    }
                }

                try {
                    publishCompassPropertyE6(e6ToSend);
                    currentSink.sendCompass(e6ToSend);
                    lastSentSeq = seqSnapshot;
                    lastSentAt = System.nanoTime() / 1000000L;
                    sentCount++;
                    if (!loggedFirstSend) {
                        loggedFirstSend = true;
                        mod.log("Android Auto: car compass active (" + (e6ToSend / 1000000.0f) + " deg)");
                    }
                    flushPersistenceIfDirty(false);
                } catch (Throwable t) {
                    if (!loggedError) {
                        loggedError = true;
                        mod.error("Android Auto compass send",
                                t instanceof InvocationTargetException ? ((InvocationTargetException) t).getCause() : t);
                    }
                    synchronized (lock) {
                        if (sessionGen == myGen && sink != null) waitQuietly(repeatMs);
                    }
                }
            }
        }

        private void waitQuietly(long ms) {
            if (ms <= 0L) return;
            try {
                lock.wait(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

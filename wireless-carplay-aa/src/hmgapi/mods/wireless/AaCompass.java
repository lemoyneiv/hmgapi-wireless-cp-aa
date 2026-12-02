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
 *   <li>Strips raw GPS {@code Location.removeBearing()} below {@code 2 m/s} in {@code HKMC_GPM}
 *       whenever a valid car compass heading is active, so stationary {@code SENSOR_LOCATION}
 *       packets do not override {@code SENSOR_COMPASS} in Google Maps.</li>
 * </ul>
 *
 * Stock {@code libautoreceiver_infobank.so} already accepts sensor types 1..21, so this
 * requires no native library patch and works on every mapped Gen5W build.
 */
final class AaCompass {
    static final int SENSOR_COMPASS = 2;
    static final long WARMUP_MS = 250L;
    static final int WARMUP_SENDS = 6;
    static final long REPEAT_MS = 900L;
    static final long PERSIST_MIN_INTERVAL_MS = 3000L;
    static final long SUB_COMPASS_FRESH_MS = 5000L;
    static final long MOVING_FRESH_MS = 4000L;
    static final float STATIONARY_SPEED_MPS = 2.0f;
    static final float ZERO_RESET_GUARD_DEG = 30.0f;
    static final String PERSIST_FILE_NAME = "aa_car_compass.txt";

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
        coord.initPersistence(resolvePersistFile(app.context));
        ensureReceiver(app.context, coord);
        wrapLocationListeners(app.context, coord, mod);
        requestCarCompass(app.context);

        mod.hook(cl, "gpm.sensor_source.init", new MethodHook() {
            @Override
            protected void beforeHookedMethod(Param p) {
                if (!mod.enabled() || !mod.settingBoolean("aa_compass", true)) return;
                coord.initPersistence(resolvePersistFile(app.context));
                ensureReceiver(app.context, coord);
                if (p.args != null && p.args.length >= 3 && p.args[2] instanceof int[]) {
                    p.args[2] = withSensor((int[]) p.args[2], SENSOR_COMPASS);
                }
            }

            @Override
            protected void afterHookedMethod(Param p) {
                if (!Boolean.TRUE.equals(p.getResult())) return;
                if (!mod.enabled() || !mod.settingBoolean("aa_compass", true) || p.thisObject == null) return;
                try {
                    final Object sensorSource = p.thisObject;
                    final Method report = findReportCompassMethod(sensorSource);
                    wrapLocationListeners(app.context, coord, mod);
                    coord.startSession(mod, app.context, new Sink() {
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

    /**
     * Wraps active {@link LocationListener} transports inside {@code HKMC_GPM}'s
     * {@code LocationManager} while keeping {@code mListeners} keys untouched so
     * {@code removeUpdates(listener)} continues to work cleanly on teardown.
     */
    @SuppressWarnings("unchecked")
    static int wrapLocationListeners(Context context, Coordinator coord, ModContext mod) {
        if (context == null || coord == null || mod == null) return 0;
        try {
            Context appCtx = context.getApplicationContext();
            Object lm = (appCtx != null ? appCtx : context).getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return 0;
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
     * Strips noisy stationary GPS {@code bearing} below {@code 2 m/s} when a valid car compass
     * heading is cached, preventing {@code LocationData.bearing} from overriding
     * {@code SENSOR_COMPASS} in Google Maps while parked or creeping out of a stall.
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
                if ((!hasSpd || spd < STATIONARY_SPEED_MPS) && coord.cachedBearingE6() >= 0 && hasBrg) {
                    loc.removeBearing();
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
        private long sessionGen;
        private Thread worker;
        private boolean receiverRegistered;

        Coordinator(long warmupMs, long repeatMs) {
            this.warmupMs = Math.max(1L, warmupMs);
            this.repeatMs = Math.max(1L, repeatMs);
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
            synchronized (lock) {
                lastPersistedE6 = loaded;
                if (bearingE6 < 0) {
                    bearingE6 = loaded;
                    bearingSeq++;
                    lock.notifyAll();
                }
            }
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
            synchronized (lock) {
                if (e6 == 0 && bearingE6 >= 0 && !isMovingLocked(now) && !movingSeenThisBoot) {
                    float prevDeg = bearingE6 / 1000000.0f;
                    if (angularDiffDeg(0f, prevDeg) > ZERO_RESET_GUARD_DEG) {
                        return;
                    }
                }
                lastSubCompassAt = now;
                if (e6 != bearingE6) {
                    bearingE6 = e6;
                    bearingSeq++;
                    lock.notifyAll();
                    spawnIdleSave = shouldSpawnIdleSaveLocked(now);
                }
            }
            if (spawnIdleSave) triggerAsyncSave();
        }

        void onNaviGpsHeading(float headingDeg) {
            long now = nowMs();
            boolean spawnIdleSave = false;
            synchronized (lock) {
                if (!isMovingLocked(now)) return;
                if (now - lastSubCompassAt < SUB_COMPASS_FRESH_MS) return;
                int e6 = toBearingE6(headingDeg);
                if (e6 < 0) return;
                if (e6 != bearingE6) {
                    bearingE6 = e6;
                    bearingSeq++;
                    lock.notifyAll();
                    spawnIdleSave = shouldSpawnIdleSaveLocked(now);
                }
            }
            if (spawnIdleSave) triggerAsyncSave();
        }

        void onGpsSample(boolean hasSpeed, float speedMps, boolean hasBearing, float bearingDeg) {
            long now = nowMs();
            boolean spawnIdleSave = false;
            synchronized (lock) {
                if (hasSpeed && speedMps >= STATIONARY_SPEED_MPS) {
                    lastMovingAt = now;
                    movingSeenThisBoot = true;
                    if (hasBearing && now - lastSubCompassAt >= SUB_COMPASS_FRESH_MS) {
                        int e6 = toBearingE6(bearingDeg);
                        if (e6 >= 0 && e6 != bearingE6) {
                            bearingE6 = e6;
                            bearingSeq++;
                            lock.notifyAll();
                            spawnIdleSave = shouldSpawnIdleSaveLocked(now);
                        }
                    }
                }
            }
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
            startSession(mod, null, newSink);
        }

        void startSession(final ModContext mod, Context context, Sink newSink) {
            if (newSink == null) return;
            stopSession();
            final long myGen;
            final Thread t;
            synchronized (lock) {
                myGen = ++sessionGen;
                sink = newSink;
                sessionContext = context;
                t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        workerLoop(mod, myGen);
                    }
                }, "hmgapi-aa-compass");
                t.setDaemon(true);
                worker = t;
            }
            t.start();
        }

        void stopSession() {
            Thread toJoin;
            synchronized (lock) {
                sessionGen++;
                sink = null;
                sessionContext = null;
                toJoin = worker;
                worker = null;
                lock.notifyAll();
            }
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
            int wrapTicks = 0;
            boolean loggedFirstSend = false;
            boolean loggedError = false;

            while (true) {
                Sink currentSink;
                Context ctxSnapshot;
                int e6ToSend;
                int seqSnapshot;
                boolean missingBearing;
                synchronized (lock) {
                    if (sessionGen != myGen || sink == null
                            || !mod.enabled() || !mod.settingBoolean("aa_compass", true)) {
                        if (sessionGen == myGen) {
                            sink = null;
                            sessionContext = null;
                            worker = null;
                        }
                        return;
                    }
                    missingBearing = (bearingE6 < 0);
                    ctxSnapshot = sessionContext;
                    if (missingBearing) {
                        if (ctxSnapshot != null && wrapTicks < 12) {
                            wrapTicks++;
                        } else {
                            ctxSnapshot = null;
                        }
                    }
                }

                if (missingBearing && ctxSnapshot != null) {
                    wrapLocationListeners(ctxSnapshot, this, mod);
                }

                synchronized (lock) {
                    if (sessionGen != myGen || sink == null
                            || !mod.enabled() || !mod.settingBoolean("aa_compass", true)) {
                        if (sessionGen == myGen) {
                            sink = null;
                            sessionContext = null;
                            worker = null;
                        }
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
                    e6ToSend = bearingE6;
                    seqSnapshot = bearingSeq;
                }

                if (ctxSnapshot != null && wrapTicks < 12) {
                    wrapTicks++;
                    wrapLocationListeners(ctxSnapshot, this, mod);
                }

                try {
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

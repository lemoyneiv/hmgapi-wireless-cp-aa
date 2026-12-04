package hmgapi.mods.wireless;

import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationListener;
import android.os.Bundle;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import hmgapi.hook.LoadedApp;
import hmgapi.hook.MethodHook;
import hmgapi.hook.ModContext;

public final class AaCompassTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    static class BaseSensorSource {
        final List<String> reports = new ArrayList<String>();
        volatile CountDownLatch latch;

        @SuppressWarnings("unused")
        private int nativeReportCompassData(int bearingE6, boolean hasPitch, int pitchE6, boolean hasRoll, int rollE6) {
            synchronized (reports) {
                reports.add(bearingE6 + ":" + hasPitch + ":" + pitchE6 + ":" + hasRoll + ":" + rollE6);
            }
            CountDownLatch l = latch;
            if (l != null) l.countDown();
            return 0;
        }

        List<String> snapshot() {
            synchronized (reports) {
                return new ArrayList<String>(reports);
            }
        }
    }

    static final class SubSensorSource extends BaseSensorSource {}

    /** Minimal mock of Android's LocationManager + ListenerTransport layout. */
    static final class FakeListenerTransport {
        @SuppressWarnings("unused")
        private LocationListener mListener;

        FakeListenerTransport(LocationListener listener) {
            this.mListener = listener;
        }

        void deliver(Location loc) {
            mListener.onLocationChanged(loc);
        }
    }

    static final class FakeLocationManager {
        final Map<LocationListener, FakeListenerTransport> mListeners =
                new LinkedHashMap<LocationListener, FakeListenerTransport>();

        FakeListenerTransport requestUpdates(LocationListener listener) {
            synchronized (mListeners) {
                FakeListenerTransport t = new FakeListenerTransport(listener);
                mListeners.put(listener, t);
                return t;
            }
        }

        FakeListenerTransport removeUpdates(LocationListener listener) {
            synchronized (mListeners) {
                return mListeners.remove(listener);
            }
        }
    }

    static final class RecordingGpmLocationListener implements LocationListener {
        final List<String> seen = new ArrayList<String>();

        @Override
        public void onLocationChanged(Location l) {
            seen.add((l.hasSpeed() ? l.getSpeed() : -1f) + ":" + l.hasBearing() + ":" + (l.hasBearing() ? l.getBearing() : -1f));
        }

        @Override
        public void onStatusChanged(String p, int s, Bundle b) {}

        @Override
        public void onProviderEnabled(String p) {}

        @Override
        public void onProviderDisabled(String p) {}
    }

    public static void main(String[] args) throws Throwable {
        testPureConversionsAndSensors();
        testCoordinatorTimingAndStop();
        testEndToEndNaviToGpm();
        testPersistenceZeroGuardFallbackAndLocationSync();
        System.out.println("ok    AA car compass (AaCompass + NaviBridge): " + checks + " checks");
    }

    private static void testPureConversionsAndSensors() {
        // Gen5W cluster CompassDegree is counter-clockwise (0=N, 270=E, 180=S, 90=W)
        check(AaCompass.clusterToBearingDeg(0f) == 0f, "0 deg CCW -> 0 deg North");
        check(AaCompass.clusterToBearingDeg(-0f) == 0f, "-0 deg CCW -> +0 deg North");
        check(AaCompass.clusterToBearingDeg(360f) == 0f, "360 deg CCW -> 0 deg North");
        check(AaCompass.clusterToBearingDeg(270f) == 90f, "270 deg CCW -> 90 deg East");
        check(AaCompass.clusterToBearingDeg(180f) == 180f, "180 deg CCW -> 180 deg South");
        check(AaCompass.clusterToBearingDeg(90f) == 270f, "90 deg CCW -> 270 deg West");
        check(AaCompass.clusterToBearingDeg(172.5f) == 187.5f,
                "parked Ioniq 5 CompassDegree 172.5 CCW -> 187.5 deg SSW");
        check(AaCompass.clusterToBearingDeg(352.5f) == 7.5f, "352.5 deg CCW -> 7.5 deg NNE");
        check(AaCompass.clusterToBearingDeg(7.5f) == 352.5f, "7.5 deg CCW -> 352.5 deg NNW");
        check(Float.isNaN(AaCompass.clusterToBearingDeg(-1f)), "negative cluster degree rejected");
        check(Float.isNaN(AaCompass.clusterToBearingDeg(360.1f)), ">360 cluster degree rejected");
        check(Float.isNaN(AaCompass.clusterToBearingDeg(Float.NaN)), "NaN rejected");
        check(Float.isNaN(AaCompass.clusterToBearingDeg(Float.POSITIVE_INFINITY)), "Infinity rejected");

        // E6 scaling and wrap-around
        check(AaCompass.toBearingE6(0f) == 0, "0 deg -> 0 e6");
        check(AaCompass.toBearingE6(90f) == 90000000, "90 deg -> 90_000_000 e6");
        check(AaCompass.toBearingE6(187.5f) == 187500000, "187.5 deg -> 187_500_000 e6");
        check(AaCompass.toBearingE6(359.9999999f) == 0, "rounding to 360_000_000 wraps cleanly to 0");
        check(AaCompass.toBearingE6(360f) == 0, "360 deg -> 0 e6");
        check(AaCompass.toBearingE6(Float.NaN) == -1, "NaN -> -1");

        // Sub-info 9-arg and 10-arg extraction
        Object[] sub9 = { 0f, -3, 15, -1, -1, 3, 3, 172.5f, 0 };
        Object[] sub10 = { 0f, -3, 15, -1, -1, 3, 3, 270.0f, 0, 255 };
        Object[] subErr = { 10f, 0, 2, 8, 0, 1, 1, 0f, -1, 1 };
        check(AaCompass.extractSubInfoBearing(sub9) == 187.5f, "9-arg updateTBTSubInfo extracts 187.5 deg");
        check(AaCompass.extractSubInfoBearing(sub10) == 90.0f, "10-arg updateTBTSubInfo extracts 90.0 deg");
        check(Float.isNaN(AaCompass.extractSubInfoBearing(subErr)), "directionErr != 0 rejected");
        check(Float.isNaN(AaCompass.extractSubInfoBearing(new Object[] { 0f })), "short args rejected");

        // Sensor array & COMPASS_FUSION locationCharacterization augmentation
        int[] stock = { 1, 3, 10, 13 };
        int[] added = AaCompass.withSensor(stock, AaCompass.SENSOR_COMPASS);
        check(Arrays.equals(added, new int[] { 1, 3, 10, 13, 2 }), "SENSOR_COMPASS (2) appended once");
        check(AaCompass.withSensor(added, AaCompass.SENSOR_COMPASS) == added, "withSensor is idempotent");
        check(Arrays.equals(AaCompass.withSensor(null, AaCompass.SENSOR_COMPASS), new int[] { 2 }),
                "null sensor array handled safely");
        check(AaCompass.withCompassFusion(128) == 136, "DEAD_RECKONED (128) -> DEAD_RECKONED | COMPASS_FUSION (136)");
        check(AaCompass.withCompassFusion(256) == 136, "RAW_GNSS_ONLY (256) cleared when promoting to DEAD_RECKONED | COMPASS_FUSION");
        check(AaCompass.withCompassFusion(136) == 136, "withCompassFusion is idempotent");
    }

    private static void testCoordinatorTimingAndStop() throws Throwable {
        final List<Integer> sent = new ArrayList<Integer>();
        final CountDownLatch firstThree = new CountDownLatch(3);
        final CountDownLatch changedLatch = new CountDownLatch(1);
        final int[] targetChangedE6 = { -1 };

        AaCompass.Sink sink = new AaCompass.Sink() {
            @Override
            public int sendCompass(int bearingE6) {
                synchronized (sent) {
                    sent.add(Integer.valueOf(bearingE6));
                    if (bearingE6 == targetChangedE6[0]) changedLatch.countDown();
                }
                firstThree.countDown();
                return 0;
            }
        };

        ModContext mod = new ModContext();
        AaCompass.Coordinator coord = new AaCompass.Coordinator(20L, 45L);
        coord.onCarBearing(187.5f);
        check(coord.cachedBearingE6() == 187500000, "coordinator caches bearing before session start");

        coord.startSession(mod, sink);
        check(firstThree.await(1000L, TimeUnit.MILLISECONDS),
                "periodic compass reports keep Google Maps fresh while parked");
        synchronized (sent) {
            check(sent.get(0).intValue() == 187500000, "first report matches cached car heading");
        }

        targetChangedE6[0] = 90000000;
        long t0 = System.nanoTime();
        coord.onCarBearing(90f);
        check(changedLatch.await(500L, TimeUnit.MILLISECONDS), "heading change wakes worker immediately");
        long wakeMs = (System.nanoTime() - t0) / 1000000L;
        check(wakeMs < 250L, "heading change delivered promptly (" + wakeMs + " ms)");

        coord.stopSession();
        check(!coord.isSessionActive(), "stopSession terminates daemon worker cleanly");
        int countAfterStop;
        synchronized (sent) {
            countAfterStop = sent.size();
        }
        Thread.sleep(80L);
        synchronized (sent) {
            check(sent.size() == countAfterStop, "no compass sends occur after stopSession");
        }

        AaCompass.Coordinator coord2 = new AaCompass.Coordinator(20L, 40L);
        coord2.onCarBearing(45f);
        final CountDownLatch started2 = new CountDownLatch(1);
        coord2.startSession(mod, new AaCompass.Sink() {
            @Override
            public int sendCompass(int bearingE6) {
                started2.countDown();
                return 0;
            }
        });
        check(started2.await(500L, TimeUnit.MILLISECONDS), "second session started");
        mod.modEnabled = false;
        Thread.sleep(90L);
        check(!coord2.isSessionActive(), "disabling mod exits worker automatically");
        check("".equals(System.getProperty(AaCompass.PROP_AA_COMPASS_E6, "")),
                "disabling mod clears hmgapi.aa.compass_e6 JVM property");
        coord2.stopSession();
    }

    private static void testEndToEndNaviToGpm() throws Throwable {
        Map<String, Context> bus = new LinkedHashMap<String, Context>();
        Context naviCtx = new Context(Wireless.NAVIGATION, bus);
        Context gpmCtx = new Context(Wireless.GPM, bus);

        ModContext naviMod = new ModContext();
        ModContext gpmMod = new ModContext();

        // 1. Cold-boot DisplayType 8 updateTBTInfo(8, 0, 180.0f) MUST NOT broadcast fake 180.0 South!
        NaviBridge.testNow = 1000L;
        AaCompass.testNow = 1000L;
        NaviBridge bridge = NaviBridge.install(naviMod, new LoadedApp(Wireless.NAVIGATION, naviCtx), true,
                new String[] { NaviBridge.PT_TBT_INFO, NaviBridge.PT_SUB_INFO, NaviBridge.PT_SUB_INFO_B });
        MethodHook tbtHook = naviMod.hooks.get("framework.navigation_cluster.update_tbt_info");
        MethodHook subHook = naviMod.hooks.get("framework.navigation_cluster.update_tbt_sub_info");
        tbtHook.before(new Object(), 8, 0, 180.0f);
        check(Float.isNaN(bridge.lastCompassDeg()),
                "cold-boot DisplayType 8 updateTBTInfo(8, 0, 180.0f) never broadcasts bogus 180.0 South");

        // Real sub-info frame arrives at CompassDegree = 172.5 CCW (187.5 SSW)
        subHook.before(new Object(), 0f, -3, 15, -1, -1, 3, 3, 172.5f, 0);
        check(bridge.lastCompassDeg() == 187.5f, "updateTBTSubInfo extracts 187.5 deg SSW");

        // 2. HKMC_GPM loads later: installGpm sends REQUEST_COMPASS -> NaviBridge replies with CAR_COMPASS(187.5)
        AaCompass.Coordinator coord = AaCompass.installGpm(gpmMod, new LoadedApp(Wireless.GPM, gpmCtx));
        check(coord.cachedBearingE6() == 187500000,
                "startup REQUEST_COMPASS handshake populates parked heading in GPM immediately");

        MethodHook sensorInit = gpmMod.hooks.get("gpm.sensor_source.init");
        MethodHook destroy = gpmMod.hooks.get("gpm.receiver.destroy");
        MethodHook disconnected = gpmMod.hooks.get("gpm.receiver_service.disconnected");

        SubSensorSource sensorSource = new SubSensorSource();
        int[] offered = { 1, 3, 10, 13 };
        MethodHook.Param initParam = sensorInit.before(sensorSource, 0, 99L, offered, 128, new int[0], new int[0]);
        check(Arrays.equals((int[]) initParam.args[2], new int[] { 1, 3, 10, 13, 2 }),
                "gpm.sensor_source.init advertises SENSOR_COMPASS (2)");
        check(Integer.valueOf(136).equals(initParam.args[3]),
                "gpm.sensor_source.init upgrades locationCharacterization from DEAD_RECKONED (128) to 136 (+COMPASS_FUSION)");
        sensorInit.afterResult(sensorSource, Boolean.FALSE, initParam.args);
        check(!coord.isSessionActive() && sensorSource.snapshot().isEmpty(),
                "failed SensorSource.init does not start compass sender");

        sensorSource.latch = new CountDownLatch(1);
        sensorInit.afterResult(sensorSource, Boolean.TRUE, initParam.args);
        check(sensorSource.latch.await(1000L, TimeUnit.MILLISECONDS),
                "successful SensorSource.init immediately reports parked car compass");
        check(sensorSource.snapshot().get(0).equals("187500000:false:0:false:0"),
                "nativeReportCompassData called with exact (bearingE6, false, 0, false, 0) signature");

        // Live compass update during suppressed stock TBT
        NaviBridge.testNow = 2000L;
        AaCompass.testNow = 2000L;
        Intent phoneActive = new Intent(NaviBridge.ACTION_PHONE_TBT)
                .setPackage(Wireless.NAVIGATION)
                .putExtra(NaviBridge.EXTRA_SOURCE, NaviBridge.SOURCE_AA)
                .putExtra(NaviBridge.EXTRA_ACTIVE, true)
                .putExtra(NaviBridge.EXTRA_BAR, 60);
        gpmCtx.sendBroadcast(phoneActive);

        sensorSource.latch = new CountDownLatch(1);
        NaviBridge.testNow = 2500L;
        AaCompass.testNow = 2500L;
        MethodHook.Param supParam = subHook.before(new Object(), 0f, -3, 15, -1, -1, 3, 3, 270.0f, 0);
        check(supParam.isReturnEarly(), "stock TBT write suppressed while AA guides");
        check(sensorSource.latch.await(1000L, TimeUnit.MILLISECONDS),
                "live compass update still reaches Android Auto during suppressed stock TBT");
        List<String> snap = sensorSource.snapshot();
        check(snap.get(snap.size() - 1).equals("90000000:false:0:false:0"),
                "updated East heading (90_000_000 e6) reported to SensorSource");

        disconnected.before(new Object(), 1, false, 0);
        check(!coord.isSessionActive(), "gpm.receiver_service.disconnected stops compass sender");
        destroy.before(new Object());
        check(!coord.isSessionActive(), "subsequent gpm.receiver.destroy is idempotent");
        check(gpmMod.errors.isEmpty() && naviMod.errors.isEmpty(), "zero mod errors logged");

        NaviBridge.testNow = -1L;
        AaCompass.testNow = -1L;
    }

    private static void testPersistenceZeroGuardFallbackAndLocationSync() throws Throwable {
        File tmpDir = Files.createTempDirectory("aacompass-persist-").toFile();
        try {
            // --- Boot 1: Car parks at 97.5 deg ESE; stopSession flushes heading to disk ---
            AaCompass.testNow = 10000L;
            Map<String, Context> bus1 = new LinkedHashMap<String, Context>();
            Context gpmCtx1 = new Context(Wireless.GPM, bus1);
            gpmCtx1.filesDir = tmpDir;
            ModContext gpmMod1 = new ModContext();
            AaCompass.Coordinator coord1 = AaCompass.installGpm(gpmMod1, new LoadedApp(Wireless.GPM, gpmCtx1));
            check(coord1.cachedBearingE6() == -1, "fresh install starts with no persisted heading");

            gpmCtx1.deliver(new Intent(AaCompass.ACTION_CAR_COMPASS).putExtra(AaCompass.EXTRA_BEARING_DEG, 97.5f));
            coord1.stopSession();
            File savedFile = new File(tmpDir, AaCompass.PERSIST_FILE_NAME);
            check(savedFile.isFile() && AaCompass.readPersistedBearingE6(savedFile) == 97500000,
                    "parked heading (97.5 deg -> 97_500_000 e6) persisted atomically to GPM filesDir");

            // --- Boot 2 (183211 / 184551 reproduction): Application Context has empty LocationManager, while
            //     GalReceiverService (in ActivityThread.mServices) owns a separate per-ContextImpl LocationManager! ---
            AaCompass.testNow = 20000L;
            Map<String, Context> bus2 = new LinkedHashMap<String, Context>();
            Context gpmAppCtx2 = new Context(Wireless.GPM, bus2);
            gpmAppCtx2.filesDir = tmpDir;
            FakeLocationManager emptyAppLm = new FakeLocationManager();
            gpmAppCtx2.systemServices.put(Context.LOCATION_SERVICE, emptyAppLm);

            Context galServiceCtx2 = new Context("com.google.android.projection.service.GalReceiverService");
            FakeLocationManager serviceLm = new FakeLocationManager();
            galServiceCtx2.systemServices.put(Context.LOCATION_SERVICE, serviceLm);

            android.app.ActivityThread at = new android.app.ActivityThread();
            at.mInitialApplication = gpmAppCtx2;
            at.mServices.put("binder-gal-service", galServiceCtx2);
            android.app.ActivityThread.current = at;

            ModContext gpmMod2 = new ModContext();
            AaCompass.Coordinator coord2 = AaCompass.installGpm(gpmMod2, new LoadedApp(Wireless.GPM, gpmAppCtx2));
            check(coord2.cachedBearingE6() == 97500000,
                    "cold-boot GPM immediately restores persisted 97.5 deg heading at t=0ms without com.mnsoft.navi");
            check("97500000".equals(System.getProperty(AaCompass.PROP_AA_COMPASS_E6)),
                    "persisted 97.5 deg heading published immediately to hmgapi.aa.compass_e6");

            // Uninitialized 0.0 deg stationary wake reset (171218 bug) MUST be ignored while parked at 97.5 deg!
            gpmAppCtx2.deliver(new Intent(AaCompass.ACTION_CAR_COMPASS).putExtra(AaCompass.EXTRA_BEARING_DEG, 0.0f));
            check(coord2.cachedBearingE6() == 97500000,
                    "stationary 0.0 deg wake reset ignored when persisted heading (97.5 deg) > 30 deg from North");

            // Stationary NAVI_GPS_CHANGED (0 deg) while parked MUST also be ignored!
            gpmAppCtx2.deliver(new Intent(AaCompass.NAVI_GPS_ACTION).putExtra(AaCompass.NAVI_HEADING_EXTRA, 0));
            check(coord2.cachedBearingE6() == 97500000,
                    "stationary NAVI_GPS_CHANGED 0 deg ignored while parked");

            MethodHook sensorInit2 = gpmMod2.hooks.get("gpm.sensor_source.init");
            SubSensorSource ss2 = new SubSensorSource();
            ss2.latch = new CountDownLatch(1);
            MethodHook.Param pInit2 = sensorInit2.before(ss2, 0, 100L, new int[] { 1, 10, 13 }, 128, new int[0], new int[0]);
            sensorInit2.afterResult(ss2, Boolean.TRUE, pInit2.args);
            check(ss2.latch.await(1000L, TimeUnit.MILLISECONDS)
                            && ss2.snapshot().get(0).equals("97500000:false:0:false:0"),
                    "cold-boot AA session immediately sends persisted 97.5 deg compass packet");

            // Register GPM's GPS LocationListener on GalReceiverService's separate LocationManager (+690ms in 183211)
            RecordingGpmLocationListener gpmLocListener = new RecordingGpmLocationListener();
            FakeListenerTransport transport = serviceLm.requestUpdates(gpmLocListener);
            check(emptyAppLm.mListeners.isEmpty() && serviceLm.mListeners.size() == 1,
                    "GalReceiverService LocationListener lives on Service's separate LocationManager");
            check(AaCompass.wrapLocationListeners(gpmAppCtx2, ss2, coord2, gpmMod2) == 1,
                    "wrapLocationListeners discovers GalReceiverService's LocationManager via ActivityThread.mServices");
            check(AaCompass.wrapLocationListeners(gpmAppCtx2, ss2, coord2, gpmMod2) == 0,
                    "wrapLocationListeners is idempotent across multiple Contexts");

            // Stationary GPS fix WITHOUT bearing (speed = 0.0 m/s, hasBearing = false): stamps 97.5 deg without mutating caller!
            Location parkedNoBrg = new Location("gps");
            parkedNoBrg.setSpeed(0.0f);
            transport.deliver(parkedNoBrg);
            check(!parkedNoBrg.hasBearing() && gpmLocListener.seen.get(0).equals("0.0:true:97.5"),
                    "stationary bearing-less GPS fix (< 2 m/s) is stamped with 97.5 deg car compass heading");

            // Creeping out of parking spot in Reverse (speed = 1.2 m/s, noisy GPS track = 277.5 deg): stamped with 97.5 deg!
            Location creepLoc = new Location("gps");
            creepLoc.setSpeed(1.2f);
            creepLoc.setBearing(277.5f);
            transport.deliver(creepLoc);
            check(creepLoc.getBearing() == 277.5f && gpmLocListener.seen.get(1).equals("1.2:true:97.5"),
                    "low-speed parking maneuver (1.2 m/s < 2.0 m/s) overrides noisy GPS track with 97.5 deg car compass");

            // Driving at 8.5 m/s with com.mnsoft.navi still silent (> 5 s since any CAR_COMPASS):
            // 1) Location.bearing (277.5 deg) is preserved intact for Google Maps!
            // 2) Fallback updates AaCompass to 277.5 deg even without com.mnsoft.navi!
            AaCompass.testNow = 30000L;
            Location driveLoc = new Location("gps");
            driveLoc.setSpeed(8.5f);
            driveLoc.setBearing(277.5f);
            transport.deliver(driveLoc);
            check(gpmLocListener.seen.get(2).equals("8.5:true:277.5"),
                    "moving GPS fix (>= 2.0 m/s) preserves Location.bearing untouched");
            check(coord2.cachedBearingE6() == 277500000,
                    "moving GPS bearing updates AaCompass fallback when com.mnsoft.navi sub-info is silent");

            // Moving NAVI_GPS_CHANGED (185 deg) while sub-info is still silent also updates fallback!
            AaCompass.testNow = 31000L;
            gpmAppCtx2.deliver(new Intent(AaCompass.NAVI_GPS_ACTION).putExtra(AaCompass.NAVI_HEADING_EXTRA, 185));
            check(coord2.cachedBearingE6() == 185000000,
                    "moving NAVI_GPS_CHANGED updates heading when com.mnsoft.navi sub-info is absent");

            // Once com.mnsoft.navi emits dead-reckoned CAR_COMPASS (187.5 deg), NAVI_GPS_CHANGED defers to it!
            AaCompass.testNow = 31500L;
            gpmAppCtx2.deliver(new Intent(AaCompass.ACTION_CAR_COMPASS).putExtra(AaCompass.EXTRA_BEARING_DEG, 187.5f));
            AaCompass.testNow = 32500L;
            gpmAppCtx2.deliver(new Intent(AaCompass.NAVI_GPS_ACTION).putExtra(AaCompass.NAVI_HEADING_EXTRA, 170));
            check(coord2.cachedBearingE6() == 187500000,
                    "fresh dead-reckoned CAR_COMPASS takes priority over coarse NAVI_GPS_CHANGED");

            // Genuine North (0.0 deg) IS accepted once vehicle has moved on this boot!
            AaCompass.testNow = 33000L;
            gpmAppCtx2.deliver(new Intent(AaCompass.ACTION_CAR_COMPASS).putExtra(AaCompass.EXTRA_BEARING_DEG, 0.0f));
            check(coord2.cachedBearingE6() == 0,
                    "genuine 0.0 deg North accepted once vehicle movement has occurred");

            // Verify LocationManager.removeUpdates(originalListener) still finds and removes the transport cleanly!
            check(serviceLm.removeUpdates(gpmLocListener) == transport && serviceLm.mListeners.isEmpty(),
                    "LocationManager.removeUpdates(originalListener) succeeds cleanly on AA teardown");

            coord2.stopSession();
            check(AaCompass.readPersistedBearingE6(savedFile) == 0,
                    "stopSession flushes final heading to disk");
        } finally {
            android.app.ActivityThread.current = null;
            System.setProperty(AaCompass.PROP_AA_COMPASS_E6, "");
            AaCompass.testNow = -1L;
            File[] children = tmpDir.listFiles();
            if (children != null) {
                for (File f : children) f.delete();
            }
            tmpDir.delete();
        }
    }
}

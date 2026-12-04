package android.app;

import android.content.Context;

import java.util.LinkedHashMap;
import java.util.Map;

/** Minimal host stub for Android's ActivityThread process-wide service/activity maps. */
public final class ActivityThread {
    public static ActivityThread current;

    public Context mInitialApplication;
    public final Map<Object, Context> mServices = new LinkedHashMap<Object, Context>();
    public final Map<Object, Object> mActivities = new LinkedHashMap<Object, Object>();

    public static ActivityThread currentActivityThread() {
        return current;
    }
}

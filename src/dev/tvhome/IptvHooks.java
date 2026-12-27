package dev.tvhome;

import android.content.Context;

import java.lang.reflect.Method;

/**
 * IptvStore calls the data branch adds (change listeners, preload, when a channel was watched),
 * made by reflection so the UI builds against the scaffold store. Once both branches are merged
 * these can call IptvStore directly; until then a missing method does nothing.
 */
final class IptvHooks {

    private IptvHooks() {
    }

    /** Loads cached channel lists in the background (IptvStore.preload). */
    static void preload(Context c) {
        call("preload", new Class<?>[]{Context.class}, c.getApplicationContext());
    }

    /** listener runs after sources or channel lists change; on any thread, so post to the UI. */
    static void addListener(Runnable listener) {
        call("addListener", new Class<?>[]{Runnable.class}, listener);
    }

    static void removeListener(Runnable listener) {
        call("removeListener", new Class<?>[]{Runnable.class}, listener);
    }

    /** When the channel with this key last started playing, or 0 if unknown. */
    static long watchedAt(Context c, String key) {
        Object at = call("watchedAt", new Class<?>[]{Context.class, String.class}, c, key);
        return at instanceof Long ? (Long) at : 0;
    }

    private static Object call(String name, Class<?>[] types, Object... args) {
        try {
            Method method = IptvStore.class.getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(null, args);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}

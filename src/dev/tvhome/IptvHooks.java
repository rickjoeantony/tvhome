package dev.tvhome;

import android.content.Context;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

/**
 * IptvStore and IptvPlayer calls the data and player branches add (change listeners, preload,
 * when a channel was watched, playing with a zap list), made by reflection so the UI builds
 * against the scaffold. Once the branches are merged these can call them directly; until then a
 * missing method does nothing, or plays without the list.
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

    /** IptvPlayer.play, with channel up and down moving through zapList (the tab it was picked from). */
    static void play(Context c, IptvChannel channel, List<IptvChannel> zapList) {
        try {
            Method method = IptvPlayer.class.getDeclaredMethod("play", Context.class, IptvChannel.class, List.class);
            method.setAccessible(true);
            method.invoke(null, c, channel, zapList);
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause()
                    : new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            IptvPlayer.play(c, channel);
        }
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

package dev.tvhome;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A TV provider's sign-in state for its source (device id, keys, tokens, expiry), shared by every
 * thread that uses the provider: a key one thread renews is the key the next request sends.
 * IptvStore makes one per source and saves each change into the source, so it survives restarts
 * without ever reaching Prefs or a settings backup. Providers hold the session's lock while they
 * sign in or renew keys, so two threads never renew at once; reads never wait for that lock.
 */
final class OttSession {

    /** Replaced, never changed, under the object's lock; volatile so reads need no lock. */
    private volatile Map<String, String> values;
    private final Consumer<Map<String, String>> persist;
    /**
     * A page the user should open, such as the provider's device list after a device limit. Shown
     * in Settings only, never saved: these links usually carry a token.
     */
    volatile String helpUrl;

    OttSession(Map<String, String> initial, Consumer<Map<String, String>> persist) {
        this.values = initial == null ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(initial));
        this.persist = persist;
    }

    /** The value, or "" when it isn't set. Safe while another thread signs in. */
    String get(String key) {
        String v = values.get(key);
        return v == null ? "" : v;
    }

    /** Sets or, with null or "", removes the value; saved when it changed. */
    synchronized void put(String key, String value) {
        Map<String, String> one = new LinkedHashMap<>();
        one.put(key, value);
        putAll(one);
    }

    synchronized void putAll(Map<String, String> changes) {
        Map<String, String> next = new LinkedHashMap<>(values);
        boolean changed = false;
        for (Map.Entry<String, String> e : changes.entrySet()) {
            String v = e.getValue();
            changed |= v == null || v.isEmpty() ? next.remove(e.getKey()) != null
                    : !v.equals(next.put(e.getKey(), v));
        }
        if (changed) {
            values = Collections.unmodifiableMap(next);
            if (persist != null) {
                persist.accept(new LinkedHashMap<>(next));
            }
        }
    }

    synchronized void clear() {
        if (!values.isEmpty()) {
            values = Collections.emptyMap();
            if (persist != null) {
                persist.accept(new LinkedHashMap<>());
            }
        }
        helpUrl = null;
    }

    Map<String, String> snapshot() {
        return new LinkedHashMap<>(values);
    }
}

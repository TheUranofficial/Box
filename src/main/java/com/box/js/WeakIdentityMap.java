package com.box.js;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;

/** Weak identity keys for collections owned by a single JS execution thread.
 * Values remain strong; indirect value-to-key cycles require ephemeron support
 * from the collector. A direct key-as-value entry uses a marker instead.
 */
final class WeakIdentityMap {
    private static final Object SELF = new Object();
    private final ReferenceQueue<Object> queue = new ReferenceQueue<>();
    private final Map<Key, Object> entries = new HashMap<>();
    // Hashing/equality invokes no user code, so a cleared reusable lookup avoids
    // allocating a reference for every read without creating a reentrancy seam.
    private final Lookup lookup = new Lookup();

    private static final class Key extends WeakReference<Object> {
        private final int hash;
        Key(Object value, ReferenceQueue<Object> queue) {
            super(value, queue); hash = System.identityHashCode(value);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            Object value = get();
            return value != null && ((other instanceof Key key && value == key.get())
                    || (other instanceof Lookup probe && value == probe.value));
        }
    }

    private static final class Lookup {
        Object value;
        @Override public int hashCode() { return System.identityHashCode(value); }
        @Override public boolean equals(Object other) {
            return this == other || (other instanceof Key key && value != null && value == key.get());
        }
    }

    private void drain() {
        Reference<?> key;
        while ((key = queue.poll()) != null) entries.remove(key);
    }

    void put(Object key, Object value) {
        drain();
        try { entries.put(new Key(key, queue), value == key ? SELF : value); }
        finally { Reference.reachabilityFence(key); }
    }

    Object getOrDefault(Object key, Object fallback) {
        drain(); lookup.value = key;
        try {
            Object value = entries.getOrDefault(lookup, fallback);
            return value == SELF ? key : value;
        } finally { lookup.value = null; Reference.reachabilityFence(key); }
    }

    boolean containsKey(Object key) {
        drain(); lookup.value = key;
        try { return entries.containsKey(lookup); }
        finally { lookup.value = null; Reference.reachabilityFence(key); }
    }

    boolean remove(Object key) {
        drain(); lookup.value = key;
        try {
            if (!entries.containsKey(lookup)) return false;
            entries.remove(lookup); return true;
        } finally { lookup.value = null; Reference.reachabilityFence(key); }
    }
}

package makamys.neodymium.lod;

import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Open-addressing hash map from primitive {@code long} keys to non-null values (linear probing, backward
 * shift deletion). Avoids the boxing and pointer chasing of {@code HashMap<Long, V>} in hot lookups.
 * Not thread-safe; values must not be null.
 */
final class LongObjMap<V> {
    private long[] keys;
    private Object[] vals;
    private int size, mask;

    LongObjMap() {
        this(1024);
    }

    LongObjMap(int capacity) {
        int cap = Integer.highestOneBit(Math.max(16, capacity) - 1) << 1;
        keys = new long[cap];
        vals = new Object[cap];
        mask = cap - 1;
    }

    private static int hash(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return (int) k;
    }

    @SuppressWarnings("unchecked")
    V get(long key) {
        int i = hash(key) & mask;
        Object v;
        while ((v = vals[i]) != null) {
            if (keys[i] == key)
                return (V) v;
            i = (i + 1) & mask;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    V put(long key, V value) {
        if (value == null)
            throw new NullPointerException();
        if ((size + 1) * 2 > keys.length)
            rehash(keys.length * 2);
        int i = hash(key) & mask;
        Object v;
        while ((v = vals[i]) != null) {
            if (keys[i] == key) {
                vals[i] = value;
                return (V) v;
            }
            i = (i + 1) & mask;
        }
        keys[i] = key;
        vals[i] = value;
        size++;
        return null;
    }

    @SuppressWarnings("unchecked")
    V remove(long key) {
        int i = hash(key) & mask;
        Object v;
        while ((v = vals[i]) != null) {
            if (keys[i] == key) {
                deleteAt(i);
                size--;
                return (V) v;
            }
            i = (i + 1) & mask;
        }
        return null;
    }

    /** Backward shift deletion: moves later entries of the probe run into the hole. */
    private void deleteAt(int hole) {
        int i = hole;
        while (true) {
            i = (i + 1) & mask;
            if (vals[i] == null)
                break;
            int home = hash(keys[i]) & mask;
            // Move the entry if its home is not cyclically within (hole, i].
            if (hole <= i ? (home <= hole || home > i) : (home <= hole && home > i)) {
                keys[hole] = keys[i];
                vals[hole] = vals[i];
                hole = i;
            }
        }
        vals[hole] = null;
    }

    private void rehash(int cap) {
        long[] ok = keys;
        Object[] ov = vals;
        keys = new long[cap];
        vals = new Object[cap];
        mask = cap - 1;
        for (int i = 0; i < ok.length; i++) {
            if (ov[i] == null)
                continue;
            int j = hash(ok[i]) & mask;
            while (vals[j] != null)
                j = (j + 1) & mask;
            keys[j] = ok[i];
            vals[j] = ov[i];
        }
    }

    int size() {
        return size;
    }

    void clear() {
        Arrays.fill(vals, null);
        size = 0;
    }

    /** The values, in table order. The map must not be modified while iterating. */
    Iterable<V> values() {
        return () -> new Iterator<V>() {
            int i = advance(0);

            private int advance(int from) {
                while (from < vals.length && vals[from] == null)
                    from++;
                return from;
            }

            @Override
            public boolean hasNext() {
                return i < vals.length;
            }

            @Override
            @SuppressWarnings("unchecked")
            public V next() {
                if (i >= vals.length)
                    throw new NoSuchElementException();
                V v = (V) vals[i];
                i = advance(i + 1);
                return v;
            }
        };
    }
}

package org.researchzosho.files;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The records of encrypted files this process has opened, kept clear in memory so a record read again is not opened again. One for the
 * process, each entry under its root's keys and its file's whole id; never written anywhere. Held up to {@link #capacity()} bytes, by default the smaller of a quarter of the heap and 512 MB (the
 * system property {@code researchzosho.layer.cache}, in bytes, for the tests and the bench); past that the oldest not used since it was
 * last looked at go first (a clock). An entry is used only after the record's nonce on disk is read again and found the same, so a record
 * another process wrote since is never answered from here. A record's clear bytes are zeroed when it leaves.
 */
final class ChunkCache {
    private ChunkCache() { }

    /**
     * An entry's key: the root's keys (the object, by its identity: a record opened under one library is never answered to another, nor to a
     * root whose keys were read again), the whole 32-byte file id, the record's number. Never a key's bytes.
     */
    record Key(Object root, long id0, long id1, long id2, long id3, long record) {
        @Override public boolean equals(Object o) { return o instanceof Key k && k.root == root && k.id0 == id0 && k.id1 == id1 && k.id2 == id2 && k.id3 == id3 && k.record == record; }
        @Override public int hashCode() { return (int) (System.identityHashCode(root) * 31L + Long.hashCode(id0) * 17L + Long.hashCode(id2) + record); }
        @Override public String toString() { return "record " + record; }
    }

    /** A record's clear bytes and the nonce it was sealed with. */
    static final class Entry {
        final long n0; final int n1; final byte[] plain;
        volatile boolean used = true;
        boolean gone;
        Entry(long n0, int n1, byte[] plain) { this.n0 = n0; this.n1 = n1; this.plain = plain; }
        /** Copies {@code len} bytes from {@code from} into {@code dst} at {@code at}; false when the entry has left meanwhile. */
        synchronized boolean copy(int from, byte[] dst, int at, int len) {
            if (gone) return false;
            System.arraycopy(plain, from, dst, at, len);
            return true;
        }
        synchronized void drop() { gone = true; Arrays.fill(plain, (byte) 0); }
    }

    private static final ConcurrentHashMap<Key, Entry> MAP = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedQueue<Key> CLOCK = new ConcurrentLinkedQueue<>();
    private static final AtomicLong HELD = new AtomicLong();
    private static volatile long capacity = -1;

    static long capacity() {
        long c = capacity;
        if (c >= 0) return c;
        String v = System.getProperty("researchzosho.layer.cache");
        long d = Math.min(Runtime.getRuntime().maxMemory() / 4, 512L << 20);
        try { c = v == null || v.isBlank() ? d : Long.parseLong(v.strip()); } catch (NumberFormatException e) { c = d; }
        return capacity = Math.max(0, c);
    }

    static Entry get(Key k) {
        Entry e = MAP.get(k);
        if (e != null) e.used = true;
        return e;
    }

    static void put(Key k, long n0, int n1, byte[] plain) {
        if (capacity() == 0) return;
        Entry e = new Entry(n0, n1, plain);
        Entry old = MAP.put(k, e);
        if (old != null) { HELD.addAndGet(-old.plain.length); old.drop(); } else CLOCK.add(k);
        if (HELD.addAndGet(plain.length) > capacity()) evict();
    }

    private static void evict() {
        for (int turns = 0; HELD.get() > capacity() && turns < 1 << 20; turns++) {
            Key k = CLOCK.poll();
            if (k == null) return;
            Entry e = MAP.get(k);
            if (e == null) continue;
            if (e.used) { e.used = false; CLOCK.add(k); continue; }
            if (MAP.remove(k, e)) { HELD.addAndGet(-e.plain.length); e.drop(); }
        }
    }

    /** What is held under one root's keys (the object), zeroed: its key was let go (a library removed for good). */
    static void drop(Object root) {
        for (Key k : MAP.keySet()) if (k.root == root) { Entry e = MAP.remove(k); if (e != null) { HELD.addAndGet(-e.plain.length); e.drop(); } }
    }

    /** Everything held, zeroed (a test's clean start). */
    static void clear() {
        for (Key k : MAP.keySet()) { Entry e = MAP.remove(k); if (e != null) { HELD.addAndGet(-e.plain.length); e.drop(); } }
        CLOCK.clear();
    }

    static long held() { return HELD.get(); }
}

package org.researchzosho.files;

import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLockInterruptionException;
import java.nio.channels.FileLock;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A file channel of an encrypted root ({@link Seal}): read and written by clear position, its size the clear size, every write on disk
 * before it returns (another process sees it, as with a plain file).
 *
 * <p>A write reads the records it changes, changes them, seals each again with a new nonce and writes them in place, all under the layer's
 * own lock on the file: byte 2^62 of the file on disk, taken through this channel's own descriptor (a second descriptor closed would drop
 * the program's own locks on some systems), after a lock inside this process (Java refuses two overlapping locks in one process). So two
 * processes appending to one log take turns, each line whole. The program's own locks lie above the layer's byte, on every system: a lock
 * of the program's on bytes p .. p + n of a file is taken on bytes 2^62 + 1 + p .. 2^62 + 1 + p + n of the file on disk, where no byte of
 * a file ever lies. Between two that lock, it is a plain file's lock (another process's or another channel's lock on the same bytes is
 * refused), and it never stops a read or a write: on Windows a lock forbids every other descriptor to read or write the bytes it covers,
 * and the layer reads a file's header and whole records through each channel's own descriptor. A read takes no lock: a record that does
 * not check is read again under a shared lock (a writer may have been half way through it), and only then said to be changed. A record
 * read is kept in {@link ChunkCache}, checked against its nonce on disk before it is used again.
 *
 * <p>The header is written when the file is made. A file emptied (truncated to nothing, as a rewrite whole does) is given a new header,
 * so a new file id and a new key; a writer reads the header again under the lock before each write, and a reader whose record does not
 * check reads it again, so a process that has the file open follows. No memory-mapping (what a mapping would hold is the ciphertext).
 */
final class SealedChannel extends FileChannel {
    static final long LAYER_BYTE = 1L << 62;
    private static final ReentrantLock[] STRIPES = new ReentrantLock[64];
    static { for (int i = 0; i < STRIPES.length; i++) STRIPES[i] = new ReentrantLock(); }
    private static final ThreadLocal<byte[]> RECORD = ThreadLocal.withInitial(() -> new byte[Seal.PAGE]);
    private static final ThreadLocal<ByteBuffer> NONCE = ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(Seal.NONCE));
    private static final int BATCH = 64;

    private final SealedRoot root;
    private final FileChannel d;
    private final Path clear;
    private final boolean readable, writable, append;
    private final Object lockKey;
    private volatile Head head;
    private final Object positionLock = new Object();
    private long position;
    /**
     * The clear size last seen through this channel (-1 before the first look): a read wholly inside it needs no new look at the length. A
     * file another process made longer is looked at again when a read reaches past it; one it cut or wrote again shows as a record that
     * does not check, and the read under the lock looks afresh.
     */
    private volatile long known = -1;
    /**
     * The channel of a stream (Files.newInputStream, newOutputStream, and what Files.readAllBytes reads by): an interrupt of the thread
     * neither stops nor closes it, as the JDK's own channels under those calls are not stopped (FileChannelImpl.setUninterruptible, not
     * reachable outside the JDK). Each step of such a channel runs on a thread of {@link #CALM} that nobody interrupts; the caller waits
     * for it whatever interrupts it meanwhile, and keeps its interrupt. A channel opened as a channel (FileChannel.open,
     * Files.newByteChannel) is closed by an interrupt, as the platform's is.
     */
    private volatile boolean calm;

    private static final String CALM_NAME = "file-layer-stream";
    private static final ExecutorService CALM = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, CALM_NAME); t.setDaemon(true); return t; });

    /** This channel as a stream's (see {@link #calm}). */
    SealedChannel calm() { calm = true; return this; }

    private <T> T calmly(Step<T> step) throws IOException {
        if (calm) return untouched(step);
        try { return step.run(); }
        catch (ClosedByInterruptException e) { try { close(); } catch (IOException ignored) { } throw e; }   // an interrupt closed the platform's channel: this one is closed too, as a plain one is
        catch (FileLockInterruptionException e) {   // met at the layer's lock: what the platform's own call would have said
            try { close(); } catch (IOException ignored) { }
            throw new ClosedByInterruptException();
        }
    }

    /**
     * {@code step} on a thread nobody interrupts, waited for whatever interrupts the caller; the caller keeps its interrupt. The layer's
     * own book-keeping (a long name's record read or written, a header written when a file is opened) runs so, whoever asks. A thread
     * that holds one of the layer's locks runs it where it is: it is the layer's own step already, and the step's closes wait for it.
     */
    static <T> T untouched(Step<T> step) throws IOException {
        if (HELD.get()[0] > 0 || Thread.currentThread().getName().equals(CALM_NAME)) return step.run();
        Future<T> f = CALM.submit(step::run);
        boolean interrupted = false;
        try {
            while (true) {
                try { return f.get(); }
                catch (InterruptedException e) { interrupted = true; }
                catch (ExecutionException e) {
                    Throwable c = e.getCause();
                    if (c instanceof IOException io) throw io;
                    if (c instanceof RuntimeException r) throw r;
                    if (c instanceof Error err) throw err;
                    throw new IOException(c);
                }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    /** A header as read, with the key it gives. */
    private record Head(byte[] bytes, SecretKeySpec key, Seal.Keys keys, long id0, long id1, long id2, long id3) {
        static Head of(byte[] h, Seal.Keys k) {
            ByteBuffer b = ByteBuffer.wrap(h);
            return new Head(h, k.fileKey(h), k, b.getLong(16), b.getLong(24), b.getLong(32), b.getLong(40));
        }
        @Override public String toString() { return "a header"; }   // never a word of a key, nor a hash of one
    }

    /** A record that did not check, or a length that was not whole: maybe a writer half way through. */
    private static final class Torn extends Exception {
        Torn(String why) { super(why, null, false, false); }
    }

    SealedChannel(SealedRoot root, FileChannel d, Path clear, boolean readable, boolean writable, boolean append, Object lockKey) {
        this.root = root; this.d = d; this.clear = clear; this.readable = readable; this.writable = writable; this.append = append; this.lockKey = lockKey;
    }

    private ChangedOnDisk changed(String why) { return new ChangedOnDisk(String.valueOf(clear), why); }

    private void ensureOpen() throws IOException { if (!isOpen()) throw new ClosedChannelException(); }

    // ---- the layer's lock ----

    @FunctionalInterface interface Step<T> { T run() throws IOException; }

    private <T> T locked(boolean shared, Step<T> step) throws IOException { return underLock(d, lockKey, shared, step); }

    /**
     * {@code step} under the layer's own lock on the file {@code d} is open on: the lock inside this process for {@code key} (the file's key,
     * else its path), then byte 2^62 of the file through {@code d} (open for reading for a shared lock, for writing for an exclusive one).
     */
    static <T> T underLock(FileChannel d, Object key, boolean shared, Step<T> step) throws IOException {
        ReentrantLock s = stripe(key);
        int[] held = HELD.get();
        s.lock();
        held[0]++;
        try (FileLock ignored = d.lock(LAYER_BYTE, 1, shared)) { return step.run(); }
        finally {
            held[0]--;
            s.unlock();
            if (held[0] == 0) closeLater();
        }
    }

    static ReentrantLock stripe(Object key) { return STRIPES[(key.hashCode() & 0x7fffffff) % STRIPES.length]; }

    /**
     * A descriptor of a library's file closed by the layer (a channel's, the guard's, a long name's record): under the same lock inside
     * this process the layer's own lock on that file is taken under. On POSIX, closing any descriptor of a file lets go every lock the
     * process holds on it, the layer's at byte 2^62 among them; so no close of a file falls inside another thread's step that holds its
     * lock: it waits until the step lets the lock go. A thread that closes one while it holds a lock of the layer itself closes it once it
     * holds none (so a close never takes a second of these locks while it holds one).
     */
    static void closeUnderLock(Object key, AutoCloseable d) throws IOException {
        if (HELD.get()[0] > 0) { LATER.get().add(new Deferred(key, d)); return; }
        ReentrantLock s = stripe(key);
        s.lock();
        try { d.close(); }
        catch (IOException | RuntimeException e) { throw e; }
        catch (Exception e) { throw new IOException(e); }
        finally { s.unlock(); }
    }

    /**
     * {@code step}, which opens and closes a descriptor of a library's file outside a channel (the platform's own setting of a time or of
     * a mode does), under the lock inside this process the layer's lock on that file is taken under: so its close never falls inside
     * another thread's held lock. Where it is from inside one of the layer's own steps, it runs as it is.
     */
    static <T> T underStripe(Object key, Step<T> step) throws IOException {
        if (HELD.get()[0] > 0) return step.run();
        ReentrantLock s = stripe(key);
        s.lock();
        try { return step.run(); } finally { s.unlock(); }
    }

    private record Deferred(Object key, AutoCloseable d) { }

    /** How many of the layer's locks this thread holds, and what it closed meanwhile. */
    private static final ThreadLocal<int[]> HELD = ThreadLocal.withInitial(() -> new int[1]);
    private static final ThreadLocal<List<Deferred>> LATER = ThreadLocal.withInitial(ArrayList::new);

    private static void closeLater() {
        List<Deferred> l = LATER.get();
        while (!l.isEmpty()) {
            Deferred c = l.remove(l.size() - 1);
            try { closeUnderLock(c.key, c.d); } catch (IOException ignored) { }
        }
    }

    // ---- the header ----

    private void readFully(ByteBuffer b, long at) throws IOException {
        while (b.hasRemaining()) if (d.read(b, at + b.position()) < 0) break;
    }

    /** The header on disk now (null for a file of 0 bytes); an error when it does not check. */
    private Head readHead() throws IOException {
        long len = d.size();
        if (len == 0) return null;
        ByteBuffer b = ByteBuffer.allocate(Seal.HEADER);
        readFully(b, 0);
        byte[] h = b.array();
        if (!Arrays.equals(h, 0, Math.min(4, b.position()), Seal.MAGIC, 0, Math.min(4, b.position()))) throw changed("it was not written by the library's file layer");
        if (b.hasRemaining()) throw changed("it was cut");
        Head cur = head;
        if (cur != null && Arrays.equals(cur.bytes, h)) return cur;
        Seal.Keys k = root.keys(clear);
        String why = k.headerProblem(h, Seal.KIND_CONTENT);
        if (why != null) throw changed(why);
        return head = Head.of(h, k);
    }

    private Head head() throws IOException { Head h = head; return h != null ? h : readHead(); }

    /** Under the lock: the header, made when the file is empty. */
    private Head headForWrite() throws IOException {
        if (d.size() != 0) return readHead();
        Seal.Keys k = root.keys(clear);
        byte[] h = k.newHeader(Seal.KIND_CONTENT);
        ByteBuffer b = ByteBuffer.wrap(h);
        while (b.hasRemaining()) d.write(b, b.position());
        return head = Head.of(h, k);
    }

    /** Called when the channel is opened for writing: the header written now (a file made empty, a lock file), and emptied when asked. */
    void opened(boolean truncate) throws IOException {
        untouched(() -> locked(false, () -> { headForWrite(); if (truncate) truncateLocked(0); return null; }));   // an open is not stopped by an interrupt, on the platform either
    }

    // ---- records ----

    private static ChunkCache.Key key(Head h, long i) { return new ChunkCache.Key(h.keys, h.id0, h.id1, h.id2, h.id3, i); }

    /**
     * Bytes {@code in}..{@code in + n} of record {@code i} (clear length {@code clen}) into {@code dst} at {@code at}: from the cache when
     * its nonce is still the one on disk, else read and opened.
     */
    private void recordInto(Head h, long i, int clen, int in, byte[] dst, int at, int n) throws IOException, Torn {
        long where = Seal.recordAt(i);
        ChunkCache.Key k = key(h, i);
        ChunkCache.Entry e = ChunkCache.get(k);
        if (e != null && e.plain.length == clen) {
            ByteBuffer nb = NONCE.get();
            nb.clear();
            readFully(nb, where);
            if (!nb.hasRemaining() && nb.getLong(0) == e.n0 && nb.getInt(8) == e.n1 && e.copy(in, dst, at, n)) return;
        }
        byte[] rec = RECORD.get();
        ByteBuffer rb = ByteBuffer.wrap(rec, 0, clen + Seal.OVER);
        readFully(rb, where);
        if (rb.hasRemaining()) throw new Torn("it was cut");
        byte[] plain = new byte[clen];
        if (!Seal.open(h.key, h.bytes, i, rec, clen + Seal.OVER, plain)) throw new Torn("a part of it was changed outside the library");
        System.arraycopy(plain, in, dst, at, n);
        ChunkCache.put(k, ByteBuffer.wrap(rec).getLong(0), ByteBuffer.wrap(rec).getInt(8), plain);
    }

    // ---- reading ----

    @Override public int read(ByteBuffer dst, long pos) throws IOException { return calmly(() -> readCalm(dst, pos)); }

    private int readCalm(ByteBuffer dst, long pos) throws IOException {
        if (pos < 0) throw new IllegalArgumentException("Negative position");
        ensureOpen();
        if (!readable) throw new NonReadableChannelException();
        int at = dst.position();
        try { return readAt(dst, pos, false); }
        catch (Torn t) {
            dst.position(at);
            return locked(true, () -> {
                try { return readAt(dst, pos, true); }
                catch (Torn again) { throw changed(again.getMessage()); }
            });
        }
    }

    private int readAt(ByteBuffer dst, long pos, boolean locked) throws IOException, Torn {
        if (!dst.hasRemaining()) return 0;   // as a plain channel: no room, nothing read, wherever the position is
        long k = known;
        long size = !locked && k >= 0 && pos + dst.remaining() <= k ? k : (known = Seal.clearSize(d.size()));
        if (size < 0) { if (locked) readHead(); throw new Torn("it was cut"); }   // the header first: a folder, or a file the layer did not write, says so
        if (pos >= size) return -1;
        Head h;
        if (locked) h = readHead();
        else try { h = head(); } catch (ChangedOnDisk first) { throw new Torn(first.getReason()); }   // read again under the lock before it is called changed: a writer may have been writing it
        if (h == null) return -1;
        int want = (int) Math.min(dst.remaining(), size - pos), done = 0;
        byte[] into = dst.hasArray() ? dst.array() : new byte[want];
        int base = dst.hasArray() ? dst.arrayOffset() + dst.position() : 0;
        try {
            while (done < want) {
                long p = pos + done, i = Seal.recordOf(p), start = Seal.clearStart(i);
                int clen = (int) Math.min(Seal.capacity(i), size - start), in = (int) (p - start), n = Math.min(want - done, clen - in);
                recordInto(h, i, clen, in, into, base + done, n);
                done += n;
            }
        } catch (Torn t) {
            if (!locked) throw t;
            Head now = readHead();   // the file was emptied and written again since this channel read its header
            if (now == null || now == h) throw t;
            return readAt(dst, pos, true);
        }
        if (dst.hasArray()) dst.position(dst.position() + want); else dst.put(into, 0, want);
        return want;
    }

    @Override public int read(ByteBuffer dst) throws IOException {
        synchronized (positionLock) {
            int n = read(dst, position);   // calmly, in read(dst, pos)
            if (n > 0) position += n;
            return n;
        }
    }

    @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
        synchronized (positionLock) {
            long total = 0;
            for (int i = offset; i < offset + length; i++) {
                if (!dsts[i].hasRemaining()) continue;
                int n = read(dsts[i]);
                if (n < 0) return total == 0 ? -1 : total;
                total += n;
                if (dsts[i].hasRemaining()) break;
            }
            return total;
        }
    }

    // ---- writing ----

    @Override public int write(ByteBuffer src, long pos) throws IOException { return calmly(() -> writeCalm(src, pos)); }

    private int writeCalm(ByteBuffer src, long pos) throws IOException {
        if (pos < 0) throw new IllegalArgumentException("Negative position");
        ensureOpen();
        if (!writable) throw new NonWritableChannelException();
        long[] end = new long[1];
        return locked(false, () -> writeLocked(src, pos, false, end));
    }

    @Override public int write(ByteBuffer src) throws IOException {
        ensureOpen();
        if (!writable) throw new NonWritableChannelException();
        synchronized (positionLock) {
            long[] end = new long[1];
            long at = position;
            int n = calmly(() -> locked(false, () -> writeLocked(src, at, append, end)));
            position = append ? end[0] : at + n;
            return n;
        }
    }

    @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
        long total = 0;
        for (int i = offset; i < offset + length; i++) total += write(srcs[i]);
        return total;
    }

    /** Under the lock: {@code src} written at {@code pos} (at the clear end when {@code atEnd}); the new end into {@code end[0]}. */
    private int writeLocked(ByteBuffer src, long pos, boolean atEnd, long[] end) throws IOException {
        Head h = headForWrite();
        long size = Seal.clearSize(d.size());
        if (size < 0) throw changed("its last part is torn (cut back to what checks with the layer's repair before writing to it)");
        if (atEnd) pos = size;
        int n = src.remaining();
        if (n == 0) { end[0] = size; return 0; }
        byte[] data = new byte[n];
        src.get(data);
        writeRange(h, size, pos, data);
        Arrays.fill(data, (byte) 0);
        end[0] = Math.max(size, pos + n);
        known = end[0];
        return n;
    }

    private void writeRange(Head h, long size, long pos, byte[] data) throws IOException {
        long end = pos + data.length, first = Seal.recordOf(Math.min(pos, size)), last = Seal.recordOf(end - 1);
        byte[] batch = new byte[(int) Math.min(BATCH, last - first + 1) * Seal.PAGE];
        int filled = 0;
        long batchAt = Seal.recordAt(first);
        for (long i = first; i <= last; i++) {
            long start = Seal.clearStart(i);
            int cap = Seal.capacity(i);
            int oldLen = (int) Math.max(0, Math.min(cap, size - start));
            int newLen = (int) Math.max(oldLen, Math.min(cap, end - start));
            byte[] plain = new byte[newLen];
            boolean whole = pos <= start && end >= start + oldLen;
            if (oldLen > 0 && !whole) {
                try { recordInto(h, i, oldLen, 0, plain, 0, oldLen); }
                catch (Torn t) { throw changed(t.getMessage()); }
            }
            long a = Math.max(start, pos), b = Math.min(start + newLen, end);
            if (a < b) System.arraycopy(data, (int) (a - pos), plain, (int) (a - start), (int) (b - a));
            byte[] rec = RECORD.get();
            int rl = Seal.seal(h.key, h.bytes, i, plain, 0, newLen, rec);
            System.arraycopy(rec, 0, batch, filled, rl);
            filled += rl;
            if (newLen < cap) ChunkCache.put(key(h, i), ByteBuffer.wrap(rec).getLong(0), ByteBuffer.wrap(rec).getInt(8), plain);
            else Arrays.fill(plain, (byte) 0);
            // the batch goes out when the next record might not fit: record 0 is shorter than a page (the header lies before it), so a
            // batch that begins there never fills to its exact length, and one long write from the file's start ran past it (2026-12-10)
            if (filled + Seal.PAGE > batch.length || i == last) {
                if (Layer.HOOKS != null) Layer.HOOKS.midWrite();   // a test's hook: an interrupt arriving in the middle of a write
                ByteBuffer w = ByteBuffer.wrap(batch, 0, filled);
                while (w.hasRemaining()) d.write(w, batchAt + w.position());
                batchAt = Seal.recordAt(i + 1);
                filled = 0;
            }
        }
        Arrays.fill(batch, (byte) 0);
    }

    // ---- size, truncation ----

    @Override public long size() throws IOException { return calmly(this::sizeCalm); }

    private long sizeCalm() throws IOException {
        ensureOpen();
        long s = Seal.clearSize(d.size());
        if (s >= 0) return s;
        s = locked(true, () -> Seal.clearSize(d.size()));
        if (s >= 0) return s;
        readHead();   // a folder, or a file the layer did not write, says so
        throw changed("it was cut");
    }

    @Override public FileChannel truncate(long n) throws IOException {
        if (n < 0) throw new IllegalArgumentException("Negative size");
        ensureOpen();
        if (!writable) throw new NonWritableChannelException();
        calmly(() -> locked(false, () -> { truncateLocked(n); return null; }));
        synchronized (positionLock) { if (position > n) position = n; }
        return this;
    }

    private void truncateLocked(long n) throws IOException {
        known = -1;
        Head h = readHead();
        if (h == null) return;
        long size = Seal.clearSize(d.size());
        if (size < 0) throw changed("it was cut");
        if (n >= size) return;
        if (n == 0) {   // emptied: a new header, so a new file id and a new key; a crash between leaves the old header and no records
            d.truncate(Seal.HEADER);
            Seal.Keys k = root.keys(clear);
            byte[] nh = k.newHeader(Seal.KIND_CONTENT);
            ByteBuffer b = ByteBuffer.wrap(nh);
            while (b.hasRemaining()) d.write(b, b.position());
            head = Head.of(nh, k);
            return;
        }
        long i = Seal.recordOf(n - 1), start = Seal.clearStart(i);
        int keep = (int) (n - start), cap = Seal.capacity(i);
        if (keep == cap) { d.truncate(Seal.recordAt(i) + Seal.PAGE - (i == 0 ? Seal.HEADER : 0)); return; }
        int had = (int) Math.min(cap, size - start);
        byte[] plain = new byte[had];
        try { recordInto(h, i, had, 0, plain, 0, had); } catch (Torn t) { throw changed(t.getMessage()); }
        d.truncate(Seal.recordAt(i));
        byte[] rec = RECORD.get();
        int rl = Seal.seal(h.key, h.bytes, i, plain, 0, keep, rec);
        ByteBuffer w = ByteBuffer.wrap(rec, 0, rl);
        while (w.hasRemaining()) d.write(w, Seal.recordAt(i) + w.position());
        ChunkCache.put(key(h, i), ByteBuffer.wrap(rec).getLong(0), ByteBuffer.wrap(rec).getInt(8), Arrays.copyOf(plain, keep));
        Arrays.fill(plain, (byte) 0);
    }

    // ---- position ----

    @Override public long position() throws IOException {
        ensureOpen();
        synchronized (positionLock) { return append ? size() : position; }
    }

    @Override public FileChannel position(long p) throws IOException {
        if (p < 0) throw new IllegalArgumentException("Negative position");
        ensureOpen();
        synchronized (positionLock) { position = p; }
        return this;
    }

    @Override public void force(boolean metaData) throws IOException { ensureOpen(); calmly(() -> { d.force(metaData); return null; }); }

    @Override public long transferTo(long pos, long count, WritableByteChannel target) throws IOException {
        if (pos < 0 || count < 0) throw new IllegalArgumentException();
        long done = 0;
        ByteBuffer b = ByteBuffer.allocate(64 * 1024);
        while (done < count) {
            b.clear().limit((int) Math.min(b.capacity(), count - done));
            int n = read(b, pos + done);
            if (n <= 0) break;
            b.flip();
            while (b.hasRemaining()) target.write(b);
            done += n;
        }
        return done;
    }

    @Override public long transferFrom(ReadableByteChannel src, long pos, long count) throws IOException {
        if (pos < 0 || count < 0) throw new IllegalArgumentException();
        if (pos > size()) return 0;
        long done = 0;
        ByteBuffer b = ByteBuffer.allocate(64 * 1024);
        while (done < count) {
            b.clear().limit((int) Math.min(b.capacity(), count - done));
            int n = src.read(b);
            if (n <= 0) break;
            b.flip();
            while (b.hasRemaining()) done += write(b, pos + done);
        }
        return done;
    }

    @Override public MappedByteBuffer map(MapMode mode, long position, long size) {
        Strict.refused("a memory-mapping", clear);
        throw new UnsupportedOperationException("A file of an encrypted library is read by position, not memory-mapped.");
    }

    // ---- the program's own locks: passed on above the layer's byte ----

    /** Where the program's own locks lie on disk: the program's lock on byte p of a file is taken on byte PROGRAM_BASE + p, past the layer's. */
    static final long PROGRAM_BASE = LAYER_BYTE + 1;
    /** How far from byte 0 a program's lock reaches, so that its place on disk stays within the positions a file has. */
    static final long PROGRAM_SPAN = Long.MAX_VALUE - PROGRAM_BASE;

    @Override public FileLock lock(long pos, long size, boolean shared) throws IOException {
        long n = cut(pos, size, shared);
        return held(pos, size, shared, d.lock(PROGRAM_BASE + pos, n, shared));
    }

    @Override public FileLock tryLock(long pos, long size, boolean shared) throws IOException {
        long n = cut(pos, size, shared);
        FileLock l = d.tryLock(PROGRAM_BASE + pos, n, shared);
        return l == null ? null : held(pos, size, shared, l);
    }

    /** The length on disk of the program's lock of {@code size} bytes from {@code pos}, checked as the platform checks a lock. */
    private long cut(long pos, long size, boolean shared) throws IOException {
        ensureOpen();
        if (shared && !readable) throw new NonReadableChannelException();
        if (!shared && !writable) throw new NonWritableChannelException();
        if (pos < 0 || size < 0 || pos + size < 0) throw new IllegalArgumentException("Negative position or size");
        if (pos >= PROGRAM_SPAN) throw new IllegalArgumentException("A lock from byte 2^62 - 2 on is past the bytes of a file of an encrypted library.");
        return Math.min(size, PROGRAM_SPAN - pos);
    }

    private FileLock held(long pos, long size, boolean shared, FileLock on) {
        Object key = lockKey;
        FileLock l = new FileLock(this, pos, size, shared) {
            @Override public boolean isValid() { return on.isValid(); }
            @Override public void release() throws IOException { try { on.release(); } finally { let(key, this); } }
        };
        PROGRAM_LOCKS.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(l);
        return l;
    }

    /** The program's own locks held through the layer, by the file's key: a descriptor opened round the program's channel on such a file
     * and closed would let them go (POSIX), so the tests' guard leaves such a file for its next look. */
    private static final Map<Object, Set<FileLock>> PROGRAM_LOCKS = new ConcurrentHashMap<>();

    private static void let(Object key, FileLock l) {
        PROGRAM_LOCKS.computeIfPresent(key, (k, s) -> { s.remove(l); s.removeIf(x -> !x.isValid()); return s.isEmpty() ? null : s; });
    }

    /** Whether the program holds a lock of its own on the file with this key, through a channel of the layer, in this process. */
    static boolean programLocked(Object key) {
        Set<FileLock> s = PROGRAM_LOCKS.get(key);
        if (s == null) return false;
        s.removeIf(x -> !x.isValid());
        return !s.isEmpty();
    }

    @Override protected void implCloseChannel() throws IOException {
        PROGRAM_LOCKS.computeIfPresent(lockKey, (k, s) -> { s.removeIf(x -> x.channel() == this); return s.isEmpty() ? null : s; });   // its locks go with it
        closeUnderLock(lockKey, d);
    }

    // ---- repair ----

    /**
     * A file whose LAST record is torn (a disk that tore a write when the power went) cut back to the end of the last record that checks.
     * The most clear bytes that may have been lost: what the torn record could hold. Refused (an error) when a record before the last
     * does not check; 0 when nothing is torn.
     */
    long cutTornEnd() throws IOException {
        if (!writable) throw new NonWritableChannelException();
        return locked(false, () -> {
            Head h = readHead();
            if (h == null) return 0L;
            long len = d.size();
            long full = len <= Seal.PAGE ? 0 : (len - Seal.PAGE) / Seal.PAGE + 1;   // records 0..full-1 lie whole within the length
            long size = Seal.clearSize(len);
            long last = size >= 0 ? (size == 0 ? -1 : Seal.recordOf(size - 1)) : (len <= Seal.PAGE ? 0 : full);
            for (long i = 0; i < last; i++) {
                int clen = Seal.capacity(i);
                try { recordInto(h, i, clen, 0, new byte[clen], 0, clen); }
                catch (Torn t) { throw changed("a part of it before its end was changed outside the library, which a cut cannot mend"); }
            }
            if (last < 0) return 0L;
            if (size >= 0) {
                int clen = (int) (size - Seal.clearStart(last));
                try { recordInto(h, last, clen, 0, new byte[clen], 0, clen); return 0L; } catch (Torn torn) { /* cut below */ }
            }
            d.truncate(Seal.recordAt(last));
            return (long) Seal.capacity(last);
        });
    }
}

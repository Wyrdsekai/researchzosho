package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stage 2 left two ways a descriptor opened round the layer could let the layer's or the program's lock go (on POSIX a process lets go every
 * lock it holds on a file when it closes any descriptor of that file). A file of a library read as it lies by an act (the copy pass, a
 * backup) closes its descriptor only while no thread of the process holds the layer's lock on that file; and the tests' guard leaves a
 * file the program holds a lock of its own on, for its next look, instead of opening it.
 */
class LayerLocksTest {
    @TempDir Path tmp;

    @Test
    void aFileReadAsItLiesIsClosedOnlyOnceNoThreadHoldsTheLayersLockOnIt() throws Exception {
        Path f = Files.writeString(tmp.resolve("a-file.md"), "words of a file");
        BasicFileAttributes a = Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Object key = Layer.lockKey(a, f);
        ReentrantLock stripe = SealedChannel.stripe(key);
        InputStream in = Layer.readAsItLies(f, LinkOption.NOFOLLOW_LINKS);
        assertTrue(new String(in.readAllBytes(), StandardCharsets.UTF_8).startsWith("words"));
        CountDownLatch inside = new CountDownLatch(1), go = new CountDownLatch(1), closed = new CountDownLatch(1);
        AtomicBoolean stepEnded = new AtomicBoolean(), closedBeforeTheStepEnded = new AtomicBoolean();
        Thread writer = new Thread(() -> {
            try (FileChannel d = FileChannel.open(f, StandardOpenOption.WRITE)) {
                SealedChannel.underLock(d, key, false, () -> {
                    inside.countDown();
                    try { go.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    stepEnded.set(true);
                    return null;
                });
            } catch (Exception e) { throw new IllegalStateException(e); }
        }, "a step that holds the layer's lock");
        writer.start();
        try {
            assertTrue(inside.await(60, TimeUnit.SECONDS), "the step holds the lock");
            Thread closer = new Thread(() -> { try { in.close(); closedBeforeTheStepEnded.set(!stepEnded.get()); } catch (Exception e) { throw new IllegalStateException(e); } closed.countDown(); }, "the act closing its descriptor");
            closer.start();
            // the close waits on the lock the step holds: the closing thread queues on it (its own state, with a generous wall-clock wait so thread startup on a busy box never races)
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!stripe.hasQueuedThread(closer) && closer.isAlive() && System.nanoTime() < deadline) Thread.yield();
            assertTrue(stripe.hasQueuedThread(closer), "the act's close waits for the step that holds the layer's lock");
            assertFalse(closed.getCount() == 0, "and has not closed");
            go.countDown();
            assertTrue(closed.await(60, TimeUnit.SECONDS));
            writer.join();
            assertFalse(closedBeforeTheStepEnded.get(), "closed only after the step let the lock go");
        } finally {
            go.countDown();
            writer.join(5_000);
        }
    }

    @Test
    void theGuardLeavesAFileTheProgramHoldsALockOnForItsNextLook() throws Exception {
        Path disk = tmp.resolve("lib"), root = SwitchHooks.seal(disk, SealedLayerTest.key(41));
        Files.createDirectories(root);
        Path held = root.resolve("serve.lock.guard"), other = root.resolve("other.md");
        Files.writeString(other, "another file");
        SealedRoot sealed = new SealedRoot(LayerPath.bare(disk), SealedRoot.fixed(SealedLayerTest.key(41), 1));
        try (FileChannel ch = FileChannel.open(held, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ)) {
            ch.write(ByteBuffer.wrap("a lease".getBytes(StandardCharsets.UTF_8)));
            Path heldDisk = sealed.disk(Layer.platform(held)), otherDisk = sealed.disk(Layer.platform(other));
            try (FileLock lock = ch.lock()) {
                assertTrue(SealGuard.check(sealed).isEmpty());
                assertFalse(SealGuard.WHOLE.containsKey(heldDisk), "a file the program holds a lock on is not opened by the guard");
                assertTrue(SealGuard.WHOLE.containsKey(otherDisk), "the others are");
                assertTrue(lock.isValid());
            }
            assertTrue(SealGuard.check(sealed).isEmpty());
            assertTrue(SealGuard.WHOLE.containsKey(heldDisk), "its lock let go, it is looked at");
        }
    }
}

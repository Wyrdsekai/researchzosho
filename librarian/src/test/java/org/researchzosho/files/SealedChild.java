package org.researchzosho.files;

import org.researchzosho.librarian.AtomicWrite;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/**
 * A program the encrypting layer's tests start ({@link SealedProcessesTest}): on an encrypted root under a test key, either appends lines
 * beside another process ("append"), or works until it is killed ("work"), saying each step on its output once it is done; or, as
 * another process would, tries locks on a file's bytes on disk when asked ("probe"). What each
 * step writes is worked out from its number alone, so the test knows what may be on disk.
 */
public final class SealedChild {
    private SealedChild() { }

    static String line(String who, int i) { return "{\"by\":\"" + who + "\",\"n\":" + i + ",\"pad\":\"" + "q".repeat(i * 13 % 211) + "\"}\n"; }

    static final int POS_SIZE = 3 * 4068 + 500;

    /** The bytes step {@code i} writes into pos.bin, and where. */
    static byte[] posBytes(int i) { byte[] b = new byte[1 + i * 53 % 2600]; Arrays.fill(b, (byte) ('a' + i % 26)); return b; }
    static int posAt(int i) { return i * 977 % (POS_SIZE - 2600); }
    static String rewrite(int i) { return ("rewrite " + i + " ").repeat(1 + i % 700); }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if (mode.equals("takein")) {   // under the test switch: the program writes into a new library round the layer, then opens it through the layer
            Path folder = Files.createDirectories(Path.of(args[1]));
            AtomicWrite.text(folder.resolve("made-by-the-program.md"), "the program's, round the layer");
            System.out.println(Files.readString(Layer.wrap(folder).resolve("made-by-the-program.md"), StandardCharsets.UTF_8));
            return;
        }
        if (mode.equals("probe")) {   // lines "start length file on disk": an exclusive lock tried there, "got" or "refused", and let go
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            System.out.println("ready");
            System.out.flush();
            for (String l; (l = in.readLine()) != null; ) {
                String[] w = l.split(" ", 3);
                try (FileChannel ch = FileChannel.open(LayerPath.bare(Path.of(w[2])), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    FileLock k = ch.tryLock(Long.parseLong(w[0]), Long.parseLong(w[1]), false);
                    System.out.println(k == null ? "refused" : "got");
                    if (k != null) k.release();
                } catch (IOException e) { System.out.println("! " + e); }
                System.out.flush();
            }
            return;
        }
        Path root = SwitchHooks.seal(Path.of(args[1]), SealedLayerTest.key(Integer.parseInt(args[2])));
        Files.createDirectories(root);
        if (mode.equals("turn")) {   // a lock file of the program's, as FileLocks takes its turn at one: opened (made when missing), read, its lock tried
            FileChannel ch;
            try { ch = FileChannel.open(root.resolve(args[3]), StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE); }
            catch (IOException e) { System.out.println("could not open it: " + e.getMessage()); return; }
            try (ch) {
                int n = Math.max(0, ch.read(ByteBuffer.allocate(64), 0));
                FileLock l = ch.tryLock();
                System.out.println("opened, read " + n + " bytes, the lock is " + (l == null ? "held by another" : "its own"));
                if (l != null) l.release();
            } catch (IOException e) { System.out.println("opened, then: " + e.getMessage()); }
            return;
        }
        if (mode.equals("append")) {
            int n = Integer.parseInt(args[3]);
            System.out.println("ready");
            System.out.flush();
            for (int i = 0; i < n; i++) {
                Files.writeString(root.resolve("changes.jsonl"), line("C", i), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                try (FileChannel ch = FileChannel.open(root.resolve("own-C"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { ch.write(ByteBuffer.wrap(("<" + i + ">").getBytes(StandardCharsets.UTF_8)), (long) i * 37 % 9000); }
            }
            System.out.println("done");
            return;
        }
        // "work": steps until killed
        Path pos = root.resolve("pos.bin");
        if (!Files.exists(pos)) Files.write(pos, new byte[POS_SIZE]);
        int from = Integer.parseInt(args[3]);
        System.out.println("ready");
        System.out.flush();
        for (int i = from; ; i++) {
            Files.writeString(root.resolve("log.jsonl"), line("W", i), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (i % 3 == 0) try (FileChannel ch = FileChannel.open(pos, StandardOpenOption.WRITE)) { ch.write(ByteBuffer.wrap(posBytes(i)), posAt(i)); }
            if (i % 5 == 0) AtomicWrite.text(root.resolve("state.json"), "{\"step\":" + i + "}");
            if (i % 7 == 0) Files.writeString(root.resolve("rewrite.txt"), rewrite(i), StandardCharsets.UTF_8);
            System.out.println("step " + i);
            System.out.flush();
        }
    }
}

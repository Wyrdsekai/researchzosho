package org.researchzosho.librarian;

import org.researchzosho.files.DiskNames;
import org.researchzosho.files.Layer;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import java.nio.file.StandardCopyOption;
import org.researchzosho.Config;
/**
 * The nightly copy. The library is markdown and small logs; a zip of everything but the
 * rebuildable index, kept for a week, is the whole backup story. Target directory:
 * {@code RESEARCHZOSHO_LIBRARY_BACKUP}, default a sibling of the library named
 * {@code <library>-backups}; {@code RESEARCHZOSHO_BACKUP_KEEP} copies are kept (default 7).
 */
public final class Backup {

    private Backup() { }

    static final int KEEP = Config.getInt("RESEARCHZOSHO_BACKUP_KEEP", 7);

    public static Path dir(LibraryStore store) {
        String o = Config.get("RESEARCHZOSHO_LIBRARY_BACKUP");
        if (o != null && !o.isBlank()) return Path.of(o);
        Path root = Layer.besideRoot(store.root()).toAbsolutePath();   // beside the library, not in it: a plain folder, as a set one is
        String name = root.getFileName() == null ? "library" : root.getFileName().toString();
        return root.getParent() == null ? Path.of(name + "-backups") : root.getParent().resolve(name + "-backups");
    }

    /**
     * Write today's zip (overwriting today's earlier one) and prune to {@code keep}. Returns the zip path. An encrypted library's backup
     * holds its files as they lie on the disk (owner's decision 3, stage 3): their names and bytes still sealed, its record with them, its
     * index left out by its name on disk; restoring it needs the library's key.
     */
    public static Path run(LibraryStore store, Path target, int keep) throws IOException {
        if (ServiceEncryption.marked(Layer.asItLies(store.root()))) throw new IOException(Pages.t("The library is in the middle of being encrypted or opened, so no backup was made; the next one is made once that has finished."));   // a backup never carries a conversion's mark (stage 4b)
        Files.createDirectories(target);
        String name = store.root().toAbsolutePath().getFileName() == null ? "library" : store.root().toAbsolutePath().getFileName().toString();
        Path zip = target.resolve(name + "-" + LocalDate.now() + ".zip");
        Path tmp = target.resolve(zip.getFileName() + ".part-" + System.nanoTime());   // unique: two writers never share it
        if (Layer.encrypted(store.root())) { asItLies(store, tmp); Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING); prune(target, name, keep); return zip; }
        Path root = store.root().toAbsolutePath();
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp))) {
            try (var walk = Files.walk(root)) {
                for (Path p : walk.sorted().toList()) {
                    Path rel = root.relativize(p);
                    if (rel.toString().isEmpty() || rel.startsWith(".index")) continue;
                    if (Files.isDirectory(p)) continue;
                    out.putNextEntry(new ZipEntry(rel.toString().replace('\\', '/')));
                    Files.copy(p, out);
                    out.closeEntry();
                }
            }
        }
        Files.move(tmp, zip, StandardCopyOption.REPLACE_EXISTING);
        prune(target, name, keep);
        return zip;
    }

    /**
     * An encrypted library's files as they lie, zipped into {@code tmp}: what the disk holds, its names sealed, every file's bytes sealed
     * (stored, not compressed: sealed bytes do not compress), read as they lie with each descriptor closed as the layer closes its own.
     */
    private static void asItLies(LibraryStore store, Path tmp) throws IOException {
        Path root = Layer.asItLies(store.root());   // the library's folder as it lies: its names on disk, its bytes sealed
        String index = DiskNames.of(store.root()).disk(".index");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp))) {
            out.setLevel(Deflater.NO_COMPRESSION);
            List<Path> all;
            try (var walk = Files.walk(root)) { all = walk.sorted().toList(); }
            for (Path p : all) {
                Path rel = root.relativize(p);
                if (rel.toString().isEmpty() || rel.startsWith(index)) continue;
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                InputStream in;
                try { in = Layer.readAsItLies(p, LinkOption.NOFOLLOW_LINKS); } catch (NoSuchFileException gone) { continue; }   // removed while the backup ran: not in it
                try (InputStream from = in) {
                    out.putNextEntry(new ZipEntry(rel.toString().replace('\\', '/')));
                    from.transferTo(out);
                    out.closeEntry();
                }
            }
        }
    }

    static void prune(Path target, String name, int keep) throws IOException {
        List<Path> zips = new ArrayList<>();
        try (var s = Files.list(target)) {
            for (Path p : s.toList()) {
                String n = p.getFileName().toString();
                if (n.startsWith(name + "-") && n.endsWith(".zip")) zips.add(p);
            }
        }
        zips.sort((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()));   // newest first (dated names)
        for (int i = keep; i < zips.size(); i++) Files.deleteIfExists(zips.get(i));
    }
}

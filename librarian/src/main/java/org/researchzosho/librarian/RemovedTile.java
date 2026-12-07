package org.researchzosho.librarian;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The "Image removed" tile a removed picture's address shows (2026-12-06, the owner: "a remove will show a 'image removed' image"):
 * one file for each format the library keeps ({@link Images#extension}), made by {@code imgs/make-removed-tile.py} and kept as
 * resources, so a replaced address answers in the format its name says, in a browser, an export and the phone's app. The tiles'
 * bytes are fixed: an address holds the replacement when its file's SHA-256 is one of theirs, with no list of what was removed.
 */
final class RemovedTile {
    private RemovedTile() { }

    /** The formats the library keeps, each with a tile. */
    static final List<String> FORMATS = List.of("jpg", "png", "gif", "webp", "bmp", "tif", "avif");

    private static final Map<String, byte[]> TILES = new LinkedHashMap<>();
    private static final Map<String, String> CURRENT = new LinkedHashMap<>();
    private static final Set<String> HASHES = new HashSet<>();
    private static final Set<Long> SIZES = new HashSet<>();

    /**
     * The SHA-256 and the size of every tile an earlier release wrote, kept for ever (2026-12-06): an address replaced then holds those
     * bytes still, and is removed as surely as one replaced now. The tile may change only by adding the old one's hashes here
     * ({@code RemovedTileTest} pins the current seven). Empty: this design is the first.
     */
    static final Map<String, Long> EARLIER = Map.of();
    static {
        for (String ext : FORMATS) {
            try (InputStream in = RemovedTile.class.getResourceAsStream("removed/removed." + ext)) {
                if (in == null) throw new IllegalStateException("the tile removed." + ext + " is not among the program's resources");
                byte[] b = in.readAllBytes();
                String h = Images.sha256(b);
                TILES.put(ext, b); CURRENT.put(ext, h); HASHES.add(h); SIZES.add((long) b.length);
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }
        for (var e : EARLIER.entrySet()) { HASHES.add(e.getKey()); SIZES.add(e.getValue()); }
    }

    /** The current tiles' SHA-256, by format: what a test pins. */
    static Map<String, String> current() { return Map.copyOf(CURRENT); }

    /** The form of the name the library gives a kept picture's file: the first sixteen hex digits of its bytes' SHA-256 and a picture's extension. */
    private static final Pattern PICTURE_NAME = Pattern.compile("[0-9a-f]{16}\\.(?:jpg|jpeg|png|gif|webp|bmp|tif|tiff|avif)");

    /** Whether a file's name is of that form: the only names a tile is ever written at (2026-12-06; a forged entry may name any file). */
    static boolean pictureName(String name) { return name != null && PICTURE_NAME.matcher(name).matches(); }

    /** Whether bytes of this SHA-256 are a tile, of this design or an earlier one. */
    static boolean isHash(String sha) { return sha != null && HASHES.contains(sha); }

    /** The tile for a file of this name's format (its extension); the PNG one for a name of no format the library keeps. */
    static byte[] forName(String name) {
        String ext = name == null || name.lastIndexOf('.') < 0 ? "" : name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (ext.equals("jpeg")) ext = "jpg";
        if (ext.equals("tiff")) ext = "tif";
        return TILES.getOrDefault(ext, TILES.get("png")).clone();
    }

    /** Whether these bytes are a tile. */
    static boolean is(byte[] b) { return b != null && SIZES.contains((long) b.length) && HASHES.contains(Images.sha256(b)); }

    /** Whether this file holds a tile: read only when its size is a tile's, so an ordinary picture is never read for it. */
    static boolean is(Path f) throws IOException {
        if (f == null || !Files.isRegularFile(f) || !SIZES.contains(Files.size(f))) return false;
        return is(Files.readAllBytes(f));
    }
}

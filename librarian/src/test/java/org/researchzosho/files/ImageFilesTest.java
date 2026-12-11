package org.researchzosho.files;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A picture written through {@link ImageFiles}: the bytes ImageIO writes to a file, encoded in memory, and a file left alone when nothing can encode it. */
class ImageFilesTest {

    private static BufferedImage picture() {
        BufferedImage img = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.ORANGE); g.fillRect(0, 0, 64, 48); g.setColor(Color.BLUE); g.fillOval(8, 8, 30, 20);
        g.dispose();
        return img;
    }

    @Test
    void aPictureIsTheBytesImageIOWritesToAFile(@TempDir Path tmp) throws Exception {
        BufferedImage img = picture();
        File byFile = tmp.resolve("by-file.png").toFile();
        assertTrue(ImageIO.write(img, "png", byFile));
        Path ours = tmp.resolve("ours.png");
        assertTrue(ImageFiles.write(img, "png", ours));
        assertArrayEquals(Files.readAllBytes(byFile.toPath()), Files.readAllBytes(ours));
        assertEquals(64, ImageFiles.read(ours).getWidth());
    }

    @Test
    void aPictureIsEncodedInMemoryAndNoCacheFileIsMade(@TempDir Path tmp) throws Exception {
        // ImageIO's cache folder made one nobody may write in: a cache file there (what ImageIO does for a stream) fails the write
        Path cache = Files.createDirectories(tmp.resolve("cache"));
        try { Files.setPosixFilePermissions(cache, PosixFilePermissions.fromString("r-xr-xr-x")); }
        catch (UnsupportedOperationException notPosix) { assumeTrue(false, "a folder that cannot be written in needs POSIX permissions"); }
        assumeTrue(!Files.isWritable(cache), "a folder this user cannot write in (not root)");
        File was = ImageIO.getCacheDirectory();
        ImageIO.setCacheDirectory(cache.toFile());
        try {
            assertTrue(ImageFiles.write(picture(), "png", tmp.resolve("page.png")), "written with no cache file");
            assertTrue(Files.size(tmp.resolve("page.png")) > 0);
            try (var s = Files.list(cache)) { assertEquals(0, s.count()); }
        } finally {
            ImageIO.setCacheDirectory(was);
            Files.setPosixFilePermissions(cache, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void aFormatNothingCanWriteLeavesTheFileAsItWas(@TempDir Path tmp) throws Exception {
        Path f = tmp.resolve("page.png");
        Files.write(f, new byte[]{1, 2, 3, 4});
        assertFalse(ImageFiles.write(picture(), "no-such-format", f));
        assertArrayEquals(new byte[]{1, 2, 3, 4}, Files.readAllBytes(f), "the old bytes stay");
        assertFalse(ImageFiles.write(picture(), "no-such-format", tmp.resolve("new.png")));
        assertFalse(Files.exists(tmp.resolve("new.png")), "and nothing is made");
    }
}

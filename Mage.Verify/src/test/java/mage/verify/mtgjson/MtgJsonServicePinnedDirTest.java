package mage.verify.mtgjson;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The CI card-data audit pins its dataset through -Dxmage.mtgjson.dir. These tests cover
 * the three states of that switch: directory set with the file present, directory set
 * with the file missing (hard error, no fallback), and the property unset (the legacy
 * build-in resource path).
 */
class MtgJsonServicePinnedDirTest {

    // The same name also exists as a build-in test resource with different content, so
    // the pinned-directory test proves that branch takes precedence.
    private static final String DATASET = "PinnedSwitchTest.json.zip";

    @TempDir
    Path pinnedDir;

    @Test
    void pinnedDirectoryIsUsedWhenSet() throws IOException {
        writeDataset(pinnedDir.resolve(DATASET), "{\"marker\":\"pinned\"}");
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, pinnedDir.toString());
        try {
            assertEquals("{\"marker\":\"pinned\"}", readFirstEntry(MtgJsonService.openDataset(DATASET)));
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    @Test
    void pinnedDirectoryWithoutFileFailsFast() {
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, pinnedDir.toString());
        try {
            IOException error = assertThrows(IOException.class, () -> MtgJsonService.openDataset(DATASET));
            String expectedPath = pinnedDir.resolve(DATASET).toAbsolutePath().toString();
            assertTrue(error.getMessage().contains(expectedPath),
                    "error must name the missing file, got: " + error.getMessage());
            assertFalse(Files.exists(pinnedDir.resolve(DATASET)),
                    "the switch must not download or create the missing file");
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    @Test
    void unsetPropertyKeepsLegacyBuildInPath() throws IOException {
        System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        assertEquals("{\"marker\":\"builtin\"}", readFirstEntry(MtgJsonService.openDataset(DATASET)));
    }

    private static void writeDataset(Path file, String json) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("PinnedSwitchTest.json"));
            zip.write(json.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    private static String readFirstEntry(InputStream stream) throws IOException {
        try (InputStream in = stream; ZipInputStream zip = new ZipInputStream(in)) {
            zip.getNextEntry();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = zip.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}

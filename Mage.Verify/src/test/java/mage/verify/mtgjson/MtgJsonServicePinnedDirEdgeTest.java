package mage.verify.mtgjson;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Collections;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Adversarial edge cases of the {@code -Dxmage.mtgjson.dir} pin, beyond the
 * three happy/error states pinned by {@link MtgJsonServicePinnedDirTest}:
 *
 * <ul>
 *   <li>the property points at a path that is a file, at a relative path, or at a
 *       directory this process cannot read;</li>
 *   <li>an empty or whitespace-only value must mean "unset";</li>
 *   <li>one dataset file missing while the other is present;</li>
 *   <li>the directory holds the right names with wrong bytes — the service itself
 *       verifies no checksum, so this class records what the service does instead:
 *       it reads the bytes.</li>
 * </ul>
 */
class MtgJsonServicePinnedDirEdgeTest {

    private static final String DATASET = "PinnedSwitchTest.json.zip";
    private static final String ALL_PRINTINGS = "AllPrintings.json.zip";
    private static final String ATOMIC_CARDS = "AtomicCards.json.zip";

    @TempDir
    Path dir;

    // ── the path shapes ──────────────────────────────────────────────────────

    @Test
    void propertyPointingAtAFileFailsFast() throws IOException {
        Path asFile = Files.write(dir.resolve("not-a-directory"), "x".getBytes(StandardCharsets.UTF_8));
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, asFile.toString());
        try {
            IOException error = assertThrows(IOException.class, () -> MtgJsonService.openDataset(DATASET));
            // The error must name the property and the path it actually tried, so an
            // operator can see the misconfiguration. A file path is reported as "not
            // a directory" — the shared wording contract is pinned in
            // MtgJsonServicePinnedDirMessageTest.
            assertTrue(error.getMessage().contains(MtgJsonService.MTGJSON_DIR_PROPERTY),
                    "error must name the property, got: " + error.getMessage());
            assertTrue(error.getMessage().contains(asFile.resolve(DATASET).toAbsolutePath().toString()),
                    "error must name the resolved path, got: " + error.getMessage());
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    @Test
    void relativePathIsResolvedAgainstTheWorkingDirectory() throws IOException {
        // A genuinely relative value, created under the build output dir so the test does
        // not touch the source tree. Surefire's working directory is the module basedir.
        Path relative = Paths.get("target", "mtgjson-relative-" + java.util.UUID.randomUUID());
        Path absolute = relative.toAbsolutePath();
        Files.createDirectories(absolute);
        try {
            writeDataset(absolute.resolve(DATASET), "{\"marker\":\"relative\"}");
            System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, relative.toString());
            assertEquals("{\"marker\":\"relative\"}", readFirstEntry(MtgJsonService.openDataset(DATASET)),
                    "a relative xmage.mtgjson.dir is resolved against the process working directory, "
                            + "not the repository root");
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
            Files.deleteIfExists(absolute.resolve(DATASET));
            Files.deleteIfExists(absolute);
        }
    }

    @Test
    void surroundingWhitespaceInThePropertyIsTrimmed() throws IOException {
        writeDataset(dir.resolve(DATASET), "{\"marker\":\"trimmed\"}");
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, "  " + dir + "  ");
        try {
            assertEquals("{\"marker\":\"trimmed\"}", readFirstEntry(MtgJsonService.openDataset(DATASET)));
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    @Test
    void unreadableDirectoryFailsFast() throws IOException {
        Assumptions.assumeFalse("0".equals(unixId()), "root bypasses directory permissions");
        Path locked = dir.resolve("locked");
        Files.createDirectory(locked);
        Files.setPosixFilePermissions(locked, Collections.<PosixFilePermission>emptySet());
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, locked.toString());
        try {
            IOException error = assertThrows(IOException.class, () -> MtgJsonService.openDataset(DATASET));
            assertTrue(error.getMessage().contains(locked.resolve(DATASET).toAbsolutePath().toString()),
                    "error must name the path it could not open, got: " + error.getMessage());
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
            Set<PosixFilePermission> restore = new java.util.HashSet<>();
            restore.add(PosixFilePermission.OWNER_READ);
            restore.add(PosixFilePermission.OWNER_WRITE);
            restore.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(locked, restore);
        }
    }

    // ── "set" vs "unset" edge values ─────────────────────────────────────────

    @Test
    void emptyPropertyMeansUnset() throws IOException {
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, "");
        try {
            assertEquals("{\"marker\":\"builtin\"}", readFirstEntry(MtgJsonService.openDataset(DATASET)),
                    "an empty value must keep the legacy build-in path, not read the working directory");
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    @Test
    void whitespaceOnlyPropertyMeansUnset() throws IOException {
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, "   ");
        try {
            assertEquals("{\"marker\":\"builtin\"}", readFirstEntry(MtgJsonService.openDataset(DATASET)));
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    // ── one file present, the other missing ──────────────────────────────────

    @Test
    void missingAtomicCardsFailsEvenWhenAllPrintingsIsPresent() throws IOException {
        Files.write(dir.resolve(ALL_PRINTINGS), "present-but-unused".getBytes(StandardCharsets.UTF_8));
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, dir.toString());
        try {
            IOException error = assertThrows(IOException.class, () -> MtgJsonService.openDataset(ATOMIC_CARDS));
            assertTrue(error.getMessage().contains(dir.resolve(ATOMIC_CARDS).toAbsolutePath().toString()),
                    "the error must name the missing AtomicCards file, got: " + error.getMessage());
            assertFalse(error.getMessage().contains(ALL_PRINTINGS),
                    "a present sibling file must not be blamed, got: " + error.getMessage());
            assertTrue(Files.exists(dir.resolve(ALL_PRINTINGS)), "the present file must be left alone");
            assertFalse(Files.exists(dir.resolve(ATOMIC_CARDS)),
                    "the pinned switch must never create or download the missing file");
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    // ── right names, wrong bytes: no integrity check in the service ───────────

    @Test
    void rightNamesWrongBytesAreReadWithoutAnyIntegrityCheck() throws IOException {
        byte[] junk = "this is not a zip".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve(ALL_PRINTINGS), junk);
        Files.write(dir.resolve(ATOMIC_CARDS), junk);
        // The property stays set for BOTH reads: clearing it between them would fall
        // through to the legacy path and download the real file from mtgjson.com.
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, dir.toString());
        try {
            try (InputStream atomic = MtgJsonService.openDataset(ATOMIC_CARDS)) {
                assertNotNull(atomic);
                assertEquals("this is not a zip", new String(readAll(atomic), StandardCharsets.UTF_8),
                        "the service reads whatever bytes carry the pinned name — it verifies "
                                + "no checksum");
            }
            try (InputStream all = MtgJsonService.openDataset(ALL_PRINTINGS)) {
                assertNullFirstZipEntry(all, "garbage bytes yield no zip entry, so the audit dies later "
                        + "with a parse error rather than an integrity error");
            }
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    @Test
    void wrongButWellFormedZipIsIndistinguishableFromThePinnedDataset() throws IOException {
        writeDataset(dir.resolve(ALL_PRINTINGS), "{\"marker\":\"impostor\"}");
        writeDataset(dir.resolve(ATOMIC_CARDS), "{\"marker\":\"impostor\"}");
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, dir.toString());
        try (InputStream all = MtgJsonService.openDataset(ALL_PRINTINGS)) {
            assertEquals("{\"marker\":\"impostor\"}", readFirstEntry(all),
                    "a valid zip with different content is accepted as the pinned dataset: the "
                            + "service verifies no checksum");
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static void writeDataset(Path file, String json) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("dataset.json"));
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

    private static void assertNullFirstZipEntry(InputStream stream, String message) throws IOException {
        try (InputStream in = stream; ZipInputStream zip = new ZipInputStream(in)) {
            assertNull(zip.getNextEntry(), message);
        }
    }

    private static byte[] readAll(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static String unixId() {
        try {
            InputStream in = new ProcessBuilder("id", "-u").start().getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            in.close();
            return new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "unknown";
        }
    }
}

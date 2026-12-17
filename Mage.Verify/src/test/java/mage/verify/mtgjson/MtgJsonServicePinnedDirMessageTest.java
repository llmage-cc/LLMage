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
import java.nio.file.attribute.PosixFilePermission;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The diagnosis of the {@code -Dxmage.mtgjson.dir} hard error. A property that points at
 * a regular file, at a path that does not exist, at a directory this process cannot read,
 * at a directory without the dataset file, and at an unreadable dataset file are five
 * different operator mistakes; each must be named as such instead of all reading "the
 * dataset file is missing". The behaviour itself (a hard error, no fallback, nothing
 * created or downloaded) is pinned by {@link MtgJsonServicePinnedDirTest} and
 * {@link MtgJsonServicePinnedDirEdgeTest}.
 */
class MtgJsonServicePinnedDirMessageTest {

    private static final String DATASET = "PinnedSwitchTest.json.zip";

    @TempDir
    Path dir;

    @Test
    void aPathThatIsAFileIsReportedAsNotADirectory() throws IOException {
        Path asFile = Files.write(dir.resolve("not-a-directory"), "x".getBytes(StandardCharsets.UTF_8));

        String message = pinnedError(asFile.toString());

        assertTrue(message.contains("is not a directory"),
                "a property that points at a regular file must be named as such, got: " + message);
        assertFalse(message.contains("the dataset file is missing"),
                "the dataset file was never looked for, so it must not be blamed as missing: " + message);
        assertTrue(message.contains(asFile.resolve(DATASET).toAbsolutePath().toString()),
                "the error must name the path it tried to open, got: " + message);
        assertTrue(message.contains(MtgJsonService.MTGJSON_DIR_PROPERTY),
                "the error must name the property, got: " + message);
    }

    @Test
    void anAbsentDirectoryIsReportedAsNotADirectory() {
        Path absent = dir.resolve("absent");

        String message = pinnedError(absent.toString());

        assertTrue(message.contains("is not a directory"),
                "a property that points at a path that does not exist is not a directory, got: " + message);
        assertFalse(message.contains("the dataset file is missing"),
                "no directory was opened, so the file must not be blamed as missing: " + message);
        assertTrue(message.contains(absent.resolve(DATASET).toAbsolutePath().toString()),
                "the error must name the path it tried to open, got: " + message);
    }

    @Test
    void anUnreadableDirectoryIsReportedAsUnreadable() throws IOException {
        Assumptions.assumeFalse("0".equals(unixId()), "root bypasses directory permissions");
        Path locked = Files.createDirectory(dir.resolve("locked"));
        Files.setPosixFilePermissions(locked, Collections.<PosixFilePermission>emptySet());
        try {
            String message = pinnedError(locked.toString());

            assertTrue(message.contains("cannot be read"),
                    "a directory this process cannot read must be named as unreadable, got: " + message);
            assertFalse(message.contains("the dataset file is missing"),
                    "the file cannot even be looked at, so it must not be blamed as missing: " + message);
            assertTrue(message.contains(locked.resolve(DATASET).toAbsolutePath().toString()),
                    "the error must name the path it tried to open, got: " + message);
        } finally {
            Set<PosixFilePermission> restore = new HashSet<>();
            restore.add(PosixFilePermission.OWNER_READ);
            restore.add(PosixFilePermission.OWNER_WRITE);
            restore.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(locked, restore);
        }
    }

    @Test
    void aMissingDatasetFileIsReportedAsMissing() {
        String message = pinnedError(dir.toString());

        assertEquals("mtgjson: pinned dataset directory is set (-D"
                        + MtgJsonService.MTGJSON_DIR_PROPERTY + "=" + dir
                        + ") but the dataset file is missing: "
                        + dir.resolve(DATASET).toAbsolutePath(),
                message, "the missing-file message is the established contract");
        assertFalse(Files.exists(dir.resolve(DATASET)),
                "the pinned switch must not create or download the missing file");
    }

    @Test
    void anUnreadableDatasetFileIsReportedAsUnreadable() throws IOException {
        Assumptions.assumeFalse("0".equals(unixId()), "root bypasses file permissions");
        Path file = Files.write(dir.resolve(DATASET), "x".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(file, Collections.<PosixFilePermission>emptySet());
        try {
            String message = pinnedError(dir.toString());

            assertTrue(message.contains("the dataset file cannot be read"),
                    "a dataset file this process cannot read must be named as unreadable, got: " + message);
            assertFalse(message.contains("the dataset file is missing"),
                    "the file exists, so it must not be blamed as missing: " + message);
            assertTrue(message.contains(file.toAbsolutePath().toString()),
                    "the error must name the file, got: " + message);
        } finally {
            Set<PosixFilePermission> restore = new HashSet<>();
            restore.add(PosixFilePermission.OWNER_READ);
            restore.add(PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(file, restore);
        }
    }

    /** The message of the IOException the pinned directory raises for {@code dirValue}. */
    private static String pinnedError(String dirValue) {
        System.setProperty(MtgJsonService.MTGJSON_DIR_PROPERTY, dirValue);
        try {
            IOException error = assertThrows(IOException.class, () -> MtgJsonService.openDataset(DATASET));
            return error.getMessage();
        } finally {
            System.clearProperty(MtgJsonService.MTGJSON_DIR_PROPERTY);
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

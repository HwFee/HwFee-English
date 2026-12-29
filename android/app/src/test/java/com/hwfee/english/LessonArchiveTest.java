package com.hwfee.english;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class LessonArchiveTest {
    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test public void extractsFolderAndSingleFileLessonBytesExactly() throws Exception {
        byte[] player = "<html>原样 player</html>".getBytes(StandardCharsets.UTF_8);
        byte[] audio = new byte[]{0, 1, 2, (byte) 0xff, 10};
        byte[] standalone = "single-file lesson".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream archive = zip(
                "cet4/slug/player.html", player,
                "cet4/slug/audio/episode.mp4", audio,
                "single.html", standalone);
        File output = temporaryFolder.newFolder("extracted");

        LessonArchive.extract(new ByteArrayInputStream(archive.toByteArray()), output, 1024);

        assertArrayEquals(player, Files.readAllBytes(new File(output, "cet4/slug/player.html").toPath()));
        assertArrayEquals(audio, Files.readAllBytes(new File(output, "cet4/slug/audio/episode.mp4").toPath()));
        assertArrayEquals(standalone, Files.readAllBytes(new File(output, "single.html").toPath()));
    }

    @Test public void rejectsForwardAndBackslashTraversal() throws Exception {
        for (String name : new String[]{"../escape.txt", "..\\escape.txt"}) {
            File output = temporaryFolder.newFolder("out" + Math.abs(name.hashCode()));
            assertIOException(() -> LessonArchive.extract(
                    new ByteArrayInputStream(zip(name, bytes("escape")).toByteArray()), output, 1024));
            assertFalse(new File(temporaryFolder.getRoot(), "escape.txt").exists());
        }
    }

    @Test public void acceptsRootDirectoryEntryAndCountsDirectoryPayload() throws Exception {
        File output = temporaryFolder.newFolder("root-dir");
        LessonArchive.extract(new ByteArrayInputStream(zip("./", new byte[0], "./player.html", bytes("player")).toByteArray()),
                output, 1024);
        assertArrayEquals(bytes("player"), Files.readAllBytes(new File(output, "player.html").toPath()));
        assertIOException(() -> LessonArchive.extract(
                new ByteArrayInputStream(zip("directory/", new byte[100]).toByteArray()), output, 10));
    }

    @Test public void enforcesBudgetForEntryWithUnknownZipSize() throws Exception {
        ByteArrayOutputStream archive = zip("payload.bin", new byte[100]);
        try (ZipInputStream input = new ZipInputStream(new ByteArrayInputStream(archive.toByteArray()))) {
            assertTrue("deflated ZIP entry should have unknown size before extraction", input.getNextEntry().getSize() < 0);
        }

        File output = temporaryFolder.newFolder("budget");
        assertIOException(() -> LessonArchive.extract(
                new ByteArrayInputStream(archive.toByteArray()), output, 10));
    }

    @Test public void skipsMacMetadataButChargesItsBytesToBudget() throws Exception {
        ByteArrayOutputStream archive = zip(
                "__MACOSX/._lesson", bytes("12345"),
                "lesson/.DS_Store", bytes("67890"),
                "lesson/player.html", bytes("x"));
        File output = temporaryFolder.newFolder("mac-metadata");

        assertIOException(() -> LessonArchive.extract(new ByteArrayInputStream(archive.toByteArray()), output, 10));
        assertFalse(new File(output, "__MACOSX/._lesson").exists());
        assertFalse(new File(output, "lesson/.DS_Store").exists());
    }

    @Test public void rejectsInvalidZipAndEmptyZip() throws Exception {
        File invalidOutput = temporaryFolder.newFolder("invalid");
        assertIOException(() -> LessonArchive.extract(
                new ByteArrayInputStream(bytes("not a zip")), invalidOutput, 1024));

        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        try (ZipOutputStream ignored = new ZipOutputStream(empty)) { }
        File emptyOutput = temporaryFolder.newFolder("empty");
        assertIOException(() -> LessonArchive.extract(
                new ByteArrayInputStream(empty.toByteArray()), emptyOutput, 1024));
    }

    private static ByteArrayOutputStream zip(Object... entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream output = new ZipOutputStream(bytes)) {
            for (int i = 0; i < entries.length; i += 2) {
                output.putNextEntry(new ZipEntry((String) entries[i]));
                output.write((byte[]) entries[i + 1]);
                output.closeEntry();
            }
        }
        return bytes;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void assertIOException(ThrowingRunnable action) throws Exception {
        try {
            action.run();
            fail("Expected IOException");
        } catch (IOException expected) {
            // expected
        }
    }

    private interface ThrowingRunnable { void run() throws Exception; }
@Test public void dotSegmentsOnNonDirectoryEntriesAreRejectedWithTraversalMessage() throws Exception {
        String[] invalid = {".", "..", "", "a/..", "sub/../../escape.txt", "sub\\..\\..\\escape2.txt"};
        for (int i = 0; i < invalid.length; i++) {
            String name = invalid[i];
            File output = new File(temporaryFolder.getRoot(), "invalid-dot-" + i);
            try {
                LessonArchive.extract(new ByteArrayInputStream(zip(name, bytes("payload")).toByteArray()), output, 4096);
                fail("Expected rejection for entry [" + name + "]");
            } catch (IOException expected) {
                assertEquals("entry [" + name + "]", "压缩包内包含越界路径", expected.getMessage());
            }
            assertFalse("outside sibling must never be written for " + name,
                    new File(temporaryFolder.getRoot(), "escape.txt").exists());
            assertFalse(new File(temporaryFolder.getRoot(), "escape2.txt").exists());
        }
    }

    @Test public void dotAndEmptySegmentsNormalizeLikeCanonicalFileWithoutEscapingBase() throws Exception {
        File output = temporaryFolder.newFolder("dot-normalization");
        ByteArrayOutputStream archive = zip(
                "./", new byte[0],
                "p//b", bytes("double-slash"),
                "a/.", bytes("file-at-dot"),
                "nested/./c", bytes("nested-dot"),
                "a/../sibling.txt", bytes("after-dotdot"),
                "dir/", new byte[0],
                "dir/sub/", new byte[0]);
        LessonArchive.extract(new ByteArrayInputStream(archive.toByteArray()), output, 4096);

        assertArrayEquals(bytes("double-slash"), Files.readAllBytes(new File(output, "p/b").toPath()));
        assertTrue("a/. must resolve to baseDir/a without canonical error", new File(output, "a").isFile());
        assertArrayEquals(bytes("file-at-dot"), Files.readAllBytes(new File(output, "a").toPath()));
        assertArrayEquals(bytes("nested-dot"), Files.readAllBytes(new File(output, "nested/c").toPath()));
        assertArrayEquals(bytes("after-dotdot"), Files.readAllBytes(new File(output, "sibling.txt").toPath()));
        assertTrue(new File(output, "dir/sub").isDirectory());
    }

    @Test public void emptyOnlyNameNeverOpensBaseDirectoryAsFileOutputStream() throws Exception {
        File output = new File(temporaryFolder.getRoot(), "empty-name-dest");
        try {
            LessonArchive.extract(new ByteArrayInputStream(zip("", bytes("x")).toByteArray()), output, 4096);
            fail("Expected IOException for empty entry name");
        } catch (IOException expected) {
            assertEquals("压缩包内包含越界路径", expected.getMessage());
        }
        File[] children = output.listFiles();
        assertTrue(children == null || children.length == 0);
    }

    @Test public void rejectsAbsoluteAndDriveQualifiedPaths() throws Exception {
        String[] names = {"/absolute.txt", "\\leading-backslash.txt", "C:/evil.txt", "c:evil.txt", "Z:\\evil.txt"};
        for (int i = 0; i < names.length; i++) {
            File output = new File(temporaryFolder.getRoot(), "abs-" + i);
            try {
                LessonArchive.extract(new ByteArrayInputStream(zip(names[i], bytes("x")).toByteArray()), output, 4096);
                fail("Expected rejection for " + names[i]);
            } catch (IOException expected) {
                assertEquals("压缩包内路径无效或过深", expected.getMessage());
            }
        }
    }

    @Test public void hasDotSegmentMatchesEmptyDotAndParentSegmentsOnly() {
        assertTrue(LessonArchive.hasDotSegment(""));
        assertTrue(LessonArchive.hasDotSegment("."));
        assertTrue(LessonArchive.hasDotSegment(".."));
        assertTrue(LessonArchive.hasDotSegment("./"));
        assertTrue(LessonArchive.hasDotSegment("a//b"));
        assertTrue(LessonArchive.hasDotSegment("a/."));
        assertTrue(LessonArchive.hasDotSegment("a/b/"));
        assertTrue(LessonArchive.hasDotSegment("a/./b"));
        assertTrue(LessonArchive.hasDotSegment("a/../b"));
        assertFalse(LessonArchive.hasDotSegment("..."));
        assertFalse(LessonArchive.hasDotSegment(".hidden/file..txt"));
        assertFalse(LessonArchive.hasDotSegment("cet4/lesson/player.html"));
    }

    @Test public void symlinkedParentInsideDestinationCannotRedirectWritesOutside() throws Exception {
        File output = temporaryFolder.newFolder("symlink-dest");
        File outside = temporaryFolder.newFolder("symlink-outside");
        SymlinkSupport.createOrSkip(new File(output, "linked").toPath(), outside.toPath());
        try {
            LessonArchive.extract(new ByteArrayInputStream(zip("linked/evil.txt", bytes("escape")).toByteArray()),
                    output, 4096);
        } catch (IOException expected) {
            // Rejection is expected when canonicalization resolves the symlink outside baseDir.
        }
        assertFalse("ZIP extraction must never write through a pre-existing symlink outside dest",
                new File(outside, "evil.txt").exists());
    }

    @Test public void partialFailureStopsWritingFurtherEntriesAndEnforcesDepthLimit() throws Exception {
        File output = new File(temporaryFolder.getRoot(), "partial");
        ByteArrayOutputStream archive = zip(
                "ok/first.txt", bytes("first"),
                "../escape.txt", bytes("escape"),
                "ok/after.txt", bytes("after"));
        assertIOException(() -> LessonArchive.extract(new ByteArrayInputStream(archive.toByteArray()), output, 4096));
        assertArrayEquals(bytes("first"), Files.readAllBytes(new File(output, "ok/first.txt").toPath()));
        assertFalse(new File(output, "ok/after.txt").exists());
        assertFalse(new File(temporaryFolder.getRoot(), "escape.txt").exists());

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 33; i++) deep.append("d").append('/');
        deep.append("player.html");
        assertIOException(() -> LessonArchive.extract(
                new ByteArrayInputStream(zip(deep.toString(), bytes("x")).toByteArray()),
                new File(temporaryFolder.getRoot(), "too-deep"), 4096));
    }
}

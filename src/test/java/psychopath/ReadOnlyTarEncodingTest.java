/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 */
package psychopath;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReadOnlyTarEncodingTest {
    private static final String ENTRY = "資料/ソ_日本語.txt";

    @TempDir
    Path temp;

    @Test
    void lzmaTarAliasesPreserveJapaneseNamesOnReadOnlyMount() throws Exception {
        assertReadOnlyTar("readonly-lzma.tar.lzma", "readonly-lzma.tlz");
    }

    @Test
    void compressTarAliasesPreserveJapaneseNamesOnReadOnlyMount() throws Exception {
        assertReadOnlyTar("readonly-compress.tar.Z", "readonly-compress.taz");
    }

    /** Fixtures were made with bsdtar in pax format, using {@code --lzma} or {@code -Z}. */
    private void assertReadOnlyTar(String fixture, String alias) throws Exception {
        for (String name : List.of(fixture, alias)) {
            Path archive = temp.resolve(name);
            try (var input = ReadOnlyTarEncodingTest.class.getResourceAsStream("/psychopath/archive-encoding/" + fixture)) {
                assertNotNull(input, fixture);
                Files.copy(input, archive);
            }
            File file = Locator.file(archive);
            Directory mounted = file.asArchiveDirectory();
            try (var filesystem = mounted.asJavaPath().getFileSystem()) {
                assertTrue(filesystem.isReadOnly(), name);
                assertEquals(List.of("/" + ENTRY), mounted.walkFile().map(File::path).toList(), name);
                assertEquals("encoding-ok", mounted.file(ENTRY).text(), name);
                Path destination = temp.resolve("unpacked-" + name);
                file.unpackTo(Locator.directory(destination));
                assertEquals("encoding-ok", Files.readString(destination.resolve(ENTRY)), name);
                assertThrows(java.nio.file.ReadOnlyFileSystemException.class,
                        () -> mounted.file("new.txt").text("no"), name);
            }
        }
    }
}

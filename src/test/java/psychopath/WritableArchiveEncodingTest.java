/*
 * Copyright (C) 2025 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WritableArchiveEncodingTest {

    @TempDir
    Path temp;

    @Test
    void japanesePathsRoundTripAcrossWritableArchiveFormats() throws Exception {
        String[] suffixes = {
                ".zip", ".jar", ".7z",
                ".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tbz", ".tbz2", ".tar.xz", ".txz"
        };
        String relativePath = "資料/ソ_日本語.txt";
        String expectedPath = "source/" + relativePath;
        byte[] expected = "日本語の内容".getBytes(StandardCharsets.UTF_8);

        Directory source = Locator.directory(temp.resolve("source"));
        Files.createDirectories(source.asJavaPath().resolve("資料"));
        Files.write(source.asJavaPath().resolve(relativePath), expected);

        for (String suffix : suffixes) {
            File archive = Locator.file(temp.resolve("packed" + suffix));
            source.packTo(archive);

            Directory mounted = archive.asArchiveDirectory();
            try {
                List<String> paths = mounted.walkFile().map(file -> mounted.asJavaPath().relativize(file.asJavaPath())
                        .toString().replace('\\', '/')).toList();
                assertEquals(List.of(expectedPath), paths, suffix);
                assertArrayEquals(expected, Files.readAllBytes(mounted.file(expectedPath).asJavaPath()), suffix);
            } finally {
                mounted.asJavaPath().getFileSystem().close();
            }

            Directory unpacked = Locator.directory(temp.resolve("unpacked" + suffix.replace('.', '_')));
            archive.unpackTo(unpacked);
            assertArrayEquals(expected, Files.readAllBytes(unpacked.file(expectedPath).asJavaPath()), suffix);
        }
    }
}

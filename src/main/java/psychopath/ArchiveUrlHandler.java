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

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.spi.FileSystemProvider;

/** URL handler for the in-process {@code sevenzip} filesystem scheme. */
final class ArchiveUrlHandler extends URLStreamHandler {

    @Override
    protected URLConnection openConnection(URL url) throws IOException {
        return new URLConnection(url) {
            private InputStream input;
            private Path path;

            @Override
            public void connect() throws IOException {
                if (path != null) return;
                try {
                    URI uri = new URI(url.toString());
                    FileSystemProvider provider = ArchiveFileSystemProvider.instance();
                    path = provider.getPath(uri);
                } catch (Exception e) {
                    throw new IOException("Invalid archive URL: " + url, e);
                }
                input = Files.newInputStream(path);
                connected = true;
            }

            @Override
            public InputStream getInputStream() throws IOException {
                connect();
                return input;
            }

            @Override
            public int getContentLength() {
                try {
                    connect();
                    return (int) Files.size(path);
                } catch (IOException e) {
                    return -1;
                }
            }

            @Override
            public long getLastModified() {
                try {
                    connect();
                    return Files.getLastModifiedTime(path).toMillis();
                } catch (IOException e) {
                    return 0;
                }
            }

            @Override
            public String getContentType() {
                return "application/octet-stream";
            }
        };
    }
}

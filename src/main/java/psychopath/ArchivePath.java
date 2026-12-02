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

import java.io.File;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.AccessMode;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

/**
 * Lexical path in a virtual archive filesystem. Operations use '/' separators
 * and do not access archive contents; equality is scoped to filesystem identity.
 */
final class ArchivePath implements Path {
    final ArchiveFileSystem fs;

    private final String value;

    ArchivePath(ArchiveFileSystem fs, String value) {
        this.fs = fs;
        this.value = value.replace('\\', '/');
    }

    private ArchivePath path(String value) {
        return new ArchivePath(fs, value);
    }

    private String[] names() {
        if (value.isEmpty()) return new String[] {""};
        return Arrays.stream(value.split("/", -1)).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    private static String normalize(String value) {
        boolean absolute = value.startsWith("/");
        Deque<String> names = new ArrayDeque<>();
        for (String name : value.split("/")) {
            if (name.isEmpty() || name.equals(".")) continue;
            if (name.equals("..")) {
                if (!names.isEmpty() && !names.peekLast().equals(".."))
                    names.removeLast();
                else if (!absolute) names.addLast(name);
            } else
                names.addLast(name);
        }
        String result = (absolute ? "/" : "") + String.join("/", names);
        return result.isEmpty() && !absolute ? "." : result;
    }

    @Override
    public FileSystem getFileSystem() {
        return fs;
    }

    @Override
    public boolean isAbsolute() {
        return value.startsWith("/");
    }

    @Override
    public Path getRoot() {
        return isAbsolute() ? path("/") : null;
    }

    @Override
    public Path getFileName() {
        if (value.isEmpty()) return path("");
        String s = value.endsWith("/") && value.length() > 1 ? value.substring(0, value.length() - 1) : value;
        int slash = s.lastIndexOf('/');
        return slash < 0 ? path(s) : slash == s.length() - 1 ? null : path(s.substring(slash + 1));
    }

    @Override
    public Path getParent() {
        if (value.isEmpty() || value.equals("/")) return null;
        String s = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        int slash = s.lastIndexOf('/');
        if (slash < 0) return null;
        if (slash == 0) return path("/");
        return path(s.substring(0, slash));
    }

    @Override
    public int getNameCount() {
        return names().length;
    }

    @Override
    public Path getName(int index) {
        String[] names = names();
        if (index < 0 || index >= names.length) throw new IllegalArgumentException("Invalid name index");
        return path(names[index]);
    }

    @Override
    public Path subpath(int begin, int end) {
        String[] names = names();
        if (begin < 0 || end > names.length || begin >= end) throw new IllegalArgumentException();
        return path(String.join("/", Arrays.copyOfRange(names, begin, end)));
    }

    private static String[] components(String value) {
        return Arrays.stream(value.split("/")).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    @Override
    public boolean startsWith(Path other) {
        if (!(other instanceof ArchivePath p) || p.fs != fs || isAbsolute() != p.isAbsolute()) return false;
        String[] a = components(value), b = components(p.value);
        if (b.length > a.length) return false;
        for (int i = 0; i < b.length; i++)
            if (!a[i].equals(b[i])) return false;
        return true;
    }

    @Override
    public boolean startsWith(String other) {
        return startsWith(path(other));
    }

    @Override
    public boolean endsWith(Path other) {
        if (!(other instanceof ArchivePath p) || p.fs != fs) return false;
        if (p.isAbsolute()) return isAbsolute() && value.equals(p.value);
        String[] a = components(value), b = components(p.value);
        if (b.length > a.length) return false;
        for (int i = 1; i <= b.length; i++)
            if (!a[a.length - i].equals(b[b.length - i])) return false;
        return true;
    }

    @Override
    public boolean endsWith(String other) {
        return endsWith(path(other));
    }

    @Override
    public Path normalize() {
        return path(normalize(value));
    }

    @Override
    public Path resolve(Path other) {
        if (!(other instanceof ArchivePath p) || p.fs != fs) throw new ProviderMismatchException();
        if (p.isAbsolute()) return p;
        if (p.value.isEmpty()) return this;
        return path(value.isEmpty() ? p.value : value + (value.endsWith("/") ? "" : "/") + p.value);
    }

    @Override
    public Path resolve(String other) {
        return resolve(path(other));
    }

    @Override
    public Path resolveSibling(Path other) {
        Path parent = getParent();
        return parent == null ? other : parent.resolve(other);
    }

    @Override
    public Path resolveSibling(String other) {
        return resolveSibling(path(other));
    }

    @Override
    public Path relativize(Path other) {
        if (!(other instanceof ArchivePath p) || p.fs != fs) throw new ProviderMismatchException();
        if (isAbsolute() != p.isAbsolute()) throw new IllegalArgumentException("Absolute/relative mismatch");
        String[] a = components(value), b = components(p.value);
        int i = 0;
        while (i < a.length && i < b.length && a[i].equals(b[i]))
            i++;
        List<String> result = new ArrayList<>();
        for (int x = i; x < a.length; x++)
            result.add("..");
        for (int x = i; x < b.length; x++)
            result.add(b[x]);
        return path(String.join("/", result));
    }

    /**
     * Returns a URI in the same shape as a standard {@code jar:} URI.
     * The source archive URI precedes the {@code !/} separator, and the live
     * mount ID is kept in a fragment so repeated mounts of one archive remain
     * distinguishable.
     *
     * @return a URI of the form {@code sevenzip:<archive-uri>!/<entry>#mount=<id>}
     */
    @Override
    public URI toUri() {
        try {
            String source = fs.source.toUri().toASCIIString().replace("#", "%23");
            String entry = new URI(null, null, isAbsolute() ? value : "/" + value, null).toASCIIString();
            return URI.create("sevenzip:" + source + "!" + entry + "#mount=" + fs.id());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override
    public Path toAbsolutePath() {
        return isAbsolute() ? this : path("/" + value);
    }

    @Override
    public Path toRealPath(LinkOption... options) throws java.io.IOException {
        fs.provider().checkAccess(toAbsolutePath(), AccessMode.READ);
        return toAbsolutePath().normalize();
    }

    /** Archive paths have no corresponding host file. */
    @Override
    public File toFile() {
        throw new UnsupportedOperationException();
    }

    @Override
    public WatchKey register(WatchService watcher, WatchEvent.Kind<?>[] events, WatchEvent.Modifier... modifiers) {
        throw new UnsupportedOperationException();
    }

    @Override
    public WatchKey register(WatchService watcher, WatchEvent.Kind<?>... events) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Iterator<Path> iterator() {
        List<Path> names = new ArrayList<>();
        for (int i = 0; i < getNameCount(); i++)
            names.add(getName(i));
        return names.iterator();
    }

    @Override
    public int compareTo(Path other) {
        if (!(other instanceof ArchivePath p) || p.fs != fs) throw new ClassCastException();
        return value.compareTo(p.value);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ArchivePath p && p.fs == fs && value.equals(p.value);
    }

    @Override
    public int hashCode() {
        return 31 * System.identityHashCode(fs) + value.hashCode();
    }

    @Override
    public String toString() {
        return value;
    }
}

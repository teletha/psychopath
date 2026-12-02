# Archive support

ZIP/JAR handling continues to use Java's file-system providers. Other supported
formats use SevenZipJBinding **26.06-2.3**, in-process through JNI. No external `7z`
executable is needed. RAR, CAB (`.cab`), CPIO (`.cpio`), and LZH (`.lzh`,
`.lha`) are read-only. CAB support covers single cabinets.

`asArchiveDirectory()`, `unpackTo()` and `packTo()` support `.tar`, GZip
(`.tar.gz`, `.tgz`), BZip2 (`.tar.bz2`, `.tbz`, `.tbz2`) and XZ (`.tar.xz`,
`.txz`) tarballs. Mounted tarballs in these formats are writable. Legacy
LZMA (`.tar.lzma`, `.tlz`) and Unix compress (`.tar.Z`, `.taz`) tarballs are
read-only. Zstandard is not supported. Standalone `.gz`, `.bz2` and `.xz`
files are not transparently decompressed or mounted as archives.

Only `net.sf.sevenzipjbinding:sevenzipjbinding` (the Java API) is a build/runtime
dependency. Native platform JARs are not transitive dependencies.

## First use

The first native archive operation selects the native library for the running JVM's
platform, downloads its version-pinned JAR over HTTPS from Maven Central, verifies
its embedded expected SHA-256, and loads the extracted native library. ZIP-only
applications do not trigger this download.

Supported JVM platforms are Windows x86/x64/ARM64, Linux x64/ARM64 with glibc
or musl, and macOS Intel/Apple Silicon. Other platforms, or a Linux libc that
cannot be identified, fail explicitly rather than loading a guessed binary.

The cache lives under:

```text
${user.home}/psychopath-archiver/26.06-2.3/<platform>/
```

Subsequent JVMs reuse the verified cache without network access. The first use
needs network access and a writable cache directory; a missing cache while
offline is an error. Do not remove or replace a native library while a JVM is
using it, especially on Windows. Stop those JVMs before clearing this cache.

Native initialization is synchronized in-process and cache writes are locked
across processes. Native-library upgrades require a new JVM, not an in-process
reload. Applications using separate classloaders for multiple copies of the
library need to account for Java's native-library classloader restrictions.
On JDKs restricting JNI access, enable native access for the module containing
the binding, or `--enable-native-access=ALL-UNNAMED` for classpath applications.

## Extraction

The public APIs are unchanged:

```java
Locator.file("backup.7z").unpackTo(Locator.directory("output"));
Locator.file("backup.rar").unpackToTemporary("root/*.txt");
Locator.file("backup.7z").asArchiveDirectory().walkFile();
```

Native archives expose a **lazy NIO filesystem**. Mounting an archive
indexes names and basic attributes, including implicit parent directories, without
extracting file contents. Listing, glob matching, size and timestamp queries use
that metadata. A compressed tarball is first decompressed into one temporary
seekable TAR file, not a directory of extracted entries. Close the filesystem
to remove this backing file promptly. Unsafe entry paths, links and conflicting names are rejected before
the view is published. ZIP/JAR continue to use the existing writable Java ZipFS.

For Japanese names, CAB's UTF-8 name flag and UTF-8 CPIO names are handled by
the native reader. LZH names are read from the entry headers, decoding valid
UTF-8 first and falling back to Windows-31J (CP932) for legacy Japanese names.

Reading an entry opens its own native archive session. Decompressed bytes pass
through a bounded Java queue, not a temporary file or an entry-sized byte array.
`newInputStream`, `bytes`, `text`, `Files.copy` and seekable read channels
are supported. Explicit `bytes`/`text` calls still allocate the complete result,
as they do for ordinary files. Native decompression dictionaries have their own
memory requirements.

Seeking backwards reopens and replays the entry. Solid 7z/RAR blocks may require
decoding preceding data; random reads are not necessarily as cheap as ZIP reads.
CRC and extraction errors are reported while reading, including at end-of-stream,
not necessarily when mounting. Closing a partially consumed stream cancels work;
it does not validate the unread remainder.

`unpackTo` uses one selected-index native extraction directly into the requested
destination, rather than reading every entry separately. Glob/depth/filter,
strip/allocation, replacement and sync options are applied before or during that
operation. There is no intermediate content directory. A failure can leave a
partial **destination** file, like an ordinary copy; errors are observable through
`observeUnpackingTo`. The existing `unpackTo` convenience method still prints
operation errors.

Emitted unpack events refer to source entries and remain readable after completion.
They retain the mounted filesystem (and any temporary TAR), not an open native archive. Unreachable
mounts are not strongly retained by the provider. Closing a filesystem explicitly
invalidates its paths and cancels its active readers:

```java
Directory view = Locator.file("backup.7z").asArchiveDirectory();
try (var filesystem = view.asJavaPath().getFileSystem()) {
    String text = view.file("documents/readme.txt").text();
}
```

7z and writable TAR views support `text(...)`, `writeFrom`, `newOutputStream`,
`newByteChannel`/`FileChannel` for writing, append, `createDirectory`,
`delete`, entry `copy`/`move`, and modification-time changes commit by
rewriting the archive with JBinding's `updateItems()`. Write channels are
sequential: forward seeking fills the gap and backward seeking is rejected.
Unchanged
entries are copied by the native engine without decompression or recompression.
For compressed TAR, the rewritten TAR is recompressed as a whole.
The rewrite is serialized per mount and replaces the source atomically; active
readers are cancelled first. A failure leaves the original archive intact.
RAR, CAB, CPIO and LZH views remain read-only.

Paths have no corresponding `java.io.File`. Before opening content,
source size, modification time and file key are compared with the indexed
snapshot. This detects ordinary changes, not content edits that preserve all those
attributes. Open a new view after modifying the source archive.

Password-protected and multi-volume archives are not configured by this API.
Native library caching described above is separate from archive-content handling:
DLL/SO/dylib files still reside on disk.

The native engine runs in the JVM: a native crash can terminate the application.
There is no configurable extraction-size or resource quota; do not treat this
library as a sandbox for hostile archives.
Destination-parent checks reject existing links/reparse points but do not provide
a sandbox against another process concurrently replacing destination directories.

## URIs

ZIP/JAR entries use the standard `jar:` URI, for example
`jar:file:///D:/.../root.zip!/root/1.txt`.

Native archive entries use a `sevenzip:` URI with the same shape as a `jar:` URI:

```text
sevenzip:file:///D:/.../root.7z!/root/1.txt#mount=<mount-id>
```

The part before `!/` is the source archive's URI. For a nested archive it is
itself a `sevenzip:` URI. The fragment keeps the live mount ID so URIs stay
distinct when the same archive is opened more than once. `asURI()` and
`asJavaPath().toUri()` return these values, and an open filesystem can resolve
them back to a path.

`asURL()` works for both ZIP/JAR and native archives. The `sevenzip` scheme uses a local
URL handler installed per URL object, not a global `URLStreamHandlerFactory`.
`externalForm()` returns the URI form for all archive entries, because there is
no corresponding `java.io.File`. Use `upper().asURI()` to obtain the archive
file's own URI.

## Upward navigation

`parent(): Directory` retains its existing behavior. `upper(): Location` also
crosses archive boundaries: the upper location of an archive filesystem root is
its source archive **file**, not the source file's directory.

```text
archive.7z!/documents/readme.txt
    -> archive.7z!/documents
    -> archive.7z!/
    -> archive.7z
    -> its containing directory
```

This works with ZIP/JAR and native archives, including nested archives. Ordinary steps
return directories; archive-boundary steps return files. `upper()` returns `null`
at an ordinary filesystem root or a parentless relative path. Only actual archive
roots cross the boundary. It does not change NIO `Path.getParent()` semantics or
normalize `.`/`..` components.

## Compatibility and performance checks

Shared ZIP/7z/RAR tests cover metadata, filtered walking, content reads, copied
timestamps, unpack options, 7z creation, 7z entry writes and URL forms.
Additional tests cover RAR read-only paths, seeking, independent readers,
closing active readers, changed sources, deferred CRC failures, unsafe entries,
cancellation and source-event lifetimes. ZIP/JAR copy/move and packing behavior
remains on the existing provider. TAR tests cover compound suffixes and aliases,
mounting and unpacking, updates that keep unchanged entries, conventional `./`
entry names, and byte-preserving operations on standalone compressed files.

A development smoke comparison on Windows x64 / JDK 27 used 64 identical-content
entries totaling 4 MiB in ZIP (Deflate) and solid 7z (level 1). After one warm-up,
one measured pass produced:

| Operation | ZIP | Solid 7z |
| --- | ---: | ---: |
| Mount and list all entries | 3.4 ms | 6.8 ms |
| Read the last entry | 0.6 ms | 11.2 ms |
| Bulk unpack all entries | 46.6 ms | 143.6 ms |

These are smoke measurements, not a benchmark or performance guarantee. Codec,
compression settings, source caching and solid-block layout differ. The relevant
invariant for ZIP/7z is that listing and lazy reads create no archive-content
temporary files. Native bulk unpack uses a single selected-index extraction.

## Third-party licenses

Psychopath's own code remains MIT-licensed. SevenZipJBinding and its bundled
7-Zip engine are LGPL-2.1-licensed; the RAR decompression code additionally carries
the unRAR restriction against recreating the RAR compression algorithm. Some
engine components use BSD licenses.

Upstream license texts and source:

- [SevenZipJBinding source and license overview](https://github.com/borisbrodski/sevenzipjbinding)
- [COPYING](https://github.com/borisbrodski/sevenzipjbinding/blob/master/COPYING)
- [LGPL](https://github.com/borisbrodski/sevenzipjbinding/blob/master/LGPL)
- [7-Zip engine licenses](https://github.com/borisbrodski/sevenzipjbinding/blob/master/License.txt)

Retain upstream notices and satisfy the applicable source/relinking requirements
when redistributing the API or native binaries. Runtime downloading does not
change those binaries' licenses.

/*
 * Copyright (C) 2026 The PSYCHOPATH Development Team
 *
 * Licensed under the MIT License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          https://opensource.org/licenses/MIT
 */
package psychopath;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.ReadOnlyFileSystemException;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.stream.Stream;

import kiss.I;
import kiss.Signal;

/**
 * <p>
 * A transfer of {@link Location}s from one place to another, arranged around how storage behaves
 * rather than around a single {@link Files#copy} call.
 * </p>
 * <ul>
 * <li>The tree is measured before anything moves, so {@link Progress} starts out with a total that
 * is already right instead of one that grows while you watch.</li>
 * <li>Bytes are published as they land, so one huge file is not a single dot on an empty bar.</li>
 * <li>A move stays a rename while both ends share a volume. Across a volume it copies with progress
 * and then deletes, rather than letting {@link Files#move} copy without telling anyone.</li>
 * <li>Several files can travel at once, which is what a share that answers slowly needs, and the
 * worker count can follow the measured throughput.</li>
 * </ul>
 * <p>
 * The transfer runs on the thread which subscribes to the returned stream and stops when that
 * subscription is disposed or {@link #cancel()} is called, the same way the tracked operations
 * start and stop.
 * </p>
 *
 * <pre>
 * {@code
 * Transfer.of(Locator.directory("C:/pictures"))
 *         .to(Locator.directory("N:/backup"))
 *         .mode(Transfer.Mode.MOVE)
 *         .parallel(8)
 *         .progress()
 *         .to(progress -> ...);
 * }
 * </pre>
 *
 * @see PathOperatable#trackCopyingTo(Directory, Function)
 * @see PathOperatable#trackMovingTo(Directory, Function)
 */
public final class Transfer {

    /** Whether the originals stay behind. */
    public enum Mode {
        COPY, MOVE
    }

    /** How an already existing destination is treated. */
    private enum Existing {
        /** Create it or write over it. */
        WRITE,
        /** Leave it alone. */
        SKIP
    }

    /** One file to transfer, with its destination, size and timestamp settled while measuring. */
    private record Item(File source, Path from, Path to, long size, FileTime time) {
    }

    /**
     * One directory which appears at both ends, so its shape and timestamp can be kept. A directory
     * which only exists to receive files ({@code from} absent) or which is the destination itself
     * ({@code prune} off) is filled but not tidied away.
     */
    private record Dir(Path from, Path to, boolean prune) {
    }

    /** The measured work: directories to create, files to transfer, and the byte total. */
    private record Work(List<Dir> directories, List<Item> items, long bytes, Set<Path> kept) {
    }

    /** A file which the transfer has taken up, before any of its bytes have moved. */
    private record Start(Item item) {
    }

    /** A chunk of bytes which moved for one file. */
    private record Chunk(Item item, long bytes) {
    }

    /** A file which failed and is about to be tried again, so its partial bytes are un-counted. */
    private record Restart(Item item) {
    }

    /** A finished file, with what happened to it. */
    private record Outcome(Item item, long bytes, boolean skipped, Throwable error) {
    }

    /** One whole tree moved by a single rename. */
    private record Tree(Path from, Path to) {
    }

    /** The marker which closes the buffer stream of a pipelined file. */
    private static final Object END = new Object();

    /** One read or write of a chunk. (byte) */
    private static final int BUFFER_SIZE = 1024 * 1024;

    /** Below this size a file is copied inline; a pipeline costs more than it saves. (byte) */
    private static final long PIPELINE_THRESHOLD = 4L * 1024 * 1024;

    /** Buffers one pipelined file keeps in flight. */
    private static final int PIPELINE_DEPTH = 4;

    /** How often a measuring transfer reports what it has found so far. (nano) */
    private static final long MEASURE_INTERVAL = 100L * 1000 * 1000;

    /** The shortest gap between two byte-level progress events. (nano) */
    private static final long REPORT_INTERVAL = 50L * 1000 * 1000;

    /** How many files may exhaust their retries before the rest stop waiting too. */
    private static final int GIVE_UP = 3;

    /** How often an adaptive transfer reconsiders its worker count. (milli) */
    private static final long TUNING_INTERVAL = 1200L;

    /** How long to wait for an event before checking the stop condition again. (milli) */
    private static final long POLL_TIMEOUT = 200L;

    /**
     * <p>
     * One file of a running transfer, as a watcher sees it: what it is, where it is going, how far it
     * has got, and whether it is still going.
     * </p>
     *
     * @param source The file being sent.
     * @param target The path it is written to.
     * @param size Its measured size. (byte)
     * @param transferred Bytes which have landed so far. (byte)
     * @param state Where it stands.
     */
    public record Unit(Location source, Path target, long size, long transferred, State state) {

        /** Whether a file is waiting, moving, or settled and how. */
        public enum State {
            QUEUED, RUNNING, DONE, SKIPPED, FAILED
        }

        /**
         * @return The share of this file which has landed. (0 ~ 100)
         */
        public int percent() {
            if (size <= 0) {
                return state == State.DONE || state == State.SKIPPED || state == State.FAILED ? 100 : 0;
            }

            return (int) Math.min(100, transferred * 100 / size);
        }

        /**
         * @return {@code true} while bytes are moving.
         */
        public boolean isMoving() {
            return state == State.RUNNING;
        }

        @Override
        public String toString() {
            return "Unit[" + source.name() + ", " + transferred + "/" + size + ", " + state + "]";
        }
    }

    /** The mutable half of a {@link Unit}, updated by the thread which drives the transfer. */
    private static final class Watch {

        private final Item item;

        private volatile long transferred;

        private volatile Unit.State state = Unit.State.QUEUED;

        Watch(Item item) {
            this.item = item;
        }

        Unit unit() {
            return new Unit(item.source(), item.to(), item.size(), transferred, state);
        }
    }

    /** One source and the exact place it becomes, which is what a plan with renames produces. */
    public record Route(Location source, Location target) {
    }

    /** Where one {@link Location} has to go: a destination root, or a planned exact landing path. */
    private record Entry(Path from, Path to, boolean planned, int strip, FileSystem fileSystem) {
    }

    private final List<Route> routes;

    private Directory destination;

    private Mode mode = Mode.COPY;

    private Function<Option, Option> option = o -> o;

    /** {@code 0} means the engine picks a count from what the storage is like. */
    private int parallel;

    private boolean adaptive = true;

    private boolean keeping;

    /** Whether one rename may carry a whole tree, instead of one event per file. */
    private boolean bulkRename = true;

    /** Whether the first file which cannot be moved ends the transfer. */
    private boolean failFast;

    /** Whether the classic stream shape is being preserved, order included. */
    private boolean classic;

    /**
     * <p>
     * Behaves like the classic walk: every selected {@link Location} is announced before it moves, one
     * failure ends the operation, and no tree is carried by a single rename, because a rename has no
     * files to announce one by one.
     * </p>
     * <p>
     * The files still travel concurrently, which is where the speed is; only their announcement order
     * follows completion rather than the tree. Nothing which reads the announced file's size, name or
     * count can tell the difference.
     * </p>
     *
     * @return
     */
    public Transfer classic() {
        this.bulkRename = false;
        this.failFast = true;
        this.classic = true;

        return this;
    }

    /**
     * <p>
     * Keeps a directory which receives no file. The classic operations drop such a directory, because
     * an empty result of a filtered selection is usually noise, but a file manager wants the tree it
     * was shown, gaps included.
     * </p>
     *
     * @return
     */
    public Transfer keepEmptyDirectories() {
        this.keeping = true;

        return this;
    }

    private final AtomicBoolean cancelled = new AtomicBoolean();

    /** A caller's reason to stop, checked between files and chunks. */
    private BooleanSupplier stopWhen = () -> false;

    /** Told how many files the measurement has found, while the tree is still being walked. */
    private IntConsumer measuring = found -> {
    };

    /**
     * <p>
     * Hears from the measurement while it walks, with the number of files found so far. Totals arrive
     * in the first {@link Progress} event, which is after the walk, so a caller who wants to say
     * &ldquo;counting&hellip;&rdquo; during a walk over a large tree asks here.
     * </p>
     *
     * @param measuring A sink for the number of files found.
     * @return
     */
    public Transfer measuring(IntConsumer measuring) {
        this.measuring = measuring == null ? found -> {
        } : measuring;

        return this;
    }

    /** Bytes which have landed so far, used to judge whether more workers help. */
    private final AtomicLong arrived = new AtomicLong();

    /** Files which used up their retries, so the ones after them need not try as hard. */
    private final AtomicInteger exhausted = new AtomicInteger();

    /** The files of the running transfer, so a watcher can ask what each one is doing. */
    private volatile List<Watch> watching = List.of();

    /**
     * <p>
     * The files of the transfer as they stand right now, in the order they were measured. Empty before
     * a transfer has measured its tree, so a watcher polling it while a {@link #progress()} stream runs
     * sees the same picture the bar does.
     * </p>
     * <p>
     * The list is a snapshot; it does not follow the transfer on its own.
     * </p>
     *
     * @return
     */
    public List<Unit> units() {
        List<Watch> watching = this.watching;
        List<Unit> units = new ArrayList(watching.size());
        for (Watch watch : watching) {
            units.add(watch.unit());
        }

        return List.copyOf(units);
    }

    /**
     * A bounded snapshot of a running transfer, for a view which only lists a few entries while the
     * rest is shown as a count. At most {@code perStateLimit} entries are built for each state.
     *
     * @param total All files in the transfer.
     * @param done Files which reached {@link Unit.State#DONE}.
     * @param skipped Files left alone because the destination already had them.
     * @param units The bounded entries.
     */
    public record Units(List<Unit> units, int total, int done, int skipped) {
    }

    /**
     * Takes a bounded snapshot of the running transfer without building a record for every queued
     * file. The totals still describe the whole transfer.
     *
     * @param perStateLimit Most entries to include for each state.
     * @return The bounded snapshot.
     */
    public Units units(int perStateLimit) {
        List<Watch> watching = this.watching;
        int limit = Math.max(0, perStateLimit);
        int[] counts = new int[Unit.State.values().length];
        List<Unit> units = new ArrayList(Math.min(watching.size(), limit * counts.length));
        for (Watch watch : watching) {
            Unit.State state = watch.state;
            int index = state.ordinal();
            counts[index]++;
            if (counts[index] <= limit) {
                units.add(watch.unit());
            }
        }

        return new Units(List.copyOf(units), watching.size(), counts[Unit.State.DONE.ordinal()],
                counts[Unit.State.SKIPPED.ordinal()]);
    }

    /** The running {@link Progress}, so a caller can read it after {@link #cancel()}. */
    private volatile Progress progress;

    /** The outcome of the most recent run, so a caller which watched progress can still ask what failed. */
    private volatile TransferReport result;

    /**
     * @return The {@link TransferReport} of the most recent run, or {@code null} before one finished.
     */
    public TransferReport result() {
        return result;
    }

    private TransferReport finished(TransferReport report) {
        result = report;

        return report;
    }

    private Transfer(List<Route> routes) {
        if (routes == null || routes.isEmpty()) {
            throw new IllegalArgumentException("Sources are required.");
        }
        this.routes = List.copyOf(routes);
    }

    /**
     * Prepares a transfer of the given locations, to be aimed at {@link #to(Directory)}.
     *
     * @param sources Locations to transfer.
     * @return
     */
    public static Transfer of(Location... sources) {
        return of(List.of(sources));
    }

    /**
     * Prepares a transfer of the given locations, to be aimed at {@link #to(Directory)}.
     *
     * @param sources Locations to transfer.
     * @return
     */
    public static Transfer of(Collection<? extends Location> sources) {
        if (sources == null) {
            throw new IllegalArgumentException("Sources are required.");
        }

        return new Transfer(sources.stream().map(source -> new Route(source, null)).toList());
    }

    /**
     * <p>
     * Prepares a transfer along the given routes, where each source carries its own destination. A
     * planner which renames or sorts files into different folders already knows where everything goes,
     * and saying so here keeps the engine from re-deciding it.
     * </p>
     * <p>
     * A route aimed at a {@link Directory} keeps the source's name inside it; aimed at a {@link File},
     * the source becomes exactly that path. The classic {@link Option} selection is not applied to
     * routes, because the plan has already made the selection; the existing-file mode still is.
     * </p>
     *
     * @param routes Source and destination pairs.
     * @return
     */
    public static Transfer routes(Route... routes) {
        return routes(List.of(routes));
    }

    /**
     * Prepares a transfer along the given routes.
     *
     * @param routes Source and destination pairs.
     * @return
     */
    public static Transfer routes(Collection<Route> routes) {
        return new Transfer(routes == null ? List.of() : List.copyOf(routes));
    }

    /**
     * Sets the destination directory. Sources are allocated under it exactly as the classic copy and
     * move operations allocate them, {@link Option#allocateIn(String)} included. Not needed when every
     * {@link Route} carries its own destination.
     *
     * @param destination A destination {@link Directory}.
     * @return
     */
    public Transfer to(Directory destination) {
        if (destination == null) {
            throw new IllegalArgumentException("A destination is required.");
        }
        this.destination = destination;

        return this;
    }

    /**
     * Sets the transfer mode, {@link Mode#COPY} by default.
     *
     * @param mode A {@link Mode}.
     * @return
     */
    public Transfer mode(Mode mode) {
        this.mode = mode == null ? Mode.COPY : mode;

        return this;
    }

    /**
     * Shortcut for {@code mode(Mode.MOVE)}.
     *
     * @return
     */
    public Transfer move() {
        return mode(Mode.MOVE);
    }

    /**
     * Sets the {@link Option} which selects and places the files. Glob patterns, {@code take}
     * filters, {@code depth}, {@code strip}, {@code allocateIn}, {@code sync} and the existing-file
     * modes behave as they do for the classic operations.
     *
     * @param option An {@link Option} builder.
     * @return
     */
    public Transfer option(Function<Option, Option> option) {
        this.option = option == null ? o -> o : option;

        return this;
    }

    /**
     * <p>
     * Allows up to this many files to travel at once. Leaving it unset lets the engine choose from the
     * storage it measured, more where a request waits on a network and fewer on a local disk;
     * {@code 1} makes the next file start when the one before it finished, the way the classic
     * operations do.
     * </p>
     *
     * @param parallel A maximum number of concurrent files.
     * @return
     */
    public Transfer parallel(int parallel) {
        this.parallel = Math.max(0, parallel);

        return this;
    }

    /**
     * Moves {@link #parallel(int)} with the measured throughput, so a share which degrades under
     * load settles back down and one with headroom is used harder. It matters only when more than
     * one file may travel at once.
     *
     * @param adaptive {@code true} to tune the worker count automatically.
     * @return
     */
    public Transfer adaptive(boolean adaptive) {
        this.adaptive = adaptive;

        return this;
    }

    /** How many extra attempts a file which would not move is given. */
    private int retry;

    /**
     * <p>
     * Tries a file which could not be moved again, up to this many times, waiting briefly between
     * attempts. A share drops a request now and then, and sending that one file again costs less than
     * telling a caller that the four hundred which arrived were not enough.
     * </p>
     * <p>
     * Only failures which might answer differently next time are tried again: a name already taken, a
     * permission refused or a sealed archive is reported once, as it stands.
     * </p>
     *
     * @param attempts Extra attempts after the first, {@code 0} by default.
     * @return
     */
    public Transfer retry(int attempts) {
        this.retry = Math.max(0, attempts);

        return this;
    }

    /**
     * Stops the transfer as soon as the given condition turns true, which is how a task cancelled in
     * the user interface stops a running transfer without waiting for the next file.
     *
     * @param stopped A condition to check between chunks.
     * @return
     */
    public Transfer stopWhen(BooleanSupplier stopped) {
        this.stopWhen = stopped == null ? () -> false : stopped;

        return this;
    }

    /**
     * Requests a stop at the next chunk boundary. Files which are already written stay written, and
     * the ones never started are simply absent from the report.
     *
     * @return {@code true} if this call changed the state.
     */
    public boolean cancel() {
        return cancelled.compareAndSet(false, true);
    }

    /**
     * @return {@code true} once {@link #cancel()} has been requested.
     */
    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * <p>
     * Builds the stream of {@link Progress} events, updated by bytes rather than only per file.
     * </p>
     * <p>
     * The transfer starts on the first subscription and stops when that subscription is disposed.
     * </p>
     *
     * @return A event stream which emits {@link Progress}.
     */
    public Signal<Progress> progress() {
        return new Signal<>((observer, disposer) -> {
            disposer.add(this::cancel);
            try {
                TransferReport report = execute(published -> {
                    if (!disposer.isDisposed()) {
                        observer.accept(published);
                    }
                }, () -> disposer.isDisposed() || cancelled.get());
                observer.accept(report.progress());
                observer.complete();
            } catch (Throwable e) {
                observer.error(e);
            }

            return disposer;
        });
    }

    /**
     * Builds the stream which emits the single {@link TransferReport} of a finished transfer.
     *
     * @return A event stream which emits a {@link TransferReport}.
     */
    public Signal<TransferReport> report() {
        return new Signal<>((observer, disposer) -> {
            disposer.add(this::cancel);
            try {
                observer.accept(execute(ignored -> {
                }, () -> disposer.isDisposed() || cancelled.get()));
                observer.complete();
            } catch (Throwable e) {
                observer.error(e);
            }

            return disposer;
        });
    }

    /**
     * <p>
     * Builds the stream which announces every selected {@link Location} as the transfer takes it up,
     * which is the shape {@code observeCopyingTo} and {@code observeMovingTo} have always had: one item
     * per file, a file the existing-file mode leaves alone is still announced, and the stream ends in
     * error at the first file which cannot be moved.
     * </p>
     * <p>
     * Combine with {@link #classic()} to keep the classic behaviour in full.
     * </p>
     *
     * @return A event stream which emits the operated {@link Location}s.
     */
    public Signal<Location> locations() {
        return new Signal<>((observer, disposer) -> {
            disposer.add(this::cancel);
            try {
                TransferReport report = execute(ignored -> {
                }, () -> disposer.isDisposed() || cancelled.get(), file -> observer.accept(file));
                Throwable error = report.failed().values().stream().findFirst().orElse(null);
                if (error != null) {
                    observer.error(error);
                } else {
                    observer.complete();
                }
            } catch (Throwable e) {
                observer.error(e);
            }

            return disposer;
        });
    }

    /**
     * <p>
     * Runs the transfer on this thread and waits for its outcome. The failures of individual files
     * are collected in the report rather than thrown, because a half-copied tree is information a
     * caller needs in order to retry.
     * </p>
     *
     * @return A {@link TransferReport}.
     */
    public TransferReport run() {
        return execute(ignored -> {
        }, () -> cancelled.get());
    }

    /**
     * Publishes progress through the sink and runs the whole transfer once.
     *
     * @param publisher A sink for {@link Progress} events.
     * @param stopped A condition which aborts the transfer.
     * @return A {@link TransferReport}.
     */
    private synchronized TransferReport execute(Publisher publisher, BooleanSupplier request) {
        return execute(publisher, request, null);
    }

    /**
     * Runs the transfer, announcing every selected file to {@code emitted} before it moves, which is
     * what the classic {@code observe*} streams do.
     */
    private synchronized TransferReport execute(Publisher publisher, BooleanSupplier request,
            Consumer<Location> emitted) {
        // Every check promotes a caller's reason to stop into a cancellation, so the workers, the
        // chunk loops and the report all see the same ending.
        BooleanSupplier stopped = () -> stopping(request);
        Object announcing = new Object();
        Consumer<Location> announce = emitted == null ? file -> {
        } : file -> {
            synchronized (announcing) {
                emitted.accept(file);
            }
        };
        Option o = option.apply(new Option());
        Path root = destination == null ? null : destination.directory(o.allocator.toString()).path;
        exhausted.set(0);
        arrived.set(0);
        if (root == null && routes.stream().anyMatch(route -> route.target() == null)) {
            throw new IllegalStateException("A destination is required.");
        }
        List<Entry> entries = entries(o, root);
        if (stopped.getAsBoolean()) {
            return cancelled();
        }

        if (mode == Mode.MOVE) {
            checkWritable(entries);
            List<Tree> trees = bulkRename ? wholeTrees(entries, o, stopped) : List.of();
            if (stopped.getAsBoolean()) {
                return cancelled();
            }
            if (trees.size() == entries.size() && !trees.isEmpty()) {
                TransferReport renamed = rename(trees, publisher, stopped);
                if (renamed != null) {
                    return renamed;
                }
            }
        }

        if (o.sync && root != null) {
            synchronize(o, root, entries, stopped);
            if (stopped.getAsBoolean()) {
                return cancelled();
            }
        }
        Work work = measure(o, entries, stopped);
        Progress progress = this.progress = new Progress(work.items().size(), work.bytes());
        if (stopped.getAsBoolean()) {
            return cancelled(progress);
        }
        synchronized (announcing) {
            publisher.accept(progress);
        }

        List<Item> items = work.items();
        List<Watch> watching = this.watching = items.stream().map(Watch::new).toList();
        int workers = workers(items, o);
        Map<Location, Throwable> failed = new LinkedHashMap();
        AtomicReference<Throwable> fatal = new AtomicReference();
        List<Location> transferred = new ArrayList();
        List<Location> skipped = new ArrayList();
        createRoot(root, fatal);
        if (fatal.get() == null) {
            Flow flow = new Flow(progress, publisher, transferred, skipped, failed, fatal, announcing, watching);
            Gate gate = new Gate(Math.max(1, Math.min(workers, items.size())), workers);
            // The automatic worker count no longer serializes a whole batch around one large
            // unbuffered copy: those copies alone are throttled, per volume, inside move(). An
            // explicit parallel count is the caller's own call, so it is left unthrottled.
            UnbufferedGate unbuffered = new UnbufferedGate(parallel == 0 && o.parallel == 0);
            try {
                if (workers == 1) {
                    // One file after another, on the thread which asked for the transfer: no pool to
                    // start and no handoff, so a caller on its own thread keeps it, and a handful of
                    // files costs what a handful of files costs.
                    createDirectories(gate, work.directories(), o, stopped, fatal);
                    for (Item item : items) {
                        if (stopped.getAsBoolean()) {
                            break;
                        }
                        transfer(item, o, gate, unbuffered, flow::accept, stopped, announce);
                    }
                    flow.finish();
                } else {
                    runPool(workers, gate, unbuffered, flow, items, work.directories(), o, stopped, announce, fatal);
                }
            } finally {
                gate.wake();
            }
            tidy(work, o);

            return report(progress, transferred, skipped, failed, fatal.get());
        }

        return report(progress, List.of(), List.of(), failed, fatal.get());
    }

    private TransferReport cancelled() {
        return cancelled(this.progress = new Progress(0, 0L));
    }

    private TransferReport cancelled(Progress progress) {
        return finished(new TransferReport(progress, List.of(), List.of(), Map.of(), true));
    }

    /**
     * Runs the files through a pool and drains their events here, so several files travel at once while
     * the progress a caller sees still arrives one record at a time.
     */
    private void runPool(int workers, Gate gate, UnbufferedGate unbuffered, Flow flow, List<Item> items,
            List<Dir> directories, Option o, BooleanSupplier stopped, Consumer<Location> announce,
            AtomicReference<Throwable> fatal) {
        ExecutorService pool = Executors.newFixedThreadPool(workers, named("Transfer"));
        LinkedBlockingQueue<Object> events = new LinkedBlockingQueue();
        CountDownLatch settled = new CountDownLatch(items.size());
        try {
            createDirectories(pool, gate, directories, o, stopped, fatal);
            List<Item> order = submissionOrder(items, unbuffered);
            int submitted = 0;
            for (Item item : order) {
                if (stopped.getAsBoolean()) {
                    break;
                }
                pool.execute(() -> {
                    transfer(item, o, gate, unbuffered, events::add, stopped, announce);
                    settled.countDown();
                });
                submitted++;
            }
            for (int index = submitted; index < order.size(); index++) {
                settled.countDown();
            }
            if (stopped.getAsBoolean()) {
                terminate(pool);
                flow.finish();
            } else {
                Thread tuner = adaptive ? tune(gate) : null;
                pump(flow, events, settled, items.size(), stopped, pool);
                if (tuner != null) {
                    tuner.interrupt();
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The order files are handed to the pool. In the automatic, largest-first scheduling the files
     * which would only wait behind their volume's unbuffered slot come first in line, so without
     * this every worker could be parked on that slot while the small files behind them never start.
     * One candidate per volume leads, the ordinary files follow, and the rest of the candidates
     * come last: by the time a worker reaches them, the slot is the only work left. The classic
     * order is left alone.
     */
    private List<Item> submissionOrder(List<Item> items, UnbufferedGate unbuffered) {
        if (classic || !unbuffered.enabled) {
            return items;
        }
        List<Item> first = new ArrayList();
        List<Item> ordinary = new ArrayList();
        List<Item> deferred = new ArrayList();
        Set<Object> volumes = new HashSet();
        for (Item item : items) {
            if (!WindowsFileCopy.candidate(item.from(), item.to(), item.size())) {
                ordinary.add(item);
            } else if (volumes.add(UnbufferedGate.volume(item.from()))) {
                first.add(item);
            } else {
                deferred.add(item);
            }
        }
        first.addAll(ordinary);
        first.addAll(deferred);

        return first;
    }

    /**
     * Whether the transfer should stop now, remembering the reason so the rest of the engine unwinds
     * the same way whether the caller pressed a button or disposed the subscription.
     */
    private boolean stopping(BooleanSupplier request) {
        if (!request.getAsBoolean() && !stopWhen.getAsBoolean()) {
            return false;
        }
        cancelled.set(true);

        return true;
    }

    /**
     * Turns the {@link Route}s into where each source has to go. A route which names its own target is
     * planned: the source lands exactly there and the classic selection does not apply to it.
     */
    private List<Entry> entries(Option o, Path root) {
        List<Entry> entries = new ArrayList(routes.size());
        for (Route route : routes) {
            Location source = route.source();
            Location target = route.target();
            // A mounted archive root is copied by its contents, the same way the classic operations
            // have always copied it, whoever asks.
            int strip = Math.max(o.strip, source instanceof Directory directory && directory.stripping() ? 1 : 0);
            if (target == null) {
                entries.add(new Entry(source.path, root, false, strip, source.path.getFileSystem()));
            } else {
                entries.add(new Entry(source.path, target.path, true, 1, source.path.getFileSystem()));
            }
        }

        return entries;
    }

    /**
     * Removes what the destination holds and no source asks for, which is what makes a synchronized
     * transfer a mirror rather than an accumulation.
     */
    private void synchronize(Option o, Path root, List<Entry> entries, BooleanSupplier stopped) {
        List<Path> bases = new ArrayList();
        for (Entry entry : entries) {
            Path from = entry.from();
            Path parent = from.getParent();
            if (Files.exists(from)) {
                bases.add(entry.strip() == 0 && parent != null ? parent : from);
            }
        }
        Scan scan = new Scan(root, o, FileSystems.getDefault(), o.strip);
        try (Stream<Path> tree = Files.walk(root)) {
            var paths = tree.iterator();
            while (paths.hasNext() && !stopped.getAsBoolean()) {
                Path path = paths.next();
                if (path.equals(root) || !Files.isRegularFile(path)) {
                    continue;
                }
                Path relative = root.relativize(path);
                if (!scan.accept(relative, null) || bases.stream()
                        .anyMatch(base -> Files.exists(base.resolve(relative.toString())))) {
                    continue;
                }
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    // A file which refuses to go is left for the transfer to overwrite.
                }
            }
        } catch (IOException e) {
            // A destination which cannot be walked is not a reason to refuse the whole transfer.
        }
    }

    private TransferReport report(Progress progress, List<Location> transferred, List<Location> skipped,
            Map<Location, Throwable> failed, Throwable fatal) {
        if (fatal != null && failed.isEmpty()) {
            failed.put(routes.get(0).source(), fatal);
        }

        return finished(new TransferReport(progress, List.copyOf(transferred), List.copyOf(skipped), Map.copyOf(failed),
                cancelled.get()));
    }

    // =======================================================
    // Planning
    // =======================================================
    /** A read-only archive cannot give its files away. */
    private void checkWritable(List<Entry> entries) {
        for (Entry entry : entries) {
            if (entry.fileSystem() instanceof ArchiveFileSystem archive && archive.isReadOnly()) {
                throw new ReadOnlyFileSystemException();
            }
        }
    }

    /**
     * The sources which can be moved by renaming one directory: whole directories, nothing narrowing
     * the selection, and both ends on one volume. An empty list means the files have to travel one by
     * one.
     */
    private List<Tree> wholeTrees(List<Entry> entries, Option o, BooleanSupplier stopped) {
        if (!o.patterns.isEmpty() || o.filter != null || o.sync || o.depth != Integer.MAX_VALUE) {
            return List.of();
        }
        List<Tree> trees = new ArrayList();
        for (Entry entry : entries) {
            if (stopped.getAsBoolean()) {
                return List.of();
            }
            Path from = entry.from();
            if (!Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) {
                return List.of();
            }
            // A mounted archive root and a drive root have no name of their own, so there is no tree
            // named after them to move: their contents go file by file.
            Path name = from.getFileName();
            if (name == null) {
                return List.of();
            }
            // A planned route already names where the tree lands; otherwise the departure name is kept.
            Path to = entry.planned() ? entry.to() : (entry.strip() == 0 ? entry.to().resolve(name.toString()) : null);
            if (to == null || same(from, to) || same(from, entry.to()) || Files.exists(to) || !Volumes.renameable(from,
                    to)) {
                return List.of();
            }
            trees.add(new Tree(from, to));
        }

        return trees;
    }

    private static boolean same(Path one, Path two) {
        try {
            return Files.isSameFile(one, two);
        } catch (IOException e) {
            return one.equals(two);
        }
    }

    /**
     * Renames the trees. {@code null} is returned when one of them refuses, which sends the caller
     * back to the measured path; a rename can fail for reasons no probe predicts.
     */
    private TransferReport rename(List<Tree> trees, Publisher publisher, BooleanSupplier stopped) {
        Progress progress = this.progress = new Progress(trees.size(), 0L);
        List<Location> moved = new ArrayList();
        for (Tree tree : trees) {
            if (stopped.getAsBoolean()) {
                return finished(new TransferReport(progress, List.copyOf(moved), List.of(), Map.of(), true));
            }
            try {
                Files.move(tree.from(), tree.to(), StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                return null;
            }
            moved.add(Locator.directory(tree.from()));
            progress.location = Locator.directory(tree.from());
            publisher.accept(progress);
        }

        return finished(new TransferReport(progress, List.copyOf(moved), List.of(), Map.of(), cancelled.get()));
    }

    /** Measures the sources once, so the totals and the layout are known before anything moves. */
    private Work measure(Option o, List<Entry> entries, BooleanSupplier stopped) {
        List<Dir> directories = new ArrayList();
        List<Item> items = new ArrayList();
        Set<Path> kept = new HashSet();
        long[] bytes = new long[1];

        for (Entry entry : entries) {
            if (stopped.getAsBoolean()) {
                break;
            }
            Path from = entry.from();
            if (Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS)) {
                // The classic copy and move keep the departure name, which the base path encodes. A
                // filesystem root - an archive's inside, a drive letter - has no parent to take it from.
                Path parent = from.getParent();
                Path base = entry.strip() == 0 && parent != null ? parent : from;
                Scan scan = new Scan(entry.to(), o, entry.fileSystem(), entry.strip());
                // The walk maps a directory onto its own destination root without visiting that root,
                // so it has to be asked for here or the first file would land nowhere. Where the source
                // root itself is what gets copied (a planned route, or a stripped selection), its
                // timestamp belongs to that root as well.
                boolean mapped = entry.planned() || entry.strip() > 0;
                directories.add(new Dir(mapped ? from : null, scan.root, entry.planned()));
                if (!entry.planned() && entry.strip() > 0) {
                    // Stripping means the contents were asked for, so the emptied shell stays.
                    kept.add(from);
                }
                measure(from, base, scan, o, directories, items, bytes, stopped);
            } else if (Files.exists(from)) {
                long size = size(from);
                Path to = entry.planned() ? entry.to() : entry.to().resolve(from.getFileName().toString());
                items.add(new Item(Locator.file(from), from, to, size, time(from)));
                if (entry.planned() && to.getParent() != null) {
                    // A route may name a folder nothing else creates, so ask for it explicitly.
                    directories.add(new Dir(null, to.getParent(), false));
                }
                bytes[0] += size;
            }
        }
        if (stopped.getAsBoolean()) {
            return new Work(List.copyOf(directories), List.copyOf(items), bytes[0], Set.copyOf(kept));
        }
        // Biggest first, so a lone huge file does not wait behind a hundred small ones, and stable
        // within that so a sequential transfer stays reproducible. The classic stream leaves the order
        // of the tree alone, because that is the order its callers have always seen.
        if (!classic) {
            items.sort(Comparator.comparingLong((Item item) -> item.size()).reversed()
                    .thenComparing(item -> item.from().toString()));
        }
        directories.sort(Comparator.comparingInt(dir -> dir.to().getNameCount()));
        measuring.accept(items.size());

        return new Work(List.copyOf(directories), List.copyOf(items), bytes[0], Set.copyOf(kept));
    }

    /**
     * Passes the running count of found files along, often enough for a label to climb and rarely
     * enough that a share's slow walk is not slowed by the telling.
     */
    private void count(int found, long[] tick) {
        long now = System.nanoTime();
        if (now - tick[0] < MEASURE_INTERVAL) {
            return;
        }
        tick[0] = now;
        measuring.accept(found);
    }

    private void measure(Path source, Path base, Scan scan, Option o, List<Dir> directories, List<Item> items,
            long[] bytes, BooleanSupplier stopped) {
        long[] tick = new long[1];
        try {
            Files.walkFileTree(source, Set.of(), o.depth, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attrs) throws IOException {
                    if (stopped.getAsBoolean()) {
                        return FileVisitResult.TERMINATE;
                    }
                    Path relative = base.relativize(path);
                    if (path != base && scan.withoutDirectory(relative, attrs)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path made = scan.locate(relative);
                    if (!made.equals(scan.root)) {
                        directories.add(new Dir(path, made, true));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                    if (stopped.getAsBoolean()) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isDirectory()) {
                        // A walk at its depth limit reports the boundary directories here instead of
                        // visiting them as directories, and a directory is not a file to copy.
                        return FileVisitResult.CONTINUE;
                    }
                    Path relative = base.relativize(path);
                    if (scan.accept(relative, attrs)) {
                        long size = attrs.size();
                        items.add(new Item(Locator.file(path), path, scan.locate(relative), size, attrs.lastModifiedTime()));
                        bytes[0] += size;
                        count(items.size(), tick);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw I.quiet(e);
        }
    }

    private void createRoot(Path root, AtomicReference<Throwable> fatal) {
        if (root == null || Files.exists(root)) {
            return;
        }
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            fatal.compareAndSet(null, e);
        }
    }

    /** Creates the destination directories on this thread, for a transfer with no pool to hand them to. */
    private void createDirectories(Gate gate, List<Dir> directories, Option o, BooleanSupplier stopped,
            AtomicReference<Throwable> fatal) {
        boolean replace = o.existingMode <= 2;
        for (Dir directory : directories) {
            if (stopped.getAsBoolean()) {
                return;
            }
            try {
                create(directory.to(), replace);
            } catch (IOException e) {
                fatal.compareAndSet(null, e);
                return;
            }
        }
    }

    /** Creates the destination directories, so an empty source directory is not lost on the way. */
    private void createDirectories(ExecutorService workers, Gate gate, List<Dir> directories, Option o,
            BooleanSupplier stopped, AtomicReference<Throwable> fatal) {
        if (directories.isEmpty()) {
            return;
        }
        CountDownLatch settled = new CountDownLatch(directories.size());
        boolean replace = o.existingMode <= 2;
        for (Dir directory : directories) {
            createOne(directory.to(), replace, workers, gate, stopped, fatal, settled);
        }
        await(settled);
    }

    /**
     * Creates one directory, clearing a file which sits in its way when the mode allows replacing. A
     * planned name can collide with an existing file, and a transfer which refused to make room would
     * strand every file below it.
     */
    private void createOne(Path directory, boolean replace, ExecutorService workers, Gate gate,
            BooleanSupplier stopped, AtomicReference<Throwable> fatal, CountDownLatch settled) {
        workers.execute(() -> {
            try {
                gate.acquire();
                try {
                    if (!stopped.getAsBoolean()) {
                        create(directory, replace);
                    }
                } finally {
                    gate.release();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                fatal.compareAndSet(null, e);
            } finally {
                settled.countDown();
            }
        });
    }

    private static void create(Path directory, boolean replace) throws IOException {
        try {
            Files.createDirectories(directory);
        } catch (FileAlreadyExistsException blocked) {
            if (!replace || Files.isDirectory(directory)) {
                throw blocked;
            }
            Files.delete(directory);
            Files.createDirectories(directory);
        }
    }

    /**
     * <p>
     * Lays the emptied parts of the tree to rest, the way the classic operations do in
     * {@code postVisitDirectory}: a destination directory which received nothing is removed, and a
     * moved-from directory which is now empty follows it, while the timestamps of what remains come
     * from the source.
     * </p>
     * <p>
     * Walking deepest first lets a chain of emptied directories collapse in one pass.
     * </p>
     */
    private void tidy(Work work, Option o) {
        List<Dir> directories = work.directories();
        List<Dir> deepest = new ArrayList(directories);
        java.util.Collections.reverse(deepest);
        for (Dir dir : deepest) {
            if (dir.from() == null) {
                // A folder the plan asked for is meant to hold its files, not to be tidied away.
                continue;
            }
            if (dir.prune() && mode == Mode.MOVE && !work.kept().contains(dir.from())) {
                deleteIfEmpty(dir.from());
            }
            keepTime(dir.from(), dir.to());
            if (dir.prune() && !keeping) {
                deleteIfEmpty(dir.to());
            }
        }
    }

    private static void deleteIfEmpty(Path directory) {
        try (Stream<Path> children = Files.list(directory)) {
            if (children.findAny().isEmpty()) {
                Files.delete(directory);
            }
        } catch (IOException | RuntimeException e) {
            // A directory which is gone or busy has nothing left to tidy.
        }
    }

    // =======================================================
    // Running
    // =======================================================
    /** Transfers one file, trying it again if the storage shrugged, and never throwing into the pool. */
    private void transfer(Item item, Option o, Gate gate, UnbufferedGate unbuffered, Sink sink,
            BooleanSupplier stopped, Consumer<Location> announce) {
        long bytes = 0;
        boolean skipped = false;
        Throwable error = null;
        try {
            gate.acquire();
            try {
                if (stopped.getAsBoolean()) {
                    error = new InterruptedException();
                } else {
                    // The classic walk announces a file before it moves it, so a reader of the
                    // announced location still sees the source. Once, however often the file is tried.
                    announce.accept(item.source());
                    // A caller watching bytes needs to know which file they belong to, which for a
                    // three gigabyte file is worth more than waiting until it finishes.
                    sink.send(new Start(item));
                    for (int attempt = 0;; attempt++) {
                        if (stopped.getAsBoolean()) {
                            error = new InterruptedException();
                            break;
                        }
                        try {
                            if (existing(item, o) == Existing.SKIP) {
                                skipped = true;
                                bytes = item.size();
                            } else {
                                bytes = move(item, o, unbuffered, sink, stopped);
                                if (bytes < 0) {
                                    skipped = true;
                                    bytes = item.size();
                                }
                            }
                            error = null;
                            break;
                        } catch (Throwable e) {
                            error = e;
                            if (permanent(e) || exhausted.get() >= GIVE_UP) {
                                // Either it would answer the same way tomorrow, or so many files have
                                // already failed here that waiting this one out is not the caller's
                                // best use of the time.
                                break;
                            }
                            if (attempt >= retry || !wait(attempt)) {
                                exhausted.incrementAndGet();
                                break;
                            }
                            // The bytes of an unfinished attempt are taken back before the file starts
                            // over, so a retry cannot leave the bar further along than the total.
                            sink.send(new Restart(item));
                        }
                    }
                }
            } finally {
                gate.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = new InterruptedException();
        } catch (Throwable e) {
            error = e;
        }

        sink.send(new Outcome(item, bytes, skipped, error));
    }

    /**
     * Whether a failure would answer the same way tomorrow. A name taken, a permission refused or a
     * sealed archive is a fact about the file, not a stutter of the storage.
     */
    private static boolean permanent(Throwable error) {
        return error instanceof FileAlreadyExistsException || error instanceof AccessDeniedException
                || error instanceof NotDirectoryException || error instanceof ReadOnlyFileSystemException
                || error instanceof IllegalArgumentException || error instanceof Cancelled
                || error instanceof InterruptedException;
    }

    /**
     * Waits out a failing storage, giving up the wait when the transfer is no longer wanted.
     *
     * @return {@code true} to try again.
     */
    private boolean wait(int attempt) {
        try {
            Thread.sleep(Math.min(2_000L, 200L << attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            return false;
        }

        return !cancelled.get();
    }

    /**
     * Sends one file, keeping the rename fast path for a move on the same volume and publishing every
     * chunk of a copy.
     */
    private long move(Item item, Option option, UnbufferedGate unbuffered, Sink sink, BooleanSupplier stopped)
            throws IOException {
        if (mode == Mode.COPY) {
            // Only the unbuffered copy itself takes the volume's slot, and only for the attempt: a
            // fallback to the ordinary stream below releases it again, so the other files in the
            // batch keep travelling on their own workers.
            Semaphore slot = unbuffered.acquire(item.from(), item.to(), item.size(), stopped);
            try {
                try {
                    long copied = WindowsFileCopy.copy(item.from(), item.to(), item.size(), option.existingMode < 3,
                            stopped, bytes -> publish(sink, item, bytes));
                    if (copied >= 0) {
                        return copied;
                    }
                } catch (FileAlreadyExistsException collision) {
                    if (option.existingMode == 3) {
                        return -1;
                    }
                    throw collision;
                } catch (InterruptedIOException e) {
                    throw new Cancelled();
                }
            } finally {
                unbuffered.release(slot);
            }
        }
        if (mode == Mode.MOVE && Volumes.renameable(item.from(), item.to())) {
            try {
                Files.move(item.from(), item.to(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                publish(sink, item, item.size());

                return item.size();
            } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException e) {
                // A copy with progress is the honest fallback.
            }
        }

        long copied = copy(item, sink);
        if (mode == Mode.MOVE) {
            Files.delete(item.from());
        }

        return copied;
    }

    /**
     * Applies the existing-file mode of the {@link Option}. A destination which stays as it is counts
     * the file as processed without moving a byte, exactly as {@code CymaticScan} does.
     */
    private Existing existing(Item item, Option o) throws IOException {
        // The default mode replaces whatever is there, so asking the destination first is a round trip
        // a share would charge for every single file.
        return o.existingMode == 0 || o.canReplace(item.from(), item.to()) ? Existing.WRITE : Existing.SKIP;
    }

    /**
     * <p>
     * Sends one file by the cheapest route for the pair of providers involved. Between two real file
     * systems a chunked loop beats {@link Files#copy}, which pays for more than the bytes on a share;
     * a large file goes further with its reads and writes overlapping. Anything else is left to the
     * provider, which knows how to stage its own entries.
     * </p>
     * <p>
     * A file on disk is written to a sibling temporary file and only moved to its real name once it
     * has arrived completely, so a cancelled or failed copy leaves neither a partial file nor a
     * truncated version of what was already there.
     * </p>
     */
    private long copy(Item item, Sink sink) throws IOException {
        Path target = item.to();
        if (!Volumes.onDisk(target)) {
            Files.copy(item.from(), target, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING);
            publish(sink, item, item.size());

            return item.size();
        }
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            try {
                return copyFresh(item, target, sink);
            } catch (FileAlreadyExistsException raced) {
                // Another writer created the destination first; replace it through staging below.
            }
        }
        Path staging = Files.createTempFile(target.toAbsolutePath().getParent(), ".psychopath-copy-", ".tmp");
        try {
            long copied;
            boolean provider = !Volumes.onDisk(item.from());
            if (provider) {
                Files.copy(item.from(), staging, StandardCopyOption.COPY_ATTRIBUTES,
                        StandardCopyOption.REPLACE_EXISTING);
                copied = item.size();
            } else {
                copied = item.size() >= PIPELINE_THRESHOLD ? copyPipelined(item, staging, sink, false)
                        : copyInline(item, staging, sink, false);
            }
            checkCancelled();
            commit(staging, target);
            keepTime(item);
            if (provider) {
                publish(sink, item, item.size());
            }

            return copied;
        } finally {
            discard(staging);
        }
    }

    /**
     * Writes a destination which did not exist yet directly under its real name. A partial result is
     * removed before a cancellation or failure returns, while an existing destination always goes
     * through staging so it is never exposed to a truncating write.
     */
    private long copyFresh(Item item, Path target, Sink sink) throws IOException {
        boolean provider = !Volumes.onDisk(item.from());
        try {
            long copied;
            if (provider) {
                Files.copy(item.from(), target, StandardCopyOption.COPY_ATTRIBUTES);
                copied = item.size();
            } else {
                copied = item.size() >= PIPELINE_THRESHOLD ? copyPipelined(item, target, sink, true)
                        : copyInline(item, target, sink, true);
            }
            checkCancelled();
            keepTime(item);
            if (provider) {
                publish(sink, item, item.size());
            }

            return copied;
        } catch (FileAlreadyExistsException raced) {
            throw raced;
        } catch (IOException | RuntimeException | Error failure) {
            discard(target);
            throw failure;
        }
    }

    /** Publishes a completed staging file under its real name. */
    private static void commit(Path staging, Path target) throws IOException {
        try {
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Removes a staging file which was not published, including a read-only one left by a filter. */
    private static void discard(Path staging) {
        try {
            Files.deleteIfExists(staging);
        } catch (IOException e) {
            try {
                Files.setAttribute(staging, "dos:readonly", false, LinkOption.NOFOLLOW_LINKS);
                Files.deleteIfExists(staging);
            } catch (IOException | RuntimeException ignored) {
                // Nothing else can be done; the real destination was never touched.
            }
        }
    }

    /** Copies a file chunk by chunk, publishing every chunk. */
    private long copyInline(Item item, Path target, Sink sink, boolean createNew) throws IOException {
        long total = 0;
        ByteBuffer buffer = buffer();
        try (FileChannel input = FileChannel.open(item.from(), StandardOpenOption.READ);
                FileChannel output = open(target, createNew)) {
            while (true) {
                checkCancelled();
                buffer.clear();
                int read = input.read(buffer);
                if (read < 0) {
                    break;
                }
                buffer.flip();
                while (buffer.hasRemaining()) {
                    output.write(buffer);
                }
                publish(sink, item, read);
                total += read;
            }
        } catch (ClosedByInterruptException e) {
            throw new Cancelled();
        }

        return total;
    }

    /**
     * A working buffer for this worker. Handing out a megabyte per file is waste a share makes the
     * caller pay for, so a worker keeps one buffer for as long as it runs.
     */
    private static final ThreadLocal<ByteBuffer> working = new ThreadLocal();

    private static ByteBuffer buffer() {
        ByteBuffer buffer = working.get();
        if (buffer == null) {
            buffer = ByteBuffer.allocate(BUFFER_SIZE);
            working.set(buffer);
        }

        return buffer;
    }

    /**
     * <p>
     * Copies a large file with a reader filling buffers while this thread drains them, so the write
     * round trip of one chunk overlaps the read round trip of the next. Where every call waits on a
     * network, that overlap is most of the speed.
     * </p>
     * <p>
     * The writing stays on the worker thread, because two threads on one {@link FileChannel} would
     * fight over its position.
     * </p>
     */
    private long copyPipelined(Item item, Path target, Sink sink, boolean createNew) throws IOException {
        ArrayBlockingQueue<ByteBuffer> empty = new ArrayBlockingQueue<>(PIPELINE_DEPTH);
        ArrayBlockingQueue<Object> filled = new ArrayBlockingQueue<>(PIPELINE_DEPTH);
        for (int index = 0; index < PIPELINE_DEPTH; index++) {
            empty.add(ByteBuffer.allocateDirect(BUFFER_SIZE));
        }
        AtomicReference<Throwable> failure = new AtomicReference();
        Thread reader = new Thread(() -> fill(item.from(), empty, filled, failure), "Psychopath-Transfer-Reader");
        reader.setDaemon(true);
        reader.start();
        long written = 0;
        try (FileChannel output = open(target, createNew)) {
            while (true) {
                checkCancelled();
                Object buffer = next(filled, reader);
                if (buffer == END) {
                    break;
                }
                if (buffer instanceof Throwable error) {
                    throw asIOException(error);
                }
                ByteBuffer chunk = (ByteBuffer) buffer;
                int size = chunk.remaining();
                while (chunk.hasRemaining()) {
                    output.write(chunk);
                }
                chunk.clear();
                empty.add(chunk);
                publish(sink, item, size);
                written += size;
            }
        } catch (ClosedByInterruptException e) {
            throw new Cancelled();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure.compareAndSet(null, new Cancelled());
        } finally {
            reader.interrupt();
        }
        Throwable error = failure.get();
        if (error != null) {
            throw asIOException(error);
        }

        return written;
    }

    /** Waits for the reader, giving up when the transfer is cancelled or the reader has died. */
    private Object next(ArrayBlockingQueue<Object> filled, Thread reader) throws InterruptedException {
        while (true) {
            Object buffer = filled.poll(POLL_TIMEOUT, TimeUnit.MILLISECONDS);
            if (buffer != null) {
                return buffer;
            }
            if (cancelled.get() || !reader.isAlive()) {
                return END;
            }
        }
    }

    private void fill(Path source, ArrayBlockingQueue<ByteBuffer> empty, ArrayBlockingQueue<Object> filled,
            AtomicReference<Throwable> failure) {
        try (FileChannel input = FileChannel.open(source, StandardOpenOption.READ)) {
            while (!cancelled.get()) {
                ByteBuffer buffer = empty.poll(POLL_TIMEOUT, TimeUnit.MILLISECONDS);
                if (buffer == null) {
                    continue;
                }
                buffer.clear();
                int read = input.read(buffer);
                if (read < 0) {
                    break;
                }
                buffer.flip();
                filled.put(buffer);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable e) {
            failure.compareAndSet(null, e);
        } finally {
            try {
                filled.put(END);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Opens the output for one copy attempt, never truncating a file which already existed. */
    private FileChannel open(Path target, boolean createNew) throws IOException {
        if (createNew) {
            return FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
        }
        return FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void publish(Sink sink, Item item, long bytes) {
        if (bytes > 0) {
            arrived.addAndGet(bytes);
            sink.send(new Chunk(item, bytes));
        }
    }

    /** A file which stopped because the transfer did: not a failure of the file itself. */
    private static final class Cancelled extends IOException {
        private static final long serialVersionUID = 1L;

        Cancelled() {
            super("The transfer is cancelled.");
        }
    }

    private void checkCancelled() throws IOException {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
            throw new Cancelled();
        }
    }

    /**
     * <p>
     * The bookkeeping between a running transfer and the progress it publishes. One object holds the
     * state so the two ways of driving it &mdash; a pool whose events are drained here, or one file
     * after another on the calling thread &mdash; agree on what a progress event means.
     * </p>
     */
    private final class Flow {

        private final Progress progress;

        private final Publisher publisher;

        private final List<Location> transferred;

        private final List<Location> skipped;

        private final Map<Location, Throwable> failed;

        private final AtomicReference<Throwable> fatal;

        private final Object announcing;

        /** Bytes published for a file which never finished, so cancelling or failing halfway does not take them back. */
        private final Map<Item, Long> landed = new HashMap();

        /** Files taken up and not settled yet, in the order they were started. */
        private final Map<Item, Boolean> running = new LinkedHashMap();

        /** What each file of this transfer has reached, for a caller watching them one by one. */
        private final Map<Item, Watch> watched = new HashMap();

        private long inFlight;

        private int inFlightFiles;

        private int finished;

        private long lastPublish;

        Flow(Progress progress, Publisher publisher, List<Location> transferred, List<Location> skipped,
                Map<Location, Throwable> failed, AtomicReference<Throwable> fatal, Object announcing,
                List<Watch> watching) {
            this.progress = progress;
            this.publisher = publisher;
            this.transferred = transferred;
            this.skipped = skipped;
            this.failed = failed;
            this.fatal = fatal;
            this.announcing = announcing;
            for (Watch watch : watching) {
                watched.put(watch.item, watch);
            }
        }

        /**
         * Applies one event from the workers, publishing the result when a file came in and reporting
         * that it did, so a partial update can be held back until the next moment worth telling about.
         */
        boolean accept(Object event) {
            if (event instanceof Start start) {
                // The name changes what the bar means, so it is worth telling about at once. Several
                // files can be moving at once; the one which has been at it longest is the one a
                // caller wants named, because it is the one about to finish.
                running.put(start.item(), Boolean.TRUE);
                inFlightFiles = running.size();
                progress.location = current();
                progress.inflightFiles(inFlightFiles);
                Watch watch = watched.get(start.item());
                if (watch != null) {
                    watch.state = Unit.State.RUNNING;
                }
                publish();
                lastPublish = System.nanoTime();

                return false;
            }
            if (event instanceof Chunk chunk) {
                landed.merge(chunk.item(), chunk.bytes(), Long::sum);
                inFlight += chunk.bytes();
                progress.inflight(inFlight);
                Watch watch = watched.get(chunk.item());
                if (watch != null) {
                    watch.transferred += chunk.bytes();
                }
                // A large file is worth watching move, but not for every megabyte of it.
                long now = System.nanoTime();
                if (now - lastPublish >= REPORT_INTERVAL) {
                    publish();
                    lastPublish = now;
                }

                return false;
            }
            if (event instanceof Restart restart) {
                // The attempt is being undone; the bar goes back to where that file started.
                long partial = landed.getOrDefault(restart.item(), 0L);
                landed.remove(restart.item());
                inFlight = Math.max(0, inFlight - partial);
                progress.inflight(inFlight);
                Watch watch = watched.get(restart.item());
                if (watch != null) {
                    watch.transferred = 0;
                }

                return false;
            }
            if (event instanceof Outcome outcome) {
                finished++;
                running.remove(outcome.item());
                inFlightFiles = running.size();
                long partial = landed.getOrDefault(outcome.item(), 0L);
                landed.remove(outcome.item());
                inFlight = Math.max(0, inFlight - partial);
                long credited = Math.max(partial, outcome.bytes());
                settle(progress, outcome, credited, transferred, skipped, failed, fatal);
                // With work still going, name that rather than the file which just landed.
                progress.location = current();
                progress.inflightFiles(inFlightFiles);
                progress.inflight(inFlight);
                Watch watch = watched.get(outcome.item());
                if (watch != null) {
                    watch.transferred = credited;
                    watch.state = outcome.error() != null ? Unit.State.FAILED
                            : outcome.skipped() ? Unit.State.SKIPPED : Unit.State.DONE;
                }
                publish();
                lastPublish = System.nanoTime();

                return true;
            }

            return false;
        }

        /** The file to name: the oldest still moving, or the last one which settled when none are. */
        private Location current() {
            for (Item item : running.keySet()) {
                return item.source();
            }

            return progress.location;
        }

        void publish() {
            synchronized (announcing) {
                publisher.accept(progress);
            }
        }

        void finish() {
            running.clear();
            inFlightFiles = 0;
            progress.inflightFiles(0);
            progress.inflight(0);
        }
    }

    /**
     * Turns worker events into progress events. Emitting from one thread means a subscriber never sees a
     * half-updated record, and byte updates can be throttled.
     */
    private void pump(Flow flow, LinkedBlockingQueue<Object> events, CountDownLatch settled, int total,
            BooleanSupplier stopped, ExecutorService pool) {
        boolean cancelled = false;
        while (flow.finished < total) {
            if (stopped.getAsBoolean()) {
                cancelled = true;
                break;
            }
            Object event;
            try {
                event = events.poll(POLL_TIMEOUT, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stopped.getAsBoolean();
                cancelled = true;
                break;
            }
            if (event != null) {
                flow.accept(event);
            } else if (settled.getCount() == 0) {
                break;
            }
        }
        if (cancelled) {
            terminate(pool);
        } else {
            await(settled);
        }
        flow.finish();
    }

    /** Stops the worker pool and waits briefly for its files to unwind before the transfer returns. */
    private static void terminate(ExecutorService pool) {
        pool.shutdownNow();
        boolean interrupted = Thread.interrupted();
        try {
            pool.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void settle(Progress progress, Outcome outcome, long credited, List<Location> transferred,
            List<Location> skipped, Map<Location, Throwable> failed, AtomicReference<Throwable> fatal) {
        Throwable error = outcome.error();
        if (error instanceof InterruptedException || error instanceof Cancelled) {
            // A cancelled file is neither a failure nor a transfer, but it is no longer pending.
            progress.update(outcome.item().source(), credited);
            return;
        }
        if (error != null) {
            failed.put(outcome.item().source(), error);
            fatal.compareAndSet(null, error);
            progress.update(outcome.item().source(), credited);
            if (failFast) {
                // The classic walk stops where a file stops it.
                cancel();
            }
            return;
        }
        if (outcome.skipped()) {
            skipped.add(outcome.item().source());
        } else {
            transferred.add(outcome.item().source());
        }
        progress.update(outcome.item().source(), credited);
    }

    private void await(CountDownLatch settled) {
        try {
            settled.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Starts from the requested count and follows the measured throughput. */
    private Thread tune(Gate gate) {
        Thread tuner = new Thread(() -> {
            long previousBytes = arrived.get();
            long previousNanos = System.nanoTime();
            while (!Thread.currentThread().isInterrupted() && !cancelled.get()) {
                try {
                    Thread.sleep(TUNING_INTERVAL);
                } catch (InterruptedException e) {
                    return;
                }
                long now = System.nanoTime();
                long bytes = arrived.get();
                double seconds = (now - previousNanos) / 1_000_000_000.0;
                double rate = seconds <= 0 ? 0 : (bytes - previousBytes) / seconds;
                previousBytes = bytes;
                previousNanos = now;
                gate.tune(rate);
            }
        }, "Psychopath-Transfer-Tuner");
        tuner.setDaemon(true);
        tuner.start();

        return tuner;
    }

    /** The pool size: never more workers than files, and never across a staged archive. */
    private int workers(List<Item> items, Option o) {
        if (items.isEmpty()) {
            return 1;
        }
        for (Item item : items) {
            if (!Volumes.onDisk(item.from()) || !Volumes.onDisk(item.to())) {
                // An archive provider stages its entries, so those transfers have to be serialized.
                return 1;
            }
        }
        // The builder answers first, then the option the caller brought, then what the storage suggests.
        int wanted = parallel > 0 ? parallel : o.parallel;
        if (wanted == 0) {
            // A large local file which qualifies for the unbuffered Win32 copy does not serialize
            // the batch any more: UnbufferedGate lets one such copy feed a volume at a time while
            // the rest of the files travel on this pool.
            wanted = remote(items) ? 8 : 4;
        }

        return Math.max(1, Math.min(wanted, items.size()));
    }

    /** A share answers slowly, and that wait is what several files at once can overlap. */
    private boolean remote(List<Item> items) {
        if (Volumes.remote(items.get(0).to())) {
            return true;
        }
        for (Item item : items) {
            if (Volumes.remote(item.from())) {
                return true;
            }
        }

        return false;
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger count = new AtomicInteger();

        return runnable -> {
            Thread thread = new Thread(runnable, "Psychopath-" + prefix + "-" + count.incrementAndGet());
            thread.setDaemon(true);

            return thread;
        };
    }

    private static long size(Path path) {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).size();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static IOException asIOException(Throwable error) {
        return error instanceof IOException io ? io : new IOException(String.valueOf(error.getMessage()), error);
    }

    /** An archive need not accept a timestamp, but a real file system should be given the chance. */
    private static void keepTime(Path from, Path to) {
        try {
            Files.setLastModifiedTime(to, Files.getLastModifiedTime(from));
        } catch (IOException | UnsupportedOperationException ignored) {
            // Some providers refuse the timestamp; the bytes are what matters.
        }
    }

    /**
     * Restores the timestamp the source carried when the tree was measured, which saves the question
     * a share would otherwise be asked per file.
     */
    private static void keepTime(Item item) {
        if (item.time() == null) {
            return;
        }
        try {
            Files.setLastModifiedTime(item.to(), item.time());
        } catch (IOException | UnsupportedOperationException ignored) {
            // Some providers refuse the timestamp; the bytes are what matters.
        }
    }

    private static FileTime time(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException e) {
            return null;
        }
    }

    /** Where one file's news goes: a queue while several files travel, or straight to the flow. */
    @FunctionalInterface
    private interface Sink {
        void send(Object event);
    }

    /** A progress event sink, called only from the thread which runs the transfer. */
    @FunctionalInterface
    private interface Publisher {
        void accept(Progress progress);
    }

    // =======================================================
    // Selection
    // =======================================================
    /** The file selection of an {@link Option}, read the way {@code CymaticScan} reads it. */
    private static final class Scan {

        private final Path root;

        private final int strip;

        private final BiPredicate<Path, BasicFileAttributes> include;

        private final BiPredicate<Path, BasicFileAttributes> exclude;

        private final BiPredicate<Path, BasicFileAttributes> directory;

        Scan(Path root, Option o, FileSystem fs, int strip) {
            this.root = root;
            this.strip = strip;
            BiPredicate<Path, BasicFileAttributes> include = o.filter;
            BiPredicate<Path, BasicFileAttributes> exclude = null;
            BiPredicate<Path, BasicFileAttributes> directory = null;
            for (String pattern : o.patterns) {
                if (pattern.charAt(0) != '!') {
                    include = or(include, matches(fs, pattern));
                } else if (pattern.endsWith("/**")) {
                    directory = or(directory, matches(fs, pattern.substring(1, pattern.length() - 3)));
                } else {
                    exclude = or(exclude, matches(fs, pattern.substring(1)));
                }
            }
            this.include = include;
            this.exclude = exclude;
            this.directory = directory;
        }

        private static BiPredicate<Path, BasicFileAttributes> or(BiPredicate<Path, BasicFileAttributes> base,
                BiPredicate<Path, BasicFileAttributes> next) {
            return base == null ? next : base.or(next);
        }

        private static BiPredicate<Path, BasicFileAttributes> matches(FileSystem fs, String pattern) {
            PathMatcher matcher = fs.getPathMatcher("glob:".concat(pattern));

            return (path, attrs) -> matcher.matches(path);
        }

        boolean accept(Path relative, BasicFileAttributes attrs) {
            if (exclude != null && exclude.test(relative, attrs)) {
                return false;
            }

            return include == null || include.test(relative, attrs);
        }

        boolean withoutDirectory(Path relative, BasicFileAttributes attrs) {
            return directory != null && directory.test(relative, attrs);
        }

        /** Where a relative source path lands under the destination root. */
        Path locate(Path relative) {
            if (1 < strip) {
                int count = relative.getNameCount();
                relative = count == 1 ? relative.resolveSibling("") : relative.subpath(strip - 1, count);
            }

            return root.resolve(relative.toString());
        }
    }

    /**
     * <p>
     * Lets one unbuffered Win32 copy feed a volume at a time, without serializing the files around
     * it. The copies bypass the cache and expose their access pattern straight to the device, and
     * the gated copies read and write the same volume, so two at once interleave their reads and
     * writes and give back the sequentiality the unbuffered route exists for. Other volumes, and
     * every ordinary buffered copy, are untouched.
     * </p>
     * <p>
     * Only the automatic worker count is throttled this way. A caller who states a parallel count
     * has made the trade-off themselves, so {@link #acquire} is then a no-op.
     * </p>
     */
    static final class UnbufferedGate {

        private final boolean enabled;

        private final Map<Object, Semaphore> slots = new ConcurrentHashMap<>();

        UnbufferedGate(boolean enabled) {
            this.enabled = enabled;
        }

        /**
         * Takes the volume's slot for one unbuffered copy attempt, or returns {@code null} when the
         * file will not take that route (or throttling is off) and nothing needs releasing.
         */
        Semaphore acquire(Path from, Path to, long size, BooleanSupplier stopped) throws IOException {
            if (!enabled || !WindowsFileCopy.candidate(from, to, size)) {
                return null;
            }
            Semaphore slot = slots.computeIfAbsent(volume(from), ignored -> new Semaphore(1, true));
            try {
                while (!slot.tryAcquire(POLL_TIMEOUT, TimeUnit.MILLISECONDS)) {
                    if (stopped.getAsBoolean()) {
                        throw new Cancelled();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Cancelled();
            }
            if (stopped.getAsBoolean()) {
                slot.release();
                throw new Cancelled();
            }

            return slot;
        }

        void release(Semaphore slot) {
            if (slot != null) {
                slot.release();
            }
        }

        /** The identity a volume is throttled by: its file store, or its root where none can be named. */
        private static Object volume(Path from) {
            var store = Volumes.fileStore(from);
            if (store != null) {
                return store;
            }
            Path root = from.toAbsolutePath().getRoot();

            return root == null ? from.toAbsolutePath() : root;
        }
    }

    /** A permit count which follows the measured throughput. */
    private static final class Gate extends Semaphore {

        private static final long serialVersionUID = 1L;

        private final int maximum;

        private final AtomicInteger limit;

        private final AtomicLong lastRate = new AtomicLong(-1);

        Gate(int start, int maximum) {
            super(start);
            this.maximum = Math.max(1, maximum);
            this.limit = new AtomicInteger(Math.min(this.maximum, Math.max(1, start)));
        }

        /** Widens while extra workers still add throughput, narrows when they stop adding any. */
        void tune(double rate) {
            long previous = lastRate.getAndSet((long) rate);
            if (previous <= 0 || rate <= 0) {
                return;
            }
            int current = limit.get();
            if (rate > previous * 1.08) {
                if (current + 1 <= maximum && limit.compareAndSet(current, current + 1)) {
                    release();
                }
            } else if (rate < previous * 0.9) {
                if (current - 1 >= 1 && limit.compareAndSet(current, current - 1)) {
                    reducePermits(1);
                }
            }
        }

        /** Frees anyone waiting for a permit so the pool can shut down. */
        void wake() {
            release(maximum + 1);
        }
    }
}

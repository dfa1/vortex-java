package io.github.dfa1.vortex.demo.telemetry;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/// Log storage over a directory of immutable `.vortex` files, the way Loki or a Parquet lake
/// keeps chunks: appends buffer in memory and [#flush()] seals them into one numbered file,
/// `000008.vortex`, whose time range the [Manifest] records.
///
/// A query prunes twice before decoding anything: whole files by their time range in the manifest,
/// then 8192-row zones inside each file by the zone maps Vortex writes for every column. The
/// buffer is sorted by `ts` before sealing, as a log store does with its in-memory head block,
/// so each zone covers a narrow time slice.
///
/// Under light traffic the timed roll seals tiny files; [#compact()] merges them back into
/// roll-sized ones. Buffered events survive a crash in the write-ahead log ([#open(Path)]), and
/// [#expire(Instant, Duration)] drops files past their retention.
final class LogStore implements Closeable {

    static final ColumnName TS = ColumnName.of("ts");
    static final ColumnName SERVICE = ColumnName.of("service");
    static final ColumnName LEVEL = ColumnName.of("level");
    static final ColumnName TRACE_ID = ColumnName.of("trace_id");
    static final ColumnName STATUS = ColumnName.of("status");
    static final ColumnName LATENCY_MS = ColumnName.of("latency_ms");
    static final ColumnName MSG = ColumnName.of("msg");
    static final ColumnName ATTRIBUTES = ColumnName.of("attributes");

    private static final DType.Struct SCHEMA = DType.structBuilder()
            .field(TS, DTypes.I64)
            .field(SERVICE, DTypes.UTF8)
            .field(LEVEL, DTypes.UTF8)
            .field(TRACE_ID, DTypes.UTF8)
            .field(STATUS, DTypes.I32)
            .field(LATENCY_MS, DTypes.I64)
            .field(MSG, DTypes.UTF8)
            // ponytail: every other key/value as one logfmt string; searchable only by scanning,
            // a column per frequent key (or Vortex's Variant type) when attribute queries matter
            .field(ATTRIBUTES, DTypes.UTF8)
            .build();

    /// Files a query opened and files it skipped by name, for the demo's pruning story.
    record Pruning(int scanned, int skipped) {
    }

    /// One bucket of the request timeseries.
    record Bucket(long start, long requests, long errors, long latencySum, long latencyMax) {
    }

    /// Files below this are compaction candidates; a full 250k-row roll is about 4 MB.
    static final long SMALL_FILE_BYTES = 1L << 20;
    /// Most input bytes one merge takes, so a merged file stays near a full roll.
    static final long COMPACT_TARGET_BYTES = 4L << 20;
    /// Fewest small neighbors worth a merge: fewer rewrites the same rows too often for too little.
    static final int COMPACT_MIN_FILES = 4;

    private final Path dir;
    private final ReadWriteLock files;
    private final Lock flushing;
    private final Lock syncing;
    /// Appends written to the WAL, and how many of them an fsync covers; `synced` under `syncing`.
    private long written;
    private long synced;
    private final Manifest manifest;
    private List<LogEvent> buffer;
    private long walNumber;
    private FileChannel wal;

    private LogStore(Path dir, Manifest manifest, List<LogEvent> buffer) throws IOException {
        this.dir = dir;
        this.files = new ReentrantReadWriteLock();
        this.flushing = new ReentrantLock();
        this.syncing = new ReentrantLock();
        this.written = 0;
        this.synced = 0;
        this.manifest = manifest;
        this.buffer = buffer;
        this.walNumber = manifest.newFileNumber();
        this.wal = openWal(dir, walNumber);
    }

    /// Opens the store in `dir`, replaying the write-ahead log into the buffer: the events a
    /// crash, or a failed flush, caught before they were sealed.
    ///
    /// The WAL is RocksDB's: numbered segments `000007.log`, each event a logfmt line. Every
    /// [#append(List)] goes to the current segment and is fsynced before it returns; a
    /// [#flush()] switches to a new segment and deletes the older ones only once the
    /// [Manifest] records their rows as sealed. [Manifest#recover(Path)] has already deleted
    /// those a crash left behind, so every segment still here is replayed.
    static LogStore open(Path dir) throws IOException {
        Manifest manifest = Manifest.recover(dir);
        List<LogEvent> replayed = new ArrayList<>();
        for (Path segment : walSegments(dir)) {
            String text = Files.readString(segment);
            // a crash mid-write leaves a torn last line without its newline: never acknowledged
            // to the client, so dropped rather than parsed into a wrong event
            text.substring(0, text.lastIndexOf('\n') + 1).lines()
                    .forEach(line -> replayed.add(LogEvent.parse(line, 0)));
        }
        return new LogStore(dir, manifest, replayed);
    }

    /// Logs `events` to the WAL and buffers them; durable once this returns, and queryable at the
    /// next [#flush()].
    void append(List<LogEvent> events) throws IOException {
        StringBuilder lines = new StringBuilder();
        events.forEach(e -> lines.append(e.format()).append('\n'));
        ByteBuffer bytes = ByteBuffer.wrap(lines.toString().getBytes(StandardCharsets.UTF_8));
        long ticket;
        synchronized (this) {
            FileChannel channel = wal();
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            buffer.addAll(events);
            ticket = ++written;
        }
        sync(ticket);
    }

    /// The current segment, reopened when an interrupt closed it: `FileChannel` is interruptible,
    /// and one interrupted write or fsync would otherwise fail every append until a restart. The
    /// bytes written before stay in the file, and the next fsync, on any descriptor, covers them.
    private synchronized FileChannel wal() throws IOException {
        if (!wal.isOpen()) {
            wal = openWal(dir, walNumber);
        }
        return wal;
    }

    /// RocksDB's group commit: an fsync covers every write before it, so the appends that queue
    /// up behind one find their write already synced and skip their own. One fsync per append,
    /// under the append lock, capped ingest at about 500k events/s with the CPUs 60% idle.
    private void sync(long ticket) throws IOException {
        syncing.lock();
        try {
            if (synced >= ticket) {
                return;
            }
            FileChannel channel;
            long upTo;
            synchronized (this) {
                channel = wal;
                upTo = written;
            }
            try {
                channel.force(false);
            } catch (ClosedChannelException e) {
                synchronized (this) {
                    // Closed by an interrupt or close(), not a rotation: nothing fsynced these
                    // writes, so they must not be acknowledged.
                    if (channel == wal) {
                        throw e;
                    }
                }
                // a flush switched segments meanwhile, and it fsyncs the old one before closing it
            }
            synced = upTo;
        } finally {
            syncing.unlock();
        }
    }

    synchronized int buffered() {
        return buffer.size();
    }

    /// Seals the buffer into a new file; returns it, or `null` when the buffer was empty.
    Path flush() throws IOException {
        // One flush at a time: a later flush finishing first would delete the WAL segment of an
        // earlier one still sealing, and a crash then would lose those rows.
        flushing.lock();
        try {
            return flushOnce();
        } finally {
            flushing.unlock();
        }
    }

    private Path flushOnce() throws IOException {
        List<LogEvent> rows;
        long sealedBelow;
        synchronized (this) {
            if (buffer.isEmpty()) {
                return null;
            }
            // Every step that can fail comes before the buffer swap: a flush that throws here
            // leaves the rows buffered and the segment current, so no later flush seals past them.
            // appends still waiting to sync this segment rely on this fsync (see sync)
            wal().force(false);
            long number = manifest.newFileNumber();
            FileChannel next = openWal(dir, number);
            FileChannel old = wal;
            wal = next;
            walNumber = number;
            sealedBelow = number;
            rows = buffer;
            buffer = new ArrayList<>();
            try {
                old.close();
            } catch (IOException e) {
                // already fsynced and no longer written: a failed close loses nothing
            }
        }
        Path sealed;
        try {
            sealed = seal(rows, List.of(), sealedBelow);
        } catch (IOException | RuntimeException e) {
            // back to the buffer for the next flush; their WAL segments stay until it succeeds
            synchronized (this) {
                buffer.addAll(rows);
            }
            throw e;
        }
        // a crash before these deletes leaves them to open(): the manifest already says sealed
        for (Path segment : walSegments(dir)) {
            if (Manifest.number(segment) < sealedBelow) {
                Files.delete(segment);
            }
        }
        return sealed;
    }

    /// What the store holds on disk: sealed files, their rows and bytes, the WAL, and the events
    /// buffered in memory (also in the WAL, so not double-counted in `bytes`).
    record Stats(int files, long rows, long bytes, long walBytes, int buffered) {
    }

    /// Work over a snapshot of the sealed files, such as a SQL query.
    @FunctionalInterface
    interface FileQuery<T> {
        T run(List<Path> files) throws Exception;
    }

    /// Runs `query` over the live sealed files, oldest first, holding the read lock: compaction and
    /// TTL cannot delete one of them until it returns. Buffered events are not included, as with
    /// every other query.
    <T> T withFiles(FileQuery<T> query) throws Exception {
        files.readLock().lock();
        try {
            return query.run(manifest.live().stream().map(manifest::path).toList());
        } finally {
            files.readLock().unlock();
        }
    }

    /// Counts rows from each file's layout, without decoding a segment.
    Stats stats() throws IOException {
        files.readLock().lock();
        try {
            List<Manifest.FileMeta> all = manifest.live();
            long rows = 0;
            long bytes = 0;
            for (Manifest.FileMeta meta : all) {
                Path file = manifest.path(meta);
                bytes += Files.size(file);
                try (VortexReader reader = VortexReader.open(file); ScanIterator chunks = reader.scan(ScanOptions.all())) {
                    for (long n : chunks.chunkRowCounts()) {
                        rows += n;
                    }
                }
            }
            long walBytes = 0;
            for (Path segment : walSegments(dir)) {
                walBytes += Files.size(segment);
            }
            return new Stats(all.size(), rows, bytes, walBytes, buffered());
        } finally {
            files.readLock().unlock();
        }
    }

    /// Deletes every file whose newest event is older than `retention` before `now`: RocksDB's
    /// TTL, at file granularity, since the manifest keeps each file's time range.
    ///
    /// @return the deleted files
    List<Path> expire(Instant now, Duration retention) throws IOException {
        long cutoff = now.minus(retention).toEpochMilli();
        List<Path> expired = new ArrayList<>();
        files.writeLock().lock();
        try {
            List<Manifest.FileMeta> old = manifest.live().stream().filter(f -> f.maxTs() < cutoff).toList();
            if (old.isEmpty()) {
                return expired;
            }
            manifest.commit(List.of(), old, 0);
            for (Manifest.FileMeta meta : old) {
                Files.delete(manifest.path(meta));
                expired.add(manifest.path(meta));
            }
        } finally {
            files.writeLock().unlock();
        }
        return expired;
    }

    /// Closes the current WAL segment and the manifest.
    @Override
    public synchronized void close() throws IOException {
        // every write so far made durable; an append still in sync then fails, never returns unsynced
        wal().force(false);
        wal.close();
        manifest.close();
    }

    private static FileChannel openWal(Path dir, long number) throws IOException {
        FileChannel channel = FileChannel.open(Manifest.path(dir, number, ".log"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        // before any append to it is acknowledged
        Manifest.syncDirectory(dir);
        return channel;
    }

    private static List<Path> walSegments(Path dir) throws IOException {
        try (Stream<Path> listing = Files.list(dir)) {
            return listing.filter(p -> p.getFileName().toString().endsWith(".log"))
                    .sorted(Comparator.comparingLong(Manifest::number))
                    .toList();
        }
    }

    /// Merges each run of at least [#COMPACT_MIN_FILES] time-adjacent files under
    /// [#SMALL_FILE_BYTES] into one sorted file, up to [#COMPACT_TARGET_BYTES] a run, and deletes
    /// the inputs. The light-traffic case needs it: the timed roll seals whatever is buffered, so
    /// a quiet hour leaves hundreds of tiny files that every query must list and open.
    ///
    /// Runs only take neighbors in time, never skip over a big file: merging around one would
    /// give a file whose time range overlaps it, and the time-range skip would lose both.
    /// Not safe to run concurrently with itself; the service calls it from one thread.
    ///
    /// @return the merged files
    List<Path> compact() throws IOException {
        List<List<Manifest.FileMeta>> runs = new ArrayList<>();
        List<Manifest.FileMeta> run = new ArrayList<>();
        long runBytes = 0;
        for (Manifest.FileMeta file : manifest.live()) {
            long size = Files.size(manifest.path(file));
            if (size >= SMALL_FILE_BYTES || runBytes + size > COMPACT_TARGET_BYTES) {
                runs.add(run);
                run = new ArrayList<>();
                runBytes = 0;
            }
            if (size < SMALL_FILE_BYTES) {
                run.add(file);
                runBytes += size;
            }
        }
        runs.add(run);
        List<Path> merged = new ArrayList<>();
        for (List<Manifest.FileMeta> sources : runs) {
            if (sources.size() < COMPACT_MIN_FILES) {
                continue;
            }
            List<LogEvent> rows = new ArrayList<>();
            for (Manifest.FileMeta source : sources) {
                read(manifest.path(source), ScanOptions.all(), chunk -> toEvents(chunk, rows, Integer.MAX_VALUE));
            }
            merged.add(seal(rows, sources, 0));
        }
        return merged;
    }

    /// Sorts `rows` by `ts`, writes them to a new file and commits it in place of `replaced`,
    /// with the WAL below `sealedBelow` sealed (`0` for a compaction, which seals no WAL).
    private Path seal(List<LogEvent> rows, List<Manifest.FileMeta> replaced, long sealedBelow) throws IOException {
        rows.sort(Comparator.comparingLong(LogEvent::ts));
        int n = rows.size();
        long[] ts = new long[n];
        String[] service = new String[n];
        String[] level = new String[n];
        String[] traceId = new String[n];
        int[] status = new int[n];
        long[] latency = new long[n];
        String[] msg = new String[n];
        String[] attributes = new String[n];
        for (int i = 0; i < n; i++) {
            LogEvent e = rows.get(i);
            ts[i] = e.ts();
            service[i] = e.service();
            level[i] = e.level();
            traceId[i] = e.traceId();
            status[i] = e.status();
            latency[i] = e.latencyMs();
            msg[i] = e.msg();
            attributes[i] = e.attributes();
        }
        // Written under its final name, as RocksDB writes an SST: no query opens it before the
        // manifest lists it, and a crash before that leaves an orphan recover() deletes.
        Manifest.FileMeta meta = new Manifest.FileMeta(manifest.newFileNumber(), ts[0], ts[n - 1]);
        Path target = manifest.path(meta);
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            // columns compress in parallel: one seal at a time, but no longer one core per seal
            try (VortexWriter writer = VortexWriter.create(channel, SCHEMA,
                    WriteOptions.defaults().withExecutor(ForkJoinPool.commonPool()))) {
                writer.writeChunk(c -> c
                        .put(TS, ts).put(SERVICE, service).put(LEVEL, level).put(TRACE_ID, traceId)
                        .put(STATUS, status).put(LATENCY_MS, latency).put(MSG, msg).put(ATTRIBUTES, attributes));
            }
            // durable before the manifest says so, since the WAL it replaces is deleted next
            channel.force(true);
        }
        Manifest.syncDirectory(dir);
        // Under the write lock, a query sees either the inputs or the merged file, never both
        // (duplicate rows) nor neither (missing rows), and no reader still maps a deleted input.
        files.writeLock().lock();
        try {
            manifest.commit(List.of(meta), replaced, sealedBelow);
            for (Manifest.FileMeta old : replaced) {
                Files.delete(manifest.path(old));
            }
        } finally {
            files.writeLock().unlock();
        }
        return target;
    }

    /// Log lines in `[from, to]` matching the optional `level`/`service`, at most `limit` of them.
    Pruning search(long from, long to, String level, String service, int limit, List<LogEvent> out)
            throws IOException {
        ScanFilter filter = timeRange(from, to);
        if (level != null) {
            filter = filter.and(ScanFilter.eq(LEVEL, level));
        }
        if (service != null) {
            filter = filter.and(ScanFilter.eq(SERVICE, service));
        }
        ScanOptions options = ScanOptions.all().withFilter(filter);
        return scan(from, to, options, chunk -> toEvents(chunk, out, limit));
    }

    /// Appends the chunk's rows to `out` until it holds `limit`; returns whether it has room left.
    private static boolean toEvents(Chunk chunk, List<LogEvent> out, int limit) {
        LongArray ts = chunk.column(TS);
        VarBinArray svc = chunk.column(SERVICE);
        VarBinArray lvl = chunk.column(LEVEL);
        VarBinArray trace = chunk.column(TRACE_ID);
        IntArray status = chunk.column(STATUS);
        LongArray latency = chunk.column(LATENCY_MS);
        VarBinArray msg = chunk.column(MSG);
        VarBinArray attributes = chunk.column(ATTRIBUTES);
        for (long r = 0; r < chunk.rowCount() && out.size() < limit; r++) {
            out.add(new LogEvent(ts.getLong(r), svc.getString(r), lvl.getString(r), trace.getString(r),
                    status.getInt(r), latency.getLong(r), msg.getString(r), attributes.getString(r)));
        }
        return out.size() < limit;
    }

    /// Requests, 5xx errors and latency per `step`-millisecond bucket in `[from, to]`. Projects
    /// only the three columns it needs: the text columns, most of each file, are never read.
    Pruning metrics(long from, long to, long step, String service, Map<Long, Bucket> out) throws IOException {
        ScanFilter filter = timeRange(from, to);
        if (service != null) {
            filter = filter.and(ScanFilter.eq(SERVICE, service));
        }
        ScanOptions options = ScanOptions.columns(TS, STATUS, LATENCY_MS).withFilter(filter);
        BucketAccumulator buckets = new BucketAccumulator(step);
        Pruning pruning = scan(from, to, options, chunk -> {
            LongArray ts = chunk.column(TS);
            IntArray status = chunk.column(STATUS);
            LongArray latency = chunk.column(LATENCY_MS);
            for (long r = 0; r < chunk.rowCount(); r++) {
                buckets.add(ts.getLong(r), status.getInt(r), latency.getLong(r));
            }
            return true;
        });
        buckets.flush();
        out.putAll(buckets.done);
        return pruning;
    }

    /// Sums rows into buckets without allocating per row. Files hold rows sorted by `ts`, so
    /// consecutive rows share a bucket: totals accumulate in plain fields and reach the map only
    /// when the bucket changes. A `TreeMap.merge` with a new `Bucket` and a boxed key per row was
    /// 18% of the server's CPU under the read load.
    private static final class BucketAccumulator {
        private final long step;
        private final TreeMap<Long, Bucket> done;
        private long start;
        private long requests;
        private long errors;
        private long latencySum;
        private long latencyMax;

        BucketAccumulator(long step) {
            this.step = step;
            this.done = new TreeMap<>();
            this.start = Long.MIN_VALUE;
            this.requests = 0;
            this.errors = 0;
            this.latencySum = 0;
            this.latencyMax = 0;
        }

        void add(long ts, int status, long latency) {
            long bucket = ts - Math.floorMod(ts, step);
            if (bucket != start) {
                flush();
                start = bucket;
            }
            requests++;
            if (status >= 500) {
                errors++;
            }
            latencySum += latency;
            latencyMax = Math.max(latencyMax, latency);
        }

        /// Merges the open bucket into `done`; a bucket split across files merges back together.
        void flush() {
            if (requests == 0) {
                return;
            }
            done.merge(start, new Bucket(start, requests, errors, latencySum, latencyMax), (a, b) -> new Bucket(start,
                    a.requests() + b.requests(), a.errors() + b.errors(), a.latencySum() + b.latencySum(),
                    Math.max(a.latencyMax(), b.latencyMax())));
            requests = 0;
            errors = 0;
            latencySum = 0;
            latencyMax = 0;
        }
    }

    private static ScanFilter timeRange(long from, long to) {
        return ScanFilter.gte(TS, from).and(ScanFilter.lte(TS, to));
    }

    /// Visits the chunks of every file whose time range, as the manifest records it, overlaps
    /// `[from, to]`; `visitor` returns `false` to stop early.
    private Pruning scan(long from, long to, ScanOptions options, ChunkVisitor visitor) throws IOException {
        files.readLock().lock();
        try {
            List<Manifest.FileMeta> all = manifest.live();
            int scanned = 0;
            for (Manifest.FileMeta file : all) {
                if (file.maxTs() < from || file.minTs() > to) {
                    continue;
                }
                scanned++;
                if (!read(manifest.path(file), options, visitor)) {
                    break;
                }
            }
            return new Pruning(scanned, all.size() - scanned);
        } finally {
            files.readLock().unlock();
        }
    }

    /// Visits every chunk of `file`; returns `false` when `visitor` stopped early.
    private static boolean read(Path file, ScanOptions options, ChunkVisitor visitor) throws IOException {
        try (VortexReader reader = VortexReader.open(file); ScanIterator chunks = reader.scan(options)) {
            while (chunks.hasNext()) {
                try (Chunk chunk = chunks.next()) {
                    if (!visitor.visit(chunk)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    @FunctionalInterface
    private interface ChunkVisitor {
        boolean visit(Chunk chunk);
    }
}

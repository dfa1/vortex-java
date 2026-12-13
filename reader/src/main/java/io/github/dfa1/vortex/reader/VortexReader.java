package io.github.dfa1.vortex.reader;

import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.reader.compute.Compare;
import io.github.dfa1.vortex.core.io.IoBounds;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.jfr.FileMappingEvent;
import io.github.dfa1.vortex.core.jfr.FileOpenedEvent;
import io.github.dfa1.vortex.reader.layout.Layout;
import io.github.dfa1.vortex.reader.layout.LayoutRegistry;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/// Handle to an open Vortex file. Memory-maps the file via the FFM API;
/// all Array buffers returned during scan are slices of this `MemorySegment`.
///
/// Close this to release the memory-mapped region.
///
/// **Threads and lifetime.** A reader from [#open(Path)] maps the file into its own confined arena:
/// only the opening thread may scan it, and closing it unmaps the file. A reader from
/// [#open(Path, Arena)] maps it into the caller's arena instead: closing the reader leaves the
/// mapping until the caller closes that arena, and a shared arena lets any thread scan the reader.
/// Either way, a [ScanIterator] and its [Chunk]s stay on the thread that started the scan.
public final class VortexReader implements VortexHandle {


    private final Arena arena;
    private final MemorySegment fileSegment;
    private final long fileSize;
    private final int version;
    private final Footer footer;
    private final DType dtype;
    private final Layout layout;
    private final ReadRegistry registry;
    private final LayoutRegistry layoutRegistry;

    private VortexReader(
            Arena arena, MemorySegment fileSegment, long fileSize,
            int version, Footer footer, DType dtype, Layout layout,
            ReadRegistry registry, LayoutRegistry layoutRegistry) {
        this.arena = arena;
        this.fileSegment = fileSegment;
        this.fileSize = fileSize;
        this.version = version;
        this.footer = footer;
        this.dtype = dtype;
        this.layout = layout;
        this.registry = registry;
        this.layoutRegistry = layoutRegistry;
    }

    /// Open a Vortex file. Memory-maps the entire file; all subsequent reads
    /// are zero-copy slices. Call [#close()] when done.
    ///
    /// @param path the file to open
    /// @return a reader over the memory-mapped file
    /// @throws IOException if the file cannot be read or is not a valid Vortex file
    public static VortexReader open(Path path) throws IOException {
        return open(path, ReadRegistry.loadAll());
    }

    /// Opens a Vortex file with the given encoding registry and the default layouts.
    /// Memory-maps the entire file; all subsequent reads are zero-copy slices. Call [#close()]
    /// when done.
    ///
    /// @param path     the file to open
    /// @param registry decoders for the encodings in the file
    /// @return a reader over the memory-mapped file
    /// @throws IOException if the file cannot be read or is not a valid Vortex file
    public static VortexReader open(Path path, ReadRegistry registry) throws IOException {
        return open(path, registry, LayoutRegistry.defaults());
    }

    /// Opens a Vortex file with explicit encoding and layout registries. Memory-maps the entire
    /// file; all subsequent reads are zero-copy slices. Call [#close()] when done.
    ///
    /// @param path           the file to open
    /// @param registry       the encoding decode registry
    /// @param layoutRegistry the layout decode registry (custom layouts register here)
    /// @return an open handle to the file
    /// @throws IOException if the file cannot be opened or parsed
    public static VortexReader open(Path path, ReadRegistry registry, LayoutRegistry layoutRegistry)
            throws IOException {
        return map(path, registry, layoutRegistry, Arena.ofConfined());
    }

    /// Opens a Vortex file mapped into `arena`, which the caller owns: [#close()] leaves it open,
    /// and every view of the file a scan returns stays valid until the caller closes `arena`.
    /// With a shared arena, any thread may scan the reader and read those views. Together with
    /// [ScanOptions#withArena(Arena)] on the same arena, decoded buffers live as long too, so an
    /// engine can build its own vectors over the segments `Array#materialize` returns (#769).
    ///
    /// Closing a shared arena synchronizes with every thread: scope one to a unit of work and
    /// keep the reader open for it, rather than opening and closing per query. A file rejected as
    /// not valid Vortex is mapped before the check, and stays mapped until `arena` closes.
    /// [#close()] leaves the reader usable while `arena` is open; do not rely on it.
    ///
    /// @param path  the file to open
    /// @param arena the arena the file is mapped into
    /// @return a reader over the file mapped into `arena`
    /// @throws IOException if the file cannot be read or is not a valid Vortex file
    /// @throws IllegalStateException if `arena` is closed
    /// @throws WrongThreadException if `arena` is confined to another thread
    public static VortexReader open(Path path, Arena arena) throws IOException {
        return open(path, ReadRegistry.loadAll(), LayoutRegistry.defaults(), arena);
    }

    /// Opens a Vortex file mapped into `arena`, which the caller owns, with explicit encoding and
    /// layout registries; see [#open(Path, Arena)].
    ///
    /// @param path           the file to open
    /// @param registry       the encoding decode registry
    /// @param layoutRegistry the layout decode registry (custom layouts register here)
    /// @param arena          the arena the file is mapped into
    /// @return a reader over the file mapped into `arena`
    /// @throws IOException if the file cannot be read or is not a valid Vortex file
    public static VortexReader open(Path path, ReadRegistry registry, LayoutRegistry layoutRegistry, Arena arena)
            throws IOException {
        Objects.requireNonNull(arena, "arena");
        return map(path, registry, layoutRegistry, new BorrowedArena(arena));
    }

    // `arena` owns the mapping and is closed with the reader: a new confined one for open(path),
    // a BorrowedArena (whose close does nothing) for a caller's
    private static VortexReader map(Path path, ReadRegistry registry, LayoutRegistry layoutRegistry, Arena arena)
            throws IOException {
        var opened = new FileOpenedEvent();
        opened.begin();
        try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size < VortexFormat.TRAILER_SIZE) {
                throw new VortexException("file too small (" + size + " bytes)");
            }
            // The channel is no longer needed after map(): the Arena owns the mapping's
            // lifetime. try-with-resources closes the file descriptor while all Array
            // buffers remain valid zero-copy slices until arena.close() is called.
            var mapping = new FileMappingEvent();
            mapping.begin();
            var segment = channel.map(FileChannel.MapMode.READ_ONLY, 0, size, arena);
            if (mapping.shouldCommit()) {
                mapping.file = path.toString();
                mapping.size = size;
                mapping.commit();
            }
            var reader = parse(segment, size, arena, registry, layoutRegistry);
            if (opened.shouldCommit()) {
                opened.source = path.toString();
                opened.fileSize = size;
                opened.formatVersion = reader.version();
                opened.segmentCount = reader.footer().segmentSpecs().size();
                opened.commit();
            }
            return reader;
        } catch (Exception e) {
            arena.close();
            throw e;
        }
    }

    private static VortexReader parse(
            MemorySegment seg, long size, Arena arena, ReadRegistry registry, LayoutRegistry layoutRegistry) {
        long bodyBytes = size - VortexFormat.TRAILER_SIZE;
        var trailerSeg = IoBounds.slice(seg, bodyBytes, VortexFormat.TRAILER_SIZE);
        Trailer trailer = Trailer.parse(trailerSeg, bodyBytes);

        long postscriptOffset = bodyBytes - trailer.postscriptLen();
        var postscriptSeg = IoBounds.slice(seg, postscriptOffset, trailer.postscriptLen());

        PostscriptParser.ParsedFile parsed;
        try {
            parsed = PostscriptParser.parse(postscriptSeg, seg, size);
        } catch (VortexException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new VortexException("malformed postscript", e);
        }
        DType dtype = registry.resolveExtensions(parsed.dtype());

        return new VortexReader(
                arena, seg, size, trailer.version(),
                parsed.footer(), dtype, parsed.layout(),
                registry, layoutRegistry
        );
    }

    // Through Compare, the reader's one scalar order: unsigned columns compare unsigned (a U64 max
    // >= 2^63 is a negative Long) and strings in UTF-8 byte order, as the stats were written.
    private static Object minOf(Object a, Object b, DType column) {
        return Compare.values(a, b, column) <= 0 ? a : b;
    }

    private static Object maxOf(Object a, Object b, DType column) {
        return Compare.values(a, b, column) >= 0 ? a : b;
    }

    @Override
    public DType dtype() {
        return dtype;
    }

    @Override
    public Layout layout() {
        return layout;
    }

    @Override
    public Footer footer() {
        return footer;
    }

    @Override
    public int version() {
        return version;
    }

    @Override
    public long fileSize() {
        return fileSize;
    }

    @Override
    public ScanIterator scan(ScanOptions options) {
        return new ScanIterator(this, options);
    }

    @Override
    public ReadRegistry registry() {
        return registry;
    }

    @Override
    public LayoutRegistry layoutRegistry() {
        return layoutRegistry;
    }

    /// Returns the number of chunks in this file.
    ///
    /// Equal to the length of [ScanIterator#chunkRowCounts()] from a full scan, and the number
    /// of chunks a full streaming scan yields when no filter pruning or limit applies. Useful
    /// for random-access decode via [#decodeChunk(int, List)] without streaming the whole file.
    ///
    /// @return number of chunks in the file
    public int chunkCount() {
        try (ScanIterator iter = new ScanIterator(this, ScanOptions.all())) {
            return iter.chunkCount();
        }
    }

    /// Decodes exactly the chunk at `chunkIndex` for the named columns, in isolation from a
    /// full scan — the random-access counterpart to [#scan(ScanOptions)].
    ///
    /// The decoded [io.github.dfa1.vortex.reader.array.Array] views are byte-identical (same
    /// length, values, and null/validity) to the chunk a full streaming scan yields at the same
    /// index. They are zero-copy slices of either the file's memory-mapped region or the
    /// returned [Chunk]'s own confined [java.lang.foreign.Arena].
    ///
    /// Lifetime: the returned [Chunk] owns a fresh arena; its arrays remain valid until the
    /// chunk is closed (and while this reader stays open). To keep them past that, decode into an
    /// arena you own with [#decodeChunk(int, List, Arena)]. Decoding the same chunk twice yields
    /// two independent chunks — closing one does not affect the other. Always close the chunk
    /// via try-with-resources.
    ///
    /// An empty `columns` list decodes all columns (mirroring `ScanOptions` where empty means
    /// all). Filter pruning and `ScanOptions.limit()` do not apply.
    ///
    /// @param chunkIndex zero-based chunk index in `[0, chunkCount())`
    /// @param columns    column names to decode, or empty for all columns
    /// @return a self-contained [Chunk] holding the decoded columns for that chunk
    /// @throws VortexException if `chunkIndex` is out of bounds or a name in `columns` is not a
    ///         column of this file
    public Chunk decodeChunk(int chunkIndex, List<ColumnName> columns) {
        return decodeChunk(chunkIndex, chunkOptions(columns));
    }

    /// [#decodeChunk(int, List)] decoding into `arena`, which the caller owns: closing the chunk
    /// frees nothing, and its decoded buffers live until the caller closes `arena`, as with
    /// [ScanOptions#withArena(Arena)]. With a reader from [#open(Path, Arena)] on the same arena,
    /// every segment the chunk's arrays materialize stays valid until then (#769).
    ///
    /// @param chunkIndex zero-based chunk index in `[0, chunkCount())`
    /// @param columns    column names to decode, or empty for all columns
    /// @param arena      the arena decoded buffers are allocated in
    /// @return a [Chunk] holding the decoded columns for that chunk
    /// @throws VortexException if `chunkIndex` is out of bounds or a name in `columns` is not a
    ///         column of this file
    public Chunk decodeChunk(int chunkIndex, List<ColumnName> columns, Arena arena) {
        return decodeChunk(chunkIndex, chunkOptions(columns).withArena(arena));
    }

    private ScanOptions chunkOptions(List<ColumnName> columns) {
        List<ColumnName> requested = List.copyOf(columns);
        validateColumns(requested);
        if (requested.isEmpty()) {
            return ScanOptions.all();
        }
        return ScanOptions.columns(requested.toArray(new ColumnName[0]));
    }

    private Chunk decodeChunk(int chunkIndex, ScanOptions options) {
        try (ScanIterator iter = new ScanIterator(this, options)) {
            return iter.decodeChunkAt(chunkIndex);
        }
    }

    private void validateColumns(List<ColumnName> columns) {
        if (columns.isEmpty() || !(dtype instanceof DType.Struct struct)) {
            return;
        }
        List<ColumnName> known = struct.fieldNames();
        for (ColumnName name : columns) {
            if (!known.contains(name)) {
                throw new VortexException("decodeChunk: unknown column: " + name);
            }
        }
    }

    /// Aggregated per-column statistics (global min/max, null and NaN counts across all chunks).
    /// Returns an empty map if the root layout is not a struct.
    /// Columns with no embedded stats return [ArrayStats#empty()].
    ///
    /// Min/max are the exact extremes or `null`: a column whose stats only bound its values (an
    /// inexact `min`/`max`) reports no min/max rather than a bound.
    ///
    /// Folds the column's per-zone statistics ([ScanIterator#columnZoneStats(ColumnName)]), which for a
    /// global-dictionary column is the only place its values' min/max live — the flat nodes under
    /// the zone map hold dictionary codes, whose own min/max describe the codes, not the values.
    ///
    /// @return the statistics of each top-level column, keyed by column name
    public Map<ColumnName, ArrayStats> columnStats() {
        if (!layout.isStruct() || !(dtype instanceof DType.Struct schema)) {
            return Map.of();
        }
        Map<ColumnName, ArrayStats> result = new LinkedHashMap<>();
        try (ScanIterator iter = new ScanIterator(this, ScanOptions.all())) {
            for (ColumnName name : schema.fieldNames()) {
                DType column = schema.fieldTypes().get(schema.fieldNames().indexOf(name));
                ArrayStats stats = aggregateStats(iter.columnZoneStats(name), column);
                if (!stats.minExact() || !stats.maxExact()) {
                    // A zone map may hold only bounds (a string's bounded_max/bounded_min, or a
                    // legacy truncated min/max): take the extreme from the chunks' own array stats
                    // instead, and report none when those are not exact either.
                    ArrayStats chunks = aggregateStats(iter.chunkStats(name), column);
                    Object min = stats.minExact() ? stats.min() : chunks.minExact() ? chunks.min() : null;
                    Object max = stats.maxExact() ? stats.max() : chunks.maxExact() ? chunks.max() : null;
                    // aggregateStats folds only min/max/null and NaN counts, the rest is always null.
                    stats = new ArrayStats(min, min != null, max, max != null, null, null, null, null,
                            stats.nullCount(), null, stats.nanCount());
                }
                result.put(name, stats);
            }
        }
        return Map.copyOf(result);
    }

    /// The sum of a per-zone count (nulls, or the `NaN`s a float's min/max skip), meaningful only
    /// when every zone carries it: one missing makes the total unknown (`null`), never partial.
    private static Long total(List<ArrayStats> zones, java.util.function.Function<ArrayStats, Long> count) {
        long total = 0L;
        for (ArrayStats s : zones) {
            Long c = count.apply(s);
            if (c == null) {
                return null;
            }
            total += c;
        }
        return zones.isEmpty() ? null : total;
    }

    private ArrayStats aggregateStats(List<ArrayStats> zones, DType column) {
        Object globalMin = null;
        Object globalMax = null;
        // The fold is exact only when every bound it took is: one inexact zone may hide its true
        // extreme past the others'.
        boolean minExact = true;
        boolean maxExact = true;
        for (ArrayStats s : zones) {
            if (s.min() != null) {
                globalMin = globalMin == null ? s.min() : minOf(globalMin, s.min(), column);
                minExact &= s.minExact();
            }
            if (s.max() != null) {
                globalMax = globalMax == null ? s.max() : maxOf(globalMax, s.max(), column);
                maxExact &= s.maxExact();
            }
        }
        Long nullCount = total(zones, ArrayStats::nullCount);
        Long nanCount = total(zones, ArrayStats::nanCount);
        if (globalMin == null && globalMax == null && nullCount == null) {
            return ArrayStats.empty();
        }
        // Sum is left null at the file level: it lives in the per-zone stats table, surfaced by
        // ScanIterator.columnZoneStats rather than folded here.
        return new ArrayStats(globalMin, globalMin != null && minExact, globalMax, globalMax != null && maxExact,
                null, null, null, null, nullCount, null, nanCount);
    }

    @Override
    public io.github.dfa1.vortex.reader.array.Array decodeSegment(
            io.github.dfa1.vortex.reader.SegmentSpec spec,
            DType dtype, long rowCount,
            java.lang.foreign.SegmentAllocator arena) {
        MemorySegment seg = IoBounds.slice(fileSegment, spec.offset(), spec.length()).asReadOnly();
        return new SerializedArrayDecoder(registry)
                .decode(seg, footer.arraySpecs(), dtype, rowCount, arena);
    }

    /// Zero-copy read-only slice of the memory-mapped file covering the given spec.
    @Override
    public MemorySegment rawSegment(SegmentSpec spec) {
        return IoBounds.slice(fileSegment, spec.offset(), spec.length()).asReadOnly();
    }

    @Override
    public void close() {
        arena.close();
    }
}

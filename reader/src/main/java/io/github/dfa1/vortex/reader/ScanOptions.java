package io.github.dfa1.vortex.reader;

import io.github.dfa1.vortex.core.model.ColumnName;

import java.lang.foreign.Arena;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/// Options controlling a file scan: an immutable configuration built from [#all()] or
/// [#columns(ColumnName...)] and adjusted with the `withXxx` methods, each returning a copy.
///
/// Empty `columns` = read all columns. No filter = no zone-map pruning; no limit = every row. The
/// filter and the limit are optional, as in Rust's `ScanBuilder`.
///
/// Projection names are validated [ColumnName]s, so a control-character name fails at the
/// call site rather than silently matching nothing.
///
/// A plain class rather than a record, like `WriteOptions`: it is configuration, not a value.
public final class ScanOptions {

    private final List<ColumnName> columns;
    private final ScanFilter filter;
    private final ScanLimit limit;
    private final Arena arena;

    private ScanOptions(List<ColumnName> columns, ScanFilter filter, ScanLimit limit, Arena arena) {
        this.columns = List.copyOf(columns);
        this.filter = filter;
        this.limit = limit;
        this.arena = arena;
    }

    /// The projected column names.
    ///
    /// @return the projected columns; empty means all columns
    public List<ColumnName> columns() {
        return columns;
    }

    /// The zone-map pruning filter.
    ///
    /// @return the filter, or empty for none
    public Optional<ScanFilter> filter() {
        return Optional.ofNullable(filter);
    }

    /// The most rows the scan returns.
    ///
    /// @return the limit, or empty for every row
    public Optional<ScanLimit> limit() {
        return Optional.ofNullable(limit);
    }

    /// The caller's arena that decoded buffers go into; see [#withArena(Arena)].
    ///
    /// @return the arena, or empty when each chunk owns its own
    public Optional<Arena> arena() {
        return Optional.ofNullable(arena);
    }

    /// Scans every column with no filter or limit.
    ///
    /// @return options selecting all columns
    public static ScanOptions all() {
        return new ScanOptions(List.of(), null, null, null);
    }

    /// Projects the named columns.
    ///
    /// @param names column names to project
    /// @return options projecting `names`
    public static ScanOptions columns(ColumnName... names) {
        return new ScanOptions(List.of(names), null, null, null);
    }

    /// Returns a copy projecting the named columns.
    ///
    /// @param names column names to project
    /// @return a copy with `names` projected
    public ScanOptions withColumns(ColumnName... names) {
        return new ScanOptions(List.of(names), filter, limit, arena);
    }

    /// Returns a copy with the given row limit.
    ///
    /// @param limit the most rows to return
    /// @return a copy with the given limit
    public ScanOptions withLimit(ScanLimit limit) {
        return new ScanOptions(columns, filter, Objects.requireNonNull(limit, "limit"), arena);
    }

    /// Returns a copy with the given zone-map filter.
    ///
    /// @param filter the filter
    /// @return a copy with the given filter
    public ScanOptions withFilter(ScanFilter filter) {
        return new ScanOptions(columns, Objects.requireNonNull(filter, "filter"), limit, arena);
    }

    /// Returns a copy that decodes into `arena`, which the caller owns, instead of a new confined
    /// arena per [Chunk]: closing a chunk no longer frees its buffers, they live until the caller
    /// closes `arena`. With a reader from [VortexReader#open(java.nio.file.Path, Arena)] on the same
    /// arena, every segment a returned array materializes, a view of the file or a decoded buffer,
    /// stays valid until `arena` closes, and from any thread when it is shared.
    ///
    /// Nothing is released per chunk, so scope `arena` to a unit of work (a split, a page), not to a
    /// long-lived reader. A filtered scan holds more than it returns: every candidate chunk's
    /// decoded columns stay, a chunk with no match included, and the matching rows are copied on
    /// top. The [ScanIterator] and its chunks still belong to the scanning thread; only the memory
    /// is the caller's.
    ///
    /// @param arena the arena decoded buffers are allocated in
    /// @return a copy decoding into `arena`
    public ScanOptions withArena(Arena arena) {
        return new ScanOptions(columns, filter, limit, Objects.requireNonNull(arena, "arena"));
    }

    /// Reports whether the scan reads a subset of the columns.
    ///
    /// @return `true` if a column projection is set
    public boolean hasProjection() {
        return !columns.isEmpty();
    }
}

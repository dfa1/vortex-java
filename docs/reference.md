# Reference

API surface, CLI commands, and operator tables. Look here for "what exists and what it accepts."
For task-oriented usage see [how-to.md](how-to.md); for design rationale see [explanation.md](explanation.md).

- [Core types](#core-types)
- [Reader API](#reader-api)
- [Writer API](#writer-api)
- [Scan API](#scan-api)
- [Encoding registry](#encoding-registry)
- [JFR events](#jfr-events)
- [FSST (`io.github.dfa1.vortex.fsst`)](#fsst-iogithubdfa1vortexfsst)
- [Parquet / CSV import and Parquet export](#parquet--csv-import-and-parquet-export)
- [JDBC import](#jdbc-import)
- [Arrow export](#arrow-export)
- [Calcite SQL adapter](#calcite-sql-adapter)
- [CLI](#cli)
- [Encoding compatibility](compatibility.md)

---

## Core types

### `PType` (`io.github.dfa1.vortex.core.model.PType`)

Physical primitive type — wire-level numeric kind for a column.

| Constant                  | Bytes         | Notes                                    |
|---------------------------|---------------|------------------------------------------|
| `U8`, `U16`, `U32`, `U64` | 1 / 2 / 4 / 8 | Unsigned integers                        |
| `I8`, `I16`, `I32`, `I64` | 1 / 2 / 4 / 8 | Signed integers                          |
| `F16`                     | 2             | IEEE 754 half — decoded via `Float#float16ToFloat` |
| `F32`, `F64`              | 4 / 8         | IEEE 754 single / double                 |

Methods: `byteSize()`, `isFloating()`, `isInteger()`, `isSigned()`.

### `DType` (`io.github.dfa1.vortex.core.model.DType`)

Sealed logical type. All variants take a trailing `boolean nullable`.

Each `DType` variant is a record. Prefer the canonical constants / factories for
new code — the record constructors stay available for pattern matching and tests.

| Record                | Constant / factory                                     | Record constructor                                          |
|-----------------------|--------------------------------------------------------|-------------------------------------------------------------|
| `DType.Null`          | `DTypes.NULL`                                           | `new DType.Null(nullable)`                                  |
| `DType.Bool`          | `DTypes.BOOL`                                           | `new DType.Bool(nullable)`                                  |
| `DType.Primitive`     | `DTypes.I8` … `DTypes.I64`, `DTypes.U8` … `DTypes.U64`, `DTypes.F16`, `DTypes.F32`, `DTypes.F64` (constants) | `DTypes.I64.asNullable()` / `new DType.Primitive(PType, nullable)` |
| `DType.Decimal`       | `DType.decimal(precision, scale)`                      | `new DType.Decimal(precision, scale, nullable)`             |
| `DType.Utf8`          | `DTypes.UTF8`                                           | `new DType.Utf8(nullable)`                                  |
| `DType.Binary`        | `DTypes.BINARY`                                         | `new DType.Binary(nullable)`                                |
| `DType.Variant`       | `DTypes.VARIANT`                                        | `new DType.Variant(nullable)`                               |
| `DType.Struct`        | `DType.structBuilder().field(name, type)…build()`      | `new DType.Struct(fieldNames, fieldTypes, nullable)`        |
| `DType.List`          | —                                                      | `new DType.List(elementType, nullable)`                     |
| `DType.FixedSizeList` | —                                                      | `new DType.FixedSizeList(elementType, fixedSize, nullable)` |
| `DType.Map`           | —                                                      | `new DType.Map(keyType, valueType, keysSorted, nullable)`   |
| `DType.Extension`     | —                                                      | `new DType.Extension(id, storageDType, metadata, nullable)`; `metadata` is an `ExtensionMetadata` record (`TimeUnitMetadata`, `TimestampMetadata`, a third-party record, or `OpaqueMetadata.EMPTY` for none) |
| `DType.Union`         | — (read only: no union is written)                     | `new DType.Union(names, variantTypes, typeIds, nullable)`; `variantIndex(typeId)` |

Helpers: `nullable()` (boolean accessor on every record), `asNullable()` (fluent
shortcut returning a nullable copy), `withNullable(boolean)`, `DType.Struct.field(name)`,
`DType.Map.entriesDtype()` (the non-nullable `{key, value}` struct backing a map). A map's
`keyType` must be non-nullable — `new DType.Map(...)` throws `VortexException` otherwise.

---

### Identity types (`io.github.dfa1.vortex.core.model`)

| Type | Shape | Notes |
|------|-------|-------|
| `EncodingId` | `sealed interface` — `WellKnown` enum + `Custom` record | Array-encoding identity; total `parse(String)` over non-blank ids; constants re-exported (`EncodingId.VORTEX_PRIMITIVE`, …) |
| `ExtensionId` | `sealed interface` — `WellKnown` enum + `Custom` record | Extension-type identity (`vortex.date`/`time`/`timestamp`/`uuid` well-known); same `parse(String)` and `Custom` policy as `EncodingId`. `WellKnown#validate(DType.Extension)` applies Rust's metadata and storage checks for the four spec types. `DType.Extension` carries the typed id; the file parser rejects ids `parse` would refuse |
| `LayoutId` | `sealed interface` — `WellKnown` enum + `Custom` record | Layout identity (separate namespace from encodings; `vortex.flat` is layout-only); both zoned aliases `vortex.zoned`/`vortex.stats` |
| `ColumnName` | `record ColumnName(String value)` | Validated column name: non-blank, no control characters. `ColumnName.violation(String)` is the policy chokepoint shared by builder, writer, and file parser |
| `MemorySize` | `record MemorySize(long bytes)` | In `io.github.dfa1.vortex.core.io`. Validated non-negative byte count; `ofKiB`/`ofMiB`/`ofGiB` factories, `toGiB()` for display. Rejects negative values (`IllegalArgumentException`) — a programmer-error guard, not a `VortexException`-worthy untrusted-input check |
| `EditionFamily` | `enum` — `CORE`, `PREVIEW`, `ZSTD` | Closed (unlike `EncodingId`/`LayoutId`): an edition family is a cross-implementation compatibility promise, so a custom family carries no real guarantee — see [Editions](#editions) |
| `EditionId` | `record EditionId(EditionFamily family, YearMonth cutMonth, int version)` | e.g. `core2025.05.0`; `isAtOrBefore` orders editions within a family only |
| `Edition` | `record Edition(EditionId id, Set<EncodingId> added)` | Only `Editions`'s catalog constants should be constructed (API contract, not compiler-enforced — see ADR 0023) |

## Reader API

### `VortexHandle` (`io.github.dfa1.vortex.reader.VortexHandle`)

Interface common to both handle implementations below — everything scan-shaped
(`dtype()`, `layout()`, `scan(ScanOptions)`, `rawSegment(SegmentSpec)`, …) is declared here so code
that only reads (e.g. `ParquetExporter.exportParquet(VortexHandle, Path)`) doesn't care whether the
source is a local file or a remote URL. Implements `Closeable`. `prefetch(Collection<SegmentSpec>)` is
a read-ahead hint for the segments about to be read: a no-op on `VortexReader`, concurrent merged range
requests on `VortexHttpReader`. Call it from the thread that opened the handle. `segmentTail(SegmentSpec)`
reads only the end of a segment (its array node, which is all the inspector needs); over HTTP that is one
small range request, with `prefetchTails(Collection<SegmentSpec>)` as its read-ahead hint.

| Implementation    | Backing storage                              |
|--------------------|-----------------------------------------------|
| `VortexReader`     | Memory-mapped local file                       |
| `VortexHttpReader` | Remote file read via HTTP Range requests       |

### `VortexReader` (`io.github.dfa1.vortex.reader.VortexReader`)

Memory-mapped handle to a Vortex file. Implements `AutoCloseable`. Closing releases the mmap region;
all `Array` buffers obtained during scans become invalid. A reader from `open(Path, Arena)` maps the
file into the caller's arena instead: closing the reader leaves it mapped until the caller closes the
arena, and a shared arena lets any thread scan the reader (see the memory model in `explanation.md`).

| Method                                | Returns                   | Notes                                         |
|---------------------------------------|---------------------------|-----------------------------------------------|
| `static open(Path)`                   | `VortexReader`            | Uses `ReadRegistry.loadAll()`                 |
| `static open(Path, ReadRegistry)`     | `VortexReader`            | Custom registry (e.g. `allowUnknown()`)       |
| `static open(Path, ReadRegistry, LayoutRegistry)` | `VortexReader` | Custom layout decoders too                    |
| `static open(Path, Arena)`            | `VortexReader`            | Mapped into the caller's arena; `close()` leaves it open |
| `static open(Path, ReadRegistry, LayoutRegistry, Arena)` | `VortexReader` | Same, with custom registries |
| `dtype()`                             | `DType`                   | Schema (typically `DType.Struct`)             |
| `layout()`                            | `Layout`                  | Layout tree (Struct → Zoned → Chunked → Flat) |
| `footer()`                            | `Footer`                  | Segment specs, encoding specs                 |
| `version()`                           | `int`                     | File format version                           |
| `fileSize()`                          | `long`                    | File size in bytes                            |
| `scan(ScanOptions)`                   | `ScanIterator`            | Open a scan                                   |
| `columnStats()`                       | `Map<ColumnName, ArrayStats>` | Exact min/max per column (`null` when only a bound is known) |
| `slice(offset, length)`               | `MemorySegment`           | Zero-copy slice of mmap region                |
| `close()`                             | —                         | Releases mmap                                 |

### `VortexHttpReader` (`io.github.dfa1.vortex.reader.VortexHttpReader`)

Handle to a remote Vortex file read via HTTP Range requests — no full-file download. Implements
`VortexHandle`. On open, fetches the last 65 KB (`TAIL_SIZE`) in one request to locate the trailer,
postscript, and metadata blobs, parsing `Content-Range` for the file size instead of a separate
`HEAD` round trip; each subsequent `rawSegment(SegmentSpec)` call during a scan fires one targeted
Range request. `Chunk.prefetch(columns)` (or `VortexHandle.prefetch(specs)`) starts those requests
together, at most 8 in flight, merging segments up to 1 MiB apart (at most 16 MiB per request, as Rust's
object-storage `CoalesceConfig`), so a screenful of columns costs about one round trip instead of one each.
A call queues at most 64 MiB on the heap; segments past that are read on demand. A no-op on a
memory-mapped file or after `close()`. Every segment read is kept for the life of the handle (no eviction or
TTL: the file is immutable, and the bytes stay in the `Arena` anyway), so reading it again costs no
request. All fetched bytes share a single confined `Arena`, released on
`close()`.

| Method                                                                     | Notes                                                    |
|------------------------------------------------------------------------------|-----------------------------------------------------------|
| `static open(URI)`                                                        | Uses `ReadRegistry.loadAll()`, a shared default `HttpClient` |
| `static open(URI, ReadRegistry)`                                          | Custom decode registry                                    |
| `static open(URI, ReadRegistry, HttpClient)`                              | Caller-supplied `HttpClient` (proxy, custom TLS, per-request timeout) |
| `static open(URI, ReadRegistry, LayoutRegistry, HttpClient)`              | Custom decode registry, layout registry, and `HttpClient`  |
| `close()`                                                                  | Releases the confined `Arena` backing all fetched buffers  |

The default `HttpClient` is a single JDK client shared across every `VortexHttpReader` instance
(never closed — its lifetime tracks the JVM); supply your own via the three-or-four-argument
`open` overloads to configure proxying, TLS, or timeouts per call site.

---

## Writer API

### `VortexWriter` (`io.github.dfa1.vortex.writer.VortexWriter`)

Writes a Vortex file. Implements `Closeable`. The file is complete and readable as soon as `finish()` or `close()` returns.

| Method                                                                           | Notes                                                                                                            |
|----------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------|
| `static create(WritableByteChannel, DType.Struct, WriteOptions)`                 | Default codec set                                                                                                |
| `static create(WritableByteChannel, DType.Struct, WriteOptions, List<EncodingEncoder>)` | Custom encoder list; disables the global dict (would otherwise silently reach outside the given list). The list is also the whole cascade candidate set; as in Rust, a primitive no candidate accepts falls back to canonical `vortex.primitive` |
| `static create(WritableByteChannel, DType.Struct, WriteOptions, WriteRegistry)`  | Custom [`WriteRegistry`](#writeregistry-iogithubdfa1vortexwriterwriteregistry) — encoders and extension encoders together |
| `writeChunk(Consumer<Chunk>)`                                                    | One batch of rows; typed builder validates column names + array types at each `.put`; missing columns throw `IllegalStateException` when the lambda returns. Preferred when columns are known at compile time. |
| `writeChunk(Map<ColumnName, Object>)`                                                | One batch of rows by map. Validates that every schema column is present and that all columns share the same row count. Use when the column set is built dynamically (Parquet/JDBC importers, generic exporters). |
| `finish()`                                                                       | Finalizes the file (footer, postscript, trailer) and returns a `WriteSummary`: `fileSize()`, `rowCount()` and per column (schema order) its `compressedSize()` and `stats()` — the footer's file statistics (min, max, null and NaN counts and uncompressed size, accumulated over the batches, as vortex-jni's `VortexWriter.finish()` reports them; a UTF-8 or binary min/max is a 64-byte bound, never exact; a `vortex.uuid` min/max is a `java.util.UUID` and a fixed-size list of non-null `u8` a `byte[]`, both in unsigned byte order). Later calls return the same summary; `writeChunk` afterwards throws `IllegalStateException` |
| `close()`                                                                        | `finish()` unless it already ran                                                                                 |

Batches are not chunks: as Rust's writer does, each column is repartitioned into chunks of whole
8192-row blocks reaching 1 MB of uncompressed data (e.g. 131 072 rows of I64, 524 288 of U16 dict
codes), the rest becoming the last chunk. Blocks count from the column's first row, whatever the
batches, and are measured as Rust measures them: a string of at most 12 bytes costs only its 16-byte
view, a list 16 bytes a row plus the elements its valid rows use, and a block without nulls no
validity. A fixed-size list wider than 128 bytes a row takes blocks of `ceil(1 MiB / width)` rows,
each its own chunk. Variant columns, and writes without zone maps, keep one chunk per batch.

A column whose rows all hold one value, null included, is one flat `vortex.constant` with no
chunks, zone map or dictionary, as Rust 0.95's `ConstantStrategy` writes it. The writer holds a
column's batches while they stay constant (only the first batch and a row count), and the first
batch with another value sends the held rows, then itself, through the repartition above. This
applies to primitive, boolean, decimal, string and binary columns and the extensions over them,
under `vortex.zoned`, with the default encoders and no `ColumnEncoding` override. Nested columns
always go through the normal pipeline.

### `Chunk` (`io.github.dfa1.vortex.writer.Chunk`)

Builder handed to the `writeChunk(Consumer<Chunk>)` lambda. Validates each `.put`
at the call site.

| Method                          | Notes                                                              |
|---------------------------------|--------------------------------------------------------------------|
| `put(ColumnName column, Object data)` | Adds one column; returns `this` for chaining                   |

Accepted array types per column `DType`:

| `DType`                       | Non-nullable array | Nullable array     |
|-------------------------------|--------------------|--------------------|
| `Primitive(I8/U8)`            | `byte[]`           | `Byte[]`           |
| `Primitive(I16/U16)`          | `short[]`          | `Short[]`          |
| `Primitive(I32/U32)`          | `int[]`            | `Integer[]`        |
| `Primitive(I64/U64)`          | `long[]`           | `Long[]`           |
| `Primitive(F32)`              | `float[]`          | `Float[]`          |
| `Primitive(F64)`              | `double[]`         | `Double[]`         |
| `Utf8`                        | `String[]` or UTF-8 `byte[][]` | either (nulls allowed) |
| `Bool`                        | `boolean[]`        | `Boolean[]`        |
| `Decimal(precision, scale)`   | `BigDecimal[]`     | `BigDecimal[]` (nulls allowed) |

A `Utf8` column given as UTF-8 `byte[][]` skips encoding each string and writes the same file as the
`String[]` would; each row must be well-formed UTF-8 (as Rust requires), or `IllegalArgumentException`.

Decimal values are rescaled to the column scale exactly: a value with more fractional digits than
the scale, or more digits than the precision, is rejected with `IllegalArgumentException` rather
than rounded. Every precision Rust supports (1–76, i8 … i256 storage) and negative scales work.

### `WriteOptions` (`io.github.dfa1.vortex.writer.WriteOptions`)

A plain final class: start from a factory below and adjust with the `withXxx` methods, each returning a copy.

| Factory                         | Defaults                                                                                          |
|---------------------------------|---------------------------------------------------------------------------------------------------|
| `WriteOptions.defaults()`       | `enableZoneMaps=true`, `allowedCascading=3` (Rust's `MAX_CASCADE`), `globalDict=true`, `compact=false`, `globalDictMaxRetainedBytes=MemorySize.ofGiB(2)`, `editions={CORE: Editions.CORE_2026_08_3}` |
| `WriteOptions.cascading(depth)` | Same defaults, `allowedCascading=depth`; `0` disables cascading (each column takes the first accepting encoder) |

| Method | Notes |
|--------|-------|
| `withZoneMaps(boolean)` | Toggle zone-map statistics. By default Rust's `vortex.zoned`: one zone per 8192 rows regardless of `writeChunk` batches, with max/min (strings: 64-byte bounds), `nan_count` for floats and `null_count`, no sum. An edition before `core2026.08.0` gets the legacy `vortex.stats` table over the same zones, as Rust 0.96 writes it: max, min (with `_is_truncated` flags), null count, NaN count for floats, no sum |
| `withGlobalDict(boolean)` | Toggle the shared cross-chunk dictionary |
| `withCompact(boolean)` | Rust's compact preset (`with_compact`): Zstandard for strings and binary and Pco for integers and floats compete in the cascade. Requires `allowedCascading > 0`; `compact()` reads it back |
| `withGlobalDictMaxRetainedBytes(long)` | Aggregate heap budget for buffered global-dict candidate columns |
| `withExecutor(Executor)` | Compress segments on `executor` (e.g. the common `ForkJoinPool`); default is the calling thread. Output is byte-identical to a sequential write. The writer owns arrays passed to `writeChunk` until `finish()` or `close()` — do not modify them |
| `withEdition(Edition)` | Enable an [edition](#editions) for its family, replacing any edition already enabled for that family |
| `withoutEditions()` | Turn the edition guard off, as Rust's `disable_editions()`: every encoding may be emitted, including those in no edition (`vortex.patched`). Files may not be readable by other Vortex versions |
| `withColumnEncoding(ColumnName, ColumnEncoding)` | Choose one column's encodings from `ColumnEncoding.candidates(EncodingId...)` only — the whole candidate set, children included, with canonical encodings as the fallback (Rust's `with_field_writer` over a restricted scheme set). The edition guard still applies and the column skips the global dict. An unknown column, or an encoding the writer cannot emit, fails `VortexWriter.create` |

---

## Scan API

### `ScanOptions` (`io.github.dfa1.vortex.reader.ScanOptions`)

A plain final class: start from a factory and adjust with the `withXxx` methods, each returning a
copy. Empty `columns` = read all. The row range, the selection, the filter and the limit are optional
and apply in that order, as in Rust's `ScanBuilder`.

| Factory / builder / accessor                | Effect                                      |
|---------------------------------------------|---------------------------------------------|
| `ScanOptions.all()`                         | All columns, no filter, no limit            |
| `ScanOptions.columns(ColumnName... names)`  | Project columns                             |
| `.withColumns(ColumnName... names)`         | Project columns (builder)                   |
| `.withFilter(ScanFilter)`                   | Return only matching rows                   |
| `.withLimit(ScanLimit)`                     | Cap rows: `ScanLimit.of(n)`, `n >= 0`       |
| `.withRowRange(ScanRowRange)`               | Read rows `[begin, end)` by file position: `ScanRowRange.of(begin, end)`; `end <= begin` is empty, rows past the file read nothing; chunks outside it are not decoded |
| `.withArena(Arena)`                         | Decode into the caller's arena; `chunk.close()` no longer frees buffers |
| `.withSelection(ScanSelection)`             | Read only `ScanSelection.include(rows...)` or every row but `ScanSelection.exclude(rows...)`, by file position; rows strictly ascending, those past the file select nothing; an include skips the chunks outside `[first, last + 1)` and any chunk it keeps no row of. Indices only, no roaring bitmap |
| `.filter()` / `.limit()` / `.rowRange()` / `.selection()` / `.arena()` | `Optional<ScanFilter>` / `Optional<ScanLimit>` / `Optional<ScanRowRange>` / `Optional<ScanSelection>` / `Optional<Arena>` |
| `.hasProjection()`                          | Whether a column projection is set          |

### `ScanFilter` (`io.github.dfa1.vortex.reader.ScanFilter`)

Sealed predicate tree used for zone-map pruning (per-chunk min/max) and row selection. Two
variants: `ScanFilter.Column(ColumnName, Predicate)` binds one column to a value-test
`Predicate` (`io.github.dfa1.vortex.reader.compute.Predicate` — the same vocabulary the
compute kernels evaluate); `ScanFilter.And(List<ScanFilter>)` conjoins several. Chunks that
cannot match are skipped entirely; in the rest every row is tested, so a scan returns only the
matching rows, and a limit counts them, as Rust's scan does. A chunk with no matching row is not
returned. The filter's columns are decoded even when they are not projected.

An integer column takes an integer operand of any width (`Long`, `Integer`, `Short`, `Byte`). A
`Double`, `Float` or `BigDecimal` operand on an integer column fails the scan with
`VortexException`, as vortex-jni refuses it ("Comparison requires equal dtypes ignoring nullability, got i64 and f64").
A `vortex.uuid` column takes a `java.util.UUID` operand and a fixed-size list of non-null `u8` a
`byte[]`; both order by their bytes unsigned, as Rust does, not by `UUID.compareTo`'s signed halves.

| Static factory              | Builds                            |
|------------------------------|------------------------------------|
| `ScanFilter.eq(col, val)`    | `Column` bound to `Predicate.Eq`   |
| `ScanFilter.neq(col, val)`   | `Column` bound to `Predicate.Neq`  |
| `ScanFilter.gt(col, val)`    | `Column` bound to `Predicate.Gt`   |
| `ScanFilter.gte(col, val)`   | `Column` bound to `Predicate.Gte`  |
| `ScanFilter.lt(col, val)`    | `Column` bound to `Predicate.Lt`   |
| `ScanFilter.lte(col, val)`   | `Column` bound to `Predicate.Lte`  |
| `ScanFilter.isNull(col)`     | `Column` bound to `Predicate.IsNull`    |
| `ScanFilter.isNotNull(col)`  | `Column` bound to `Predicate.IsNotNull` |
| `ScanFilter.and(f1, f2, …)` / `f1.and(f2)` | `And` over the given filters |

### `ScanIterator` (`io.github.dfa1.vortex.reader.ScanIterator`)

Implements `Iterator<Chunk>` and `AutoCloseable`. Drives one scan.

| Method                 | Notes                                                                                |
|------------------------|--------------------------------------------------------------------------------------|
| `hasNext()`            | Side-effect-free. Returns whether another chunk is available after zone-map pruning. |
| `next()`               | Returns a fresh `Chunk` whose arena the caller closes. Throws `IllegalStateException` if a prior `Chunk` is still open, or `NoSuchElementException` if exhausted. |
| `forEachRemaining(Consumer)` | Overridden to wrap each `next()` in try-with-resources so chunks auto-close.   |
| `close()`              | Releases iterator state and closes any chunk still open.                             |
| `columnZoneStats(ColumnName)` | One `ArrayStats` per zone-map row; falls back to per-chunk stats when the column has no zone map. |
| `columnZones(ColumnName)` | One `Zone(firstRow, rowCount, stats)` per zone-map row, placed on the column's rows; empty when there is no usable zone map. |

Both return exact statistics only; a `vortex.uuid` column's min/max is a `java.util.UUID` and a
fixed-size list of non-null `u8`'s a `byte[]`, in unsigned byte order. Rust records string and binary zones as `vortex.bounded_max`/`vortex.bounded_min`, truncated bounds rather than exact values: filtered scans prune on them, but these methods leave `min`/`max` absent for such columns.

### `Chunk` (`io.github.dfa1.vortex.reader.Chunk`)

Implements `AutoCloseable`. Each chunk owns a confined `Arena` holding the decoded
columnar buffers; closing the chunk releases the arena. After `close()`, touching
any `Array` previously returned by `column(...)` or `columns()` raises FFM's scope
check (`IllegalStateException`).

Columns are stored as one order-preserving map keyed by the validated [`ColumnName`]; each
entry is a `Chunk.Column(Array array, DType dtype)` carrier, so a column's data and type can
never desync.

| Method                                      | Notes                                                    |
|---------------------------------------------|----------------------------------------------------------|
| `rowCount()`                                | Rows in this chunk                                       |
| `columns()`                                 | `SequencedMap<ColumnName, Chunk.Column>`, schema order, unmodifiable |
| `<T extends Array> column(ColumnName name)` | Typed column lookup; throws `VortexException` if absent  |
| `as(ColumnName name, Class<T> domainType)` | Extension column → typed `List<T>`, via the registered `ExtensionDecoder` |
| `prefetch(Collection<ColumnName> names)`    | Hint that these columns are about to be read, so a remote file fetches them concurrently, in merged requests (see `VortexHttpReader`); changes timing only, a no-op on a local file |
| `slice(long offset, long length)`           | Zero-copy view of a row range; valid while this chunk is open, closing it does nothing |
| `isClosed()`                                | Whether `close()` has run                                |
| `close()`                                   | Releases the chunk's arena. Idempotent.                  |

---

## Encoding registry

### `ReadRegistry` (`io.github.dfa1.vortex.reader`)

Immutable after construction. Build via `ReadRegistry.builder()` or the static convenience factories.

| Method                      | Notes                                                                        |
|-----------------------------|------------------------------------------------------------------------------|
| `static builder()`          | Returns a fresh `Builder`                                                    |
| `static loadAll()`          | Immutable registry populated with all built-in decoders and extension decoders |
| `static empty()`            | Immutable empty registry (strict mode)                                       |
| `hasDecoder(EncodingId)`    | Lookup                                                                       |
| `lookup(ExtensionId)`       | Registered `ExtensionDecoder` for the id, or `null`                          |
| `isAllowUnknown()`          | Predicate                                                                    |

### `ReadRegistry.Builder`

| Method                       | Notes                                                                                    |
|------------------------------|------------------------------------------------------------------------------------------|
| `register(EncodingDecoder)`  | Add a custom encoding decoder; throws if already registered                              |
| `register(ExtensionDecoder)` | Add an extension decoder, keyed by `ExtensionDecoder#extensionId()`; throws on duplicate |
| `registerDefaults()`         | Add every built-in `EncodingDecoder` and `ExtensionDecoder`                              |
| `allowUnknown()`             | Switch to passthrough mode — unknown nodes (and their children) decode as `UnknownArray`, and an extension id with no decoder reads as its storage array |
| `build()`                    | Produce the immutable `ReadRegistry`                                                     |

Register custom encoding and extension decoders programmatically via `register(...)` — there is no
`ServiceLoader` discovery. `Chunk.as(name, Class)` decodes an extension column through the
`ExtensionDecoder` registered for its id. Opening a file parses each extension's metadata
(`ExtensionDecoder#parseMetadata(MemorySegment)` for a registered id the reader does not parse
itself), runs each registered decoder's `validate(DType.Extension)` on its dtypes, and refuses an
extension id with no decoder unless `allowUnknown()` is set — Rust's behavior for an id its session
has no vtable for. The writer serializes metadata it does not know with the id's
`ExtensionEncoder#serializeMetadata(ExtensionMetadata)`, and refuses at `create` a record no
encoder serializes.

### `WriteRegistry` (`io.github.dfa1.vortex.writer.WriteRegistry`)

The write-side mirror of `ReadRegistry`: maps `EncodingId` → `EncodingEncoder` and `ExtensionId` →
`ExtensionEncoder`. Immutable after construction. Build via `WriteRegistry.builder()` or the static
convenience factories.

| Method                | Notes                                                                |
|------------------------|-----------------------------------------------------------------------|
| `static builder()`    | Returns a fresh `Builder`                                             |
| `static loadAll()`    | Immutable registry populated with all built-in encoders + extensions  |
| `static empty()`      | Immutable empty registry                                              |
| `encoderMap()`        | `Map<EncodingId, EncodingEncoder>` for `EncodeContext`                |
| `lookup(ExtensionId)` | Registered `ExtensionEncoder` for the id, or `null`                   |

### `WriteRegistry.Builder`

| Method                        | Notes                                                                      |
|--------------------------------|------------------------------------------------------------------------------|
| `register(EncodingEncoder)`   | Add a custom encoder; throws `VortexException` if its id is already registered |
| `register(ExtensionEncoder)`  | Add an extension encoder, keyed by `ExtensionEncoder#extensionId()`; throws on duplicate |
| `registerDefaults()`          | Add every built-in `EncodingEncoder` and `ExtensionEncoder`                |
| `build()`                     | Produce the immutable `WriteRegistry`                                     |

`EncodingId` is a sealed `WellKnown`/`Custom` type (see [Identity types](#identity-types-iogithubdfa1vortexcoremodel)),
so `register(EncodingEncoder)` accepts a genuinely third-party encoding — `encodingId()` can return
`new EncodingId.Custom("acme.myencoding")`, and `VortexWriter.create(channel, schema, options,
registry)` will pick it whenever its `accepts(DType)` matches. `ExtensionId` has the same shape, so
`register(ExtensionEncoder)` accepts a third-party extension type: `VortexWriter.create(channel,
schema, options, registry)` runs its `validate(DType.Extension)` on the schema and routes a
`Collection` for a top-level column with that id through `encodeAll`. A `Collection` for an
extension id with no registered encoder fails with `VortexException`; the storage array itself can
always be written. See [how-to.md § Add a custom extension type](how-to.md#add-a-custom-extension-type).

---

## Editions

Frozen, named, additive sets of encoding IDs, each carrying a forever read-compatibility
guarantee once frozen (see ADR 0023). vortex-java mirrors Rust's `vortex-edition` declarations at
the pinned vortex-jni release (0.97.0); `EditionCatalogParityIntegrationTest` fails the build if the
two drift. Editions are a **write/read policy, not part of the wire format**: nothing about a
targeted edition is ever persisted into a `.vortex` file.

### `Editions` (`io.github.dfa1.vortex.core.model.Editions`)

| Member                              | Notes                                                                 |
|--------------------------------------|------------------------------------------------------------------------------|
| `CORE_2025_05_0` … `CORE_2026_08_3` | The frozen `core` editions (forever read-compatibility guarantee)           |
| `PREVIEW_2026_08_0`                  | The first `preview` edition: opt-in components not yet in `core` (`fastlanes.delta`) |
| `PREVIEW_2026_11_0`                  | `vortex.decimal_byte_parts.v2` and `vortex.widen`, both read only |
| `UNSTABLE_2026_10_0`                 | The `unstable` family's never-frozen draft edition: no encoding, only the `vortex.duration` dtype |
| `ZSTD_2026_02_0`                     | The `zstd` family's draft edition (`vortex.zstd_buffers`), declared by Rust's `vortex-zstd` plugin |
| `ALL`                                | Every declared edition, in Rust's declaration order                          |
| `cumulativeMembers(Edition)`         | The edition's own additions plus every earlier same-family edition's         |
| `owningEdition(EncodingId)`          | The edition an id first joined, or empty if it belongs to none               |
| `cumulativeDtypes(Edition)`, `owningEdition(ExtensionId)` | The same for extension dtypes (`Edition#addedDtypes()`): `vortex.date`/`time`/`timestamp` in `core2025.05.0`, `vortex.uuid` in `core2026.08.3`, `vortex.duration` in `unstable2026.10.0` |

vortex-java implements every encoding in the catalog; `vortex.parquet.variant`, `zstd`'s
`vortex.zstd_buffers` and `preview2026.11.0`'s `vortex.decimal_byte_parts.v2` and `vortex.widen` are
read only.
`vortex.patched` belongs to no edition, as in Rust.

### Writer integration (`WriteOptions#editions()`)

`WriteOptions.defaults()`/`cascading(depth)` enable the newest frozen `core` edition
(`Editions.CORE_2026_08_3`), the edition Rust's default session enables, so a default write may emit
exactly what Rust's default writer may — including `vortex.onpair`, which competes with FSST for
string columns. If a write would emit an encoding outside the union of every enabled edition's
cumulative members, `VortexWriter` fails the write immediately with a `VortexException` naming the
encoding and the configured edition(s). Where possible (any selection routed through
`CascadingCompressor`, including nested competitions like a masked column's validity-bitmap cascade)
the guard instead steers selection away from the ineligible candidate ahead of time, falling back to
the best remaining one — see ADR 0023.

`WriteOptions.withEdition(Edition)` enables an edition, replacing any edition already enabled for
that edition's family; several families can be enabled at once, at most one edition per family.
`WriteOptions.withoutEditions()` turns the guard off, the counterpart of Rust's
`disable_editions()`: the cascade then also offers encodings outside the enabled editions
(`fastlanes.delta`, which is in `preview2026.08.0`), and a file written this way may not be readable
by other Vortex versions.

Extension dtypes are gated the same way, when the writer is created: a schema holding a dtype an
edition declares needs an enabled edition admitting it, so a `vortex.duration` column needs
`withEdition(Editions.UNSTABLE_2026_10_0)`, as Rust's writer refuses it otherwise. A dtype no declared
edition lists (`vortex.json`, `vortex.st.*`, a custom id) is not gated.

### Reader integration

When `ReadRegistry` hits an unregistered encoding id (and `allowUnknown()` is off), the thrown
`VortexException` names the edition the id belongs to, or says the id is unknown to every edition
and points at `allowUnknown()`.

---

## FSST (`io.github.dfa1.vortex.fsst`)

The `vortex-fsst` module is the standalone FSST (Fast Static Symbol Table) string-compression
algorithm, usable independently of Vortex. It depends only on the JDK (`java.lang.foreign`), never
on `core`/`reader`/`writer`; `writer`/`reader` depend on it. The `vortex.fsst` encoding adapter is
one caller — the module itself knows nothing of the Vortex wire format. See
[ADR 0022](../adr/0022-fsst-module-extraction.md). On the read side, `FsstEncodingDecoder` never
decompresses eagerly: it returns a `LazyFsstVarBinArray` that decompresses row `i`'s code range only
when that row is actually read, since FSST's per-row code range is independent of every other row
(unlike `Bitpacked`/`Pco`/`Zstd`, which do need a decoded window) — see
[ADR 0026](../adr/0026-fsst-per-row-lazy-decode.md).

Compress: train a `Compressor` over a corpus, then compress rows against its table. Decompress:
build a `Decompressor` (from the trained `Compressor`, or from raw table arrays). Hot-path methods
accept `MemorySegment` (FFM-native, matching the rest of the codebase); `byte[]` overloads exist for
zero-ceremony standalone use, and both paths produce identical output for the same input.

### `CompressorBuilder`

| Method                  | Notes                                                                       |
|-------------------------|-----------------------------------------------------------------------------|
| `new CompressorBuilder()` | A builder; training takes no options: it follows Rust's `fsst-rs`, its sample included |
| `train(byte[][] rows)`  | Runs the bottom-up generation loop, returns a trained `Compressor` (deterministic in the rows) |
| `train(byte[] rowBytes, int[] rowOffsets, int rowCount)` | The same over rows held contiguously, as a varbin column has them |

### `Compressor`

Immutable trained symbol table (up to 255 codes; `0xFF` is the escape). Produced by
`CompressorBuilder.train(byte[][])`.

| Method                                                    | Notes                                                                 |
|-----------------------------------------------------------|-----------------------------------------------------------------------|
| `symbolCount()`                                           | Number of symbols in the table (0–255)                                |
| `packedSymbol(int code)`                                  | The symbol's bytes packed LSB-first into a `long`                     |
| `symbolLength(int code)`                                  | The symbol's length in bytes (1–8)                                    |
| `codesSortedByLength()`                                   | Code permutation in Rust's final order: 2-byte symbols no longer symbol starts with, those one does (last taken first), 3–8 bytes by length, then the 1-byte ones |
| `toDecompressor()`                                        | A `Decompressor` bound to this table                                  |
| `compress(byte[] in, int start, int end, byte[] out, long outPos)`             | Greedy longest-match compress; size `out` ≥ `2 * (end - start)`  |
| `compress(MemorySegment in, long start, long end, MemorySegment out, long outPos)` | FFM-native hot path; same sizing rule                       |

### `Decompressor`

Decodes an FSST code stream against a trained table (parallel arrays indexed by code).

| Method                                                    | Notes                                                                 |
|-----------------------------------------------------------|-----------------------------------------------------------------------|
| `static of(long[] packedSymbols, int[] lengths)`          | Bind to a table; arrays are referenced, not copied, and must match in length |
| `static final int ESCAPE`                                 | The escape code (`0xFF`)                                              |
| `decompress(byte[] in, int start, int end, byte[] out, long outPos)`           | Decode; size `out` ≥ `8 * (end - start)`                         |
| `decompress(MemorySegment in, long start, long end, MemorySegment out, long outPos)` | Unconditional-8-byte-store decode; caller MUST allocate `out` with ≥ 7 bytes of trailing slack |
| `compareUnsigned(MemorySegment in, long start, long end, byte[] other)`        | Compare the decoded bytes with `other` (unsigned), decoding only up to the first difference |

### `Symbol`

`record Symbol(long packedBytes, int length)` — up to 8 bytes packed LSB-first (byte `k` at bit
`k * 8`), length in 1–8.

| Method                              | Notes                                                       |
|-------------------------------------|-------------------------------------------------------------|
| `static of(byte[] data, int offset, int length)` | Pack `length` bytes at `data[offset..]` LSB-first |
| `byteAt(int i)`                     | The `i`-th byte (0-indexed; byte 0 is the LSB)              |

---

## Layout registry

### `LayoutRegistry` (`io.github.dfa1.vortex.reader.layout`)

Maps `LayoutId` → `LayoutDecoder`, making layout decode pluggable the way `ReadRegistry` makes
encodings pluggable. Programmatic registration only — no `ServiceLoader`. Unknown layouts fail
loudly (`VortexException`); there is no allow-unknown mode for layouts (Rust default).

| Method                      | Notes                                                              |
|-----------------------------|--------------------------------------------------------------------|
| `static defaults()`         | The built-ins: flat, chunked, zoned (both aliases), dict, struct   |
| `static builder()`          | Returns a fresh `Builder`                                          |
| `hasDecoder(LayoutId)`      | Lookup                                                             |
| `decode(ctx, layout, dtype)`| Dispatch by the layout's typed id                                  |

`Builder`: `register(LayoutDecoder)` (throws on duplicate id), `registerDefaults()`, `build()`.
A decoder claims its ids via `LayoutDecoder.layoutIds()` (a set — the zoned decoder claims both
`vortex.zoned` and legacy `vortex.stats`). Custom decoders receive a `LayoutDecodeContext`
(`decodeChild`, `decodeSegment` access, `arena`) and are reachable end-to-end via
`VortexReader.open(path, readRegistry, layoutRegistry)`.

## JFR events

The reader and writer emit JDK Flight Recorder events (`io.github.dfa1.vortex.core.jfr`), named
`io.github.dfa1.vortex.<Name>`, category `Vortex`. Recording off, an event costs a field read.

| Event | Emitted by | Fields |
|---|---|---|
| `FileOpened` | `VortexReader.open`, `VortexHttpReader.open` (spans the whole open; none when it fails) | `source`, `fileSize`, `formatVersion`, `segmentCount` |
| `FileMapping` | `VortexReader.open` (the `channel.map`) | `file`, `size` |
| `HttpRange` | every range request of `VortexHttpReader` | `source`, `offset` (`-1` = tail), `length`, `status` (`0` = no response) |
| `SegmentDecoded` | every flat segment decoded | `encoding`, `rowCount`, `segmentSize` |
| `ChunkFilter` | a filtered `ScanIterator`, on close | `totalChunks`, `chunksPruned`, `chunksWithoutMatch`, `chunksReturned`, `rowsReturned` |
| `SegmentEncoded` | every flat segment encoded | `column`, `segment`, `encoding`, `bufferCount`, `encodedSize` |
| `SegmentWait` | the writer blocked on its oldest in-flight segment (duration is the wait) | `segmentsInFlight` |

The compressor's decisions follow the spans of Rust's `vortex-compressor/src/trace.rs` (target `vortex_compressor::encode`), category `Vortex/Compressor`, with Java's own scheme ids. They are **off by default** (tens of thousands per write): enable them in the recording, e.g. `-XX:StartFlightRecording:filename=rec.jfr,+io.github.dfa1.vortex.Candidate#enabled=true,+io.github.dfa1.vortex.Winner#enabled=true,+io.github.dfa1.vortex.Compress#enabled=true`; the leading `+` is needed, without it the event stays off. Each carries `column`, `segment` and `cascadePath` + `cascadeDepth`, the cascade down to the array as `parent.child/parent.child`, e.g. `datetimeparts.0/fastlanes.rle.1` (the `vortex.` prefix dropped; empty at the root, where Rust prints `root`, so a Rust trace is read side by side, not joined):

| Event | Rust span | Emitted | Fields |
|---|---|---|---|
| `Compress` | `compress` | every array the cascade encodes, at every level; `inputNbytes` is `-1` for text and nested types, which have no cheap size | `dtype`, `arrayLen`, `inputNbytes`, `compressedNbytes`, `compressionRatio` |
| `Candidate` | `scheme_eval` | every scheme evaluated for an array | `parent`, `schemeCandidate`, `verdict` (`skip`, `always_use`, `estimate`, `measured`, `cascade_exhausted`), `sample`, `baselineNbytes`, `estimatedRatio`, `sampleNbytes` |
| `Winner` | `winner_compress` | the scheme picked, encoded on the full array | `parent`, `schemeChosen`, `inputNbytes`, `compressedNbytes`, `estimatedRatio`, `achievedRatio`, `accepted`, `estimated`, `error` |

`estimatedRatio` against `achievedRatio` shows a stats estimate that a measurement contradicts; `sample` tells a trial encode on the sample from the full array. `accepted = false` means the scheme was dropped (it failed, or did not beat the uncompressed array) and the canonical encoding was used. A struct's or list's children keep their parent's cascade path. Zone-table, dict-values and codes segments carry their data column's name, and the global-dict admission probe has `segment = -1`. `ChunkFilter` is committed on close, so a scan stopped early by a limit or by `close()` has `chunksPruned + chunksWithoutMatch + chunksReturned < totalChunks`.

The events use the `jdk.jfr` module: a `jlink`ed runtime needs it (`--add-modules jdk.jfr`).

An HTTP `source` is `scheme://host[:port]/path`: user info, query and fragment are dropped, as
presigned URLs carry credentials there. `SegmentEncoded` is committed from executor threads; `SegmentWait` on the writing thread,
and only when a non-default executor makes it wait. See [how-to.md](how-to.md#find-where-a-read-or-write-spends-its-time-jfr).

## Parquet / CSV import and Parquet export

### `ParquetImporter` (`io.github.dfa1.vortex.parquet.ParquetImporter`)

Supports flat schemas and nested `LIST`/`STRUCT` columns, recursively composable (e.g.
`LIST<STRUCT<...>>`); `MAP` and `VARIANT` are not yet supported. Un-annotated `BYTE_ARRAY` maps
to `DType.Binary`. A top-level `DECIMAL` column, in any of its four physical encodings (`INT32`,
`INT64`, `FIXED_LEN_BYTE_ARRAY`, `BYTE_ARRAY`), maps to `DType.Decimal` with the annotation's
precision and scale; a `DECIMAL` nested in a `LIST`/`STRUCT` is not yet supported.

| Method                                            | Notes                              |
|---------------------------------------------------|-------------------------------------|
| `importParquet(Path in, Path out)`                | Defaults                            |
| `importParquet(Path in, Path out, ImportOptions)` | Tuned                                |
| `importParquet(URI in, Path out)`                 | Remote source over HTTP(S), defaults |
| `importParquet(URI in, Path out, ImportOptions)`  | Remote source over HTTP(S), tuned    |

Each returns the `WriteSummary` of the written file, as `VortexWriter#finish()` does: its size, row count and
per-column compressed sizes and statistics.

A `URI` source is fetched entirely through targeted HTTP Range requests (`HttpInputFile`,
internal) — no full-file download occurs.

### `ImportOptions` (`io.github.dfa1.vortex.parquet.ImportOptions`)

Final class (private constructor); `chunkSize` and `maxChunkBytes` bound the rows and the text/binary bytes buffered per chunk.

| Factory / builder                 | Notes                                                          |
|-----------------------------------|----------------------------------------------------------------|
| `ImportOptions.defaults()`        | `chunkSize=65_536`, `maxChunkBytes=64 MiB`, no projection, `WriteOptions.cascading(3)` |
| `.withColumns(List<String>)`      | Project columns during import                                  |
| `.withProgressListener(listener)` | Progress callbacks                                             |
| `.withWriteOptions(WriteOptions)` | Override write options                                         |
| `.withChunkSize(int)`             | At most this many rows per `writeChunk` batch                  |
| `.withMaxChunkBytes(long)`        | Closes a chunk early once its text and binary hold this many chars/bytes (wide-string files) |

### `ParquetExporter` (`io.github.dfa1.vortex.parquet.ParquetExporter`)

Supports leaves of `Bool`, `Primitive` (`F16` as Parquet's `FLOAT16`), `Utf8`, `Binary`, `Decimal` (Parquet `DECIMAL` on
`INT32`, `INT64` or `FIXED_LEN_BYTE_ARRAY` by precision), and the
`vortex.timestamp` extension over MILLIS/MICROS/NANOS resolution, flat or nested in `Struct` (a Parquet group),
`List` and `FixedSizeList` (`LIST`) and `Map` (`MAP`, its key `REQUIRED`) columns, composable to any depth. Any other
type throws `VortexException` naming the column (e.g. `emb.list.element`). A `FixedSizeList` re-imports as a `List`,
since Parquet has no fixed-size list. A struct read from a file keeps its own validity, so a present struct whose every
field is null exports as such; a struct without one (built in memory) still exports such a row as a null struct. A
struct, list or map whose name holds a `.`
throws, since Parquet writers address those groups by dotted path.

| Method                                                   | Notes                                                    |
|------------------------------------------------------------|-----------------------------------------------------------|
| `exportParquet(Path in, Path out)`                       | Defaults                                                 |
| `exportParquet(Path in, Path out, ExportOptions)`        | Tuned                                                    |
| `exportParquet(VortexHandle in, Path out)`               | Already-open source (local `VortexReader` or remote `VortexHttpReader`), defaults |
| `exportParquet(VortexHandle in, Path out, ExportOptions)`| Already-open source, tuned                               |

The `VortexHandle` overloads don't close `in` — the caller opened it and keeps ownership of its
lifecycle, so a remote `VortexHttpReader.open(uri)` can be exported without an intervening local
copy.

### `ExportOptions` (`io.github.dfa1.vortex.parquet.ExportOptions`)

Record: `(List<String> columns, ProgressListener progressListener, WriterConfig writerConfig)`.
`WriterConfig` is Hardwood's own writer configuration type
(`dev.hardwood.writer.WriterConfig`) — row group/page targets, compression codec, column
encoding policy.

| Factory / builder                 | Notes                                               |
|------------------------------------|-----------------------------------------------------|
| `ExportOptions.defaults()`        | No projection, Hardwood's `WriterConfig.defaults()` |
| `.withColumns(List<ColumnName>)` | Project columns during export                       |
| `.withProgressListener(listener)` | Progress callbacks                                  |
| `.withWriterConfig(WriterConfig)` | Override Hardwood writer configuration              |

### `CsvImporter` (`io.github.dfa1.vortex.csv.CsvImporter`)

Column types are inferred from the data (long → double → boolean → utf8, in priority order)
unless a schema is given via `ImportOptions#withSchema`. Schema-driven CLI subcommands
(`schema`, `count`, …) are documented for Vortex/Parquet files only — CSV has no schema of its
own, so it is only ever an `import` *source*: never a destination (there is no CSV export from
`import`), and never a source for the other subcommands, which all expect a Vortex or Parquet
file.

A schema column may be any integer type (`I8` to `U64`; a value out of the type's range fails the
import), `F32`, `F64`, `Bool` or `Utf8`. `withSchema` rejects any other type.

An empty cell is a missing value. Inferred number and boolean columns are nullable and store it
as null; an inferred text column stores `""`. With a schema, a nullable column stores null (text
too), and a non-nullable number or boolean column fails the import with
`IllegalArgumentException`. A schema column the file lacks is empty in every row.

| Method                                       | Notes                                                     |
|-----------------------------------------------|------------------------------------------------------------|
| `importCsv(Path in, Path out)`               | Defaults                                                  |
| `importCsv(Path in, Path out, ImportOptions)`| Tuned                                                     |
| `importCsv(URI in, Path out)`                | Remote source over HTTP(S), defaults                       |
| `importCsv(URI in, Path out, ImportOptions)` | Remote source over HTTP(S), tuned                           |

Each returns the `WriteSummary` of the written file, as `VortexWriter#finish()` does: its size, row count and
per-column compressed sizes and statistics.

A `URI` source streams the response body directly, front to back, as it arrives — unlike
Parquet's random-access footer-first format, CSV needs no Range requests and no local temp file.

---

## JDBC import

### `JdbcImporter` (`io.github.dfa1.vortex.jdbc.JdbcImporter`)

Reads rows from a JDBC `ResultSet` and writes a Vortex file. The schema is derived entirely from
`ResultSetMetaData` — no type inference, unlike `CsvImporter`. SQL `NULL` is stored as a zero/empty
placeholder plus a validity bit (`0`, `0.0`, `false`, `""`); `vortex.date`/`vortex.time`/
`vortex.timestamp`/`vortex.uuid` columns round-trip through the matching JDBC getter
(`getDate`/`getTime`/`getTimestamp`/`getObject`, the last handling `java.util.UUID`, `byte[16]`, and
36-char string driver representations). An `ARRAY` column of a number, boolean or string type becomes a nullable
list of nullable elements, the element type read off the column's type name (`INTEGER ARRAY` as Calcite writes it,
`CHARACTER VARYING ARRAY` as H2 does), since result-set metadata names none; a nested array is refused. A `STRUCT`
column (H2's `ROW(...)` too) becomes a struct once its type is declared with `withColumnType`: JDBC metadata names
neither its fields nor their types, and its values (a `java.sql.Struct`, or H2's one-row `ResultSet`) fill the declared
fields by position. An undeclared one is refused, saying so.

| Method                                                       | Notes                                            |
|-----------------------------------------------------------------|----------------------------------------------------|
| `static importTable(Connection, String tableName, Path out)` | `SELECT * FROM tableName`, default options       |
| `static importQuery(Connection, String sql, Path out)`       | Arbitrary `SELECT`, default options              |
| `static importQuery(Connection, String sql, Path out, JdbcImportOptions)` | Arbitrary `SELECT`, tuned            |

Each returns the `WriteSummary` of the written file, as `VortexWriter#finish()` does: its size, row count and
per-column compressed sizes and statistics.

### `JdbcImportOptions` (`io.github.dfa1.vortex.jdbc.JdbcImportOptions`)

Plain final class, read through `fetchSize()`, `chunkSize()`, `writeOptions()`, `progressListener()` and `columnTypes()`.

| Factory / builder                 | Notes                                                                    |
|-------------------------------------|-----------------------------------------------------------------------------|
| `JdbcImportOptions.defaults()`    | `fetchSize=10_000`, `chunkSize=65_536`, `WriteOptions.cascading(3)`, no listener |
| `.withFetchSize(int)`             | Rows the JDBC driver fetches per round trip                             |
| `.withChunkSize(int)`             | Rows per `writeChunk` batch; chunks on disk follow the writer's repartition |
| `.withWriteOptions(WriteOptions)` | Override write options                                                  |
| `.withProgressListener(listener)` | Callback invoked after each full chunk is flushed                       |
| `.withColumnType(column, DType)`  | Declares a column's type by label, overriding its metadata's; required for a `STRUCT` |

### `ProgressListener` (`io.github.dfa1.vortex.jdbc.ProgressListener`)

`@FunctionalInterface`: `void onProgress(long rowsDone, long rowsTotal)`. `rowsTotal` is `-1` —
JDBC has no cheap way to know the row count ahead of a `SELECT COUNT(*)`.

---

## Arrow export and import

### `ArrowExport` (`io.github.dfa1.vortex.arrow.ArrowExport`)

Module `vortex-arrow` (depends on `vortex-reader` and Apache Arrow's `arrow-vector`). Copies decoded
Vortex data into Arrow vectors allocated from the caller's `BufferAllocator`; the vectors outlive the
chunk and the reader, and the caller closes them. Arrow itself needs
`--add-opens java.base/java.nio=ALL-UNNAMED` and an allocation manager on the class path
(`arrow-memory-unsafe` or `arrow-memory-netty`).

| Method                                                        | Notes                                                          |
|----------------------------------------------------------------|-----------------------------------------------------------------|
| `static schema(DType.Struct)`                                  | Arrow schema, one field per Vortex field                        |
| `static field(String name, DType)`                             | Arrow field, nullable when the dtype is                         |
| `static export(Chunk, BufferAllocator)`                        | One chunk as a `VectorSchemaRoot`; the chunk stays open         |
| `static reader(VortexReader, ScanOptions, BufferAllocator)`    | A scan as an `ArrowReader`, one batch per chunk; projection, row range, filter and limit run on the encoded data first |
| `static export(Chunk, Schema target, BufferAllocator, MapDictionaryProvider)` | One chunk to the caller's Arrow types, matched by field name; a dictionary field's dictionary goes into the provider |
| `static reader(VortexReader, ScanOptions, Schema target, BufferAllocator)` | A scan to the caller's Arrow types; a dictionary field gets a new dictionary every batch |

Types follow Rust `vortex-arrow`'s default export: `Null`, `Bool`, the integers as `Int(bits,
signed)`, `F16`/`F32`/`F64` as `FloatingPoint`, `Decimal` as `Decimal128` up to precision 38 and
`Decimal256` past it, `vortex.date`/`vortex.time`/`vortex.timestamp`/`vortex.duration` as Arrow
`Date`/`Time`/`Timestamp`/`Duration` of the same unit (timezone kept), `Utf8` as `Utf8View`, `Binary` as `BinaryView`, `List` and
`FixedSizeList` with an `item` element field, and `Struct`. Extensions follow the Arrow plugins
vortex-jni registers: `vortex.json` as its storage named `arrow.json`, `vortex.uuid` as
Arrow Java's `UuidType` (`arrow.uuid` over `FixedSizeBinary(16)`), the `vortex.st.*` geometries as their storage named `geoarrow.*` with
GeoArrow's list child names (`vertices`, `rings`, …) and the CRS as GeoArrow's `{"crs":"..."}`; any
other extension exports its storage with `ARROW:extension:name` the Vortex id and its metadata in
base64, as Rust's `to_arrow_storage_field`. `Map` exports as an Arrow `Map` of a non-null `entries`
struct, `Variant` as `arrow.parquet.variant` (a struct of `metadata` and `value` binaries).
A dictionary string column becomes views, never an Arrow dictionary, as in Rust. A shredded variant
is unshredded into `metadata` and `value`, as Rust exports it (typed values of bool, signed integers,
floats, strings, binaries, objects and lists). `Union`, which Rust does not export either, throws
`IllegalArgumentException`.

A target schema (#842, Rust's export to a target field) picks other layouts: a string or binary
column as `Utf8`, `LargeUtf8`, `Binary` or `LargeBinary` (written straight from the Vortex offsets and
bytes), a list as `LargeList`, `ListView` or `LargeListView`, a struct, fixed-size list or map child
by child, an extension as a field that imports back as it, or as its storage under a field whose
`ARROW:extension:name` is its Vortex id. A top-level field with a `DictionaryEncoding` (Arrow Java's
message format: the values' type, plus the encoding) exports a Vortex dictionary column's codes and
values as they are, and hashes any other column. A target that does not describe its column's type,
a primitive, decimal or temporal cast, and a dictionary below the top level throw
`IllegalArgumentException`.

### `ArrowImport` (`io.github.dfa1.vortex.arrow.ArrowImport`)

The inverse: writes Arrow data through `VortexWriter` (so the module also depends on `vortex-writer`),
with Rust `vortex-arrow`'s import mapping. Values are copied out of the Arrow buffers, so the vectors
may be closed or reused once a call returns.

| Method                                                                   | Notes                                                          |
|--------------------------------------------------------------------------|-----------------------------------------------------------------|
| `static dtype(Schema)`                                                   | Vortex struct dtype of an Arrow schema, nullability from each field |
| `static dtype(Schema, DictionaryProvider)`                               | The same, a dictionary-encoded field typed as its values        |
| `static write(VortexWriter, VectorSchemaRoot)`                           | One batch as one `writeChunk`, as vortex-jni's `writeBatch`; the writer's schema is `dtype(batch.getSchema())` |
| `static write(VortexWriter, VectorSchemaRoot, DictionaryProvider)`       | The same, decoding dictionary-encoded columns                   |
| `static write(ArrowReader, WritableByteChannel, WriteOptions)`           | A whole stream as one file: schema from the stream (also its dictionary provider), every batch, then `finish()`; returns the `WriteSummary` |

Types follow Rust's `from_arrow_data_type`: every Arrow layout of one Vortex type imports as that type
(`Utf8`/`LargeUtf8`/`Utf8View` as `Utf8`, `Binary`/`LargeBinary`/`BinaryView` as `Binary`,
`List`/`LargeList`/`ListView`/`LargeListView` as `List`, a list view written as `vortex.listview`, `Decimal` of any width as `Decimal`), `Date`/`Time`/`Timestamp`/`Duration`
as `vortex.date`/`vortex.time`/`vortex.timestamp`/`vortex.duration` (a duration needs the
`unstable2026.10.0` edition), `FixedSizeList`, `Struct` and `Map` as themselves, and a dictionary or
run-end encoded column as its values, expanded. The plugins run first: `arrow.uuid` as `vortex.uuid`,
`arrow.json` as `vortex.json`, `geoarrow.*` as `vortex.st.*` with the CRS (a PROJJSON object kept as its
JSON text), and a field naming a well-known Vortex id with base64 metadata (what `ArrowExport` writes)
as that extension (no metadata as empty, base64 only under `vortex:extension:metadata:encoding`);
any other extension, an Arrow Java `ExtensionType` included, imports as its storage. A non-nullable
leaf with nulls imports zeros there, as Rust's `import_leaf`; a non-nullable container keeps its rows.
A failed stream leaves the file unfinished, without its trailer. `Union`,
`Interval`, a `FixedSizeBinary` that is not a uuid and `arrow.parquet.variant` throw
`IllegalArgumentException`.

---

## Calcite SQL adapter

### `VortexCalcite` (`io.github.dfa1.vortex.calcite.VortexCalcite`)

Entry point for querying Vortex files with SQL through [Apache
Calcite](https://calcite.apache.org/). `connect(String, Map<String, Path>)` folds the
`DriverManager` + `unwrap` + `getRootSchema().add(...)` boilerplate into one call, returning a plain
`java.sql.Connection`.

| Method                                                          | Notes                                                              |
|--------------------------------------------------------------------|------------------------------------------------------------------------|
| `static connect(String schemaName, Map<String, Path> tables)`  | Opens a Calcite JDBC connection with `tables` registered under `schemaName` (`schemaName.tableName` in SQL); connection is the caller's to close |
| `static connect(Path directory)`                               | Every `*.vortex` file in `directory` becomes a table of schema `vtx`, named after the file (`ohlc.vortex` is `vtx.ohlc`); scanned once at connect time |
| `static connect(VortexCalciteOptions options)`                 | The general form: schema name, a directory to scan, and explicit `withTable(name, path)` bindings that win over a discovered file of the same name |

### `VortexSchemaFactory` (`io.github.dfa1.vortex.calcite.VortexSchemaFactory`)

Builds the schema from a Calcite model, so a `jdbc:calcite:` URL (or an IDE data source) needs no
Java code. `operand` takes `directory` (every `*.vortex` becomes a table) and `files` (table name to
path, wins over a discovered file); any other key is rejected. The schema name is the model's
`name`.

```
jdbc:calcite:lex=JAVA;model=inline:{version:'1.0',defaultSchema:'vtx',schemas:[{name:'vtx',type:'custom',factory:'io.github.dfa1.vortex.calcite.VortexSchemaFactory',operand:{directory:'/data/vortex'}}]}
```

In a model, write a Windows path with forward slashes (`C:/data`) or doubled backslashes: a single backslash
starts a JSON escape sequence. A model cannot set connection properties, so put `lex=JAVA` in the URL (without it Calcite
uppercases unquoted names and `vtx.ohlc` is not found). For reserved-word columns such as `close`
unquoted, also add `parserFactory=org.apache.calcite.sql.parser.babel.SqlBabelParserImpl#FACTORY`;
for DuckDB-style names and functions, `caseSensitive=false;fun=standard,postgresql`. [`VortexCalcite`] sets all of them for you.

The connection uses Calcite's `JAVA` lexical policy (unquoted case preserved) with case sensitivity off, so names match in
any case (`select PRICE` reads `price`, quoted or not) as in DuckDB and PostgreSQL, and two columns differing only by case
are ambiguous. Calcite's PostgreSQL functions (`repeat`, `lpad`, `string_agg`, …) come on top of the standard ones. It
uses standard double-quote identifiers, and the **Babel** SQL parser, so a column named after a reserved word — `close`, `open`,
`value`, `year`, … — is queryable unquoted (`select close, open from vtx.ohlc`). The exception is
keywords that open a typed literal (`date`, `time`, `timestamp`, `interval`), which stay reserved
even under Babel and need double quotes: `select "date" from vtx.ohlc`. Back-ticks, which the
connection accepted before, are no longer identifier quotes.

A `WHERE` of column-vs-literal comparisons, `IN` lists, `IS [NOT] NULL` and prefix `LIKE 'abc%'`
patterns, joined by `AND` (an `OR` only within one column), prunes chunks from zone maps and is
enforced by the scan, so Calcite does not re-check it; anything else is left to Calcite.

Column types map as follows. Unsigned integers widen to the next signed type (`U64` reads as
`DECIMAL(20, 0)`); `F16` reads as `REAL`.

| Vortex                                      | SQL                                               |
|---------------------------------------------|---------------------------------------------------|
| `bool`, `utf8`, `binary`                    | `BOOLEAN`, `VARCHAR`, `VARBINARY`                 |
| `decimal(p, s)`                             | `DECIMAL(p, s)`                                   |
| `vortex.date`, `vortex.time`, `vortex.uuid` | `DATE`, `TIME`, `UUID`                            |
| `vortex.timestamp`, with or without a zone  | `TIMESTAMP`, the stored instant as a UTC wall clock |
| other extensions                            | their storage type                                |
| list, fixed-size list                       | `ARRAY` of the element's type, nested as needed   |
| struct                                      | `ROW` with its field names; `t.person.info.age` reads a field, in a select or a filter. `DISTINCT`, `GROUP BY`, `COUNT(DISTINCT …)`, set operations and joins compare whole structs by value (#928); a window's `PARTITION BY` a struct does not yet, and `IN (SELECT …)` on a struct is rejected by Calcite's validator |
| map, union, variant, or a list or struct holding one | `ANY`; selecting the column fails        |

`DATE`, `TIME` and `TIMESTAMP` values carry millisecond precision, so a microsecond or nanosecond timestamp reads
truncated; `TIME` and `TIMESTAMP` are declared as `TIME(3)` and `TIMESTAMP(3)`. Calcite's runtime and Avatica carry a
`TIMESTAMP` as epoch milliseconds at any declared precision (CALCITE-2656, CALCITE-5308, #900). A zoned timestamp is not
`TIMESTAMP WITH LOCAL TIME ZONE` because Avatica's JDBC getters shift that type by the JVM's zone.

`count`/`min`/`max`/`sum` (and `avg`, reduced to `sum`/`count`; `min`/`max` of dates, times and timestamps too) are answered from zone-map
statistics via `VortexAggregatePushDownRule` where possible, with or without a `WHERE` of
column-vs-literal comparisons, `IN` lists, `IS [NOT] NULL` and prefix `LIKE` joined by `AND`: zones the filter selects entirely fold from their statistics, and only
the rows of zones it cuts are decoded. `sum` needs a per-zone sum, which only files from older
writers record (vortex-java up to 0.22 and older Rust, in the legacy `vortex.stats` zone map);
files written today, by vortex-java or Rust, have none, and their `sum` is answered by a scan.
A `sum` of a decimal column (precision up to 18) is totalled in that scan as unscaled longs, not by
Calcite with a `BigDecimal` per row, and is exact.
A `GROUP BY` on one column (a dictionary-encoded string, a boolean, or an integer other than
`u64`), with `count`/`sum`/`min`/`max` of plain numeric or decimal columns and the same kind of `WHERE`, is
folded per group into one row per group instead of building a row per record; it falls back to the
scan when a chunk of a string column is not dictionary-encoded, there are more than 10,000 groups,
or a group value is outside Latin-1 (Calcite's `VARCHAR` charset). An ungrouped `count(distinct col)` (with the same kind of `WHERE`) counts distinct values
without boxing one per row: integers, temporals, doubles and booleans by their bits, dictionary
strings by the codes a chunk uses; other `DISTINCT` and `FILTER (WHERE ...)` aggregates are computed
by the scan.
`ORDER BY ... LIMIT n` (any `OFFSET`, `n + offset` up to 1,000) over plain columns, with the same
kind of `WHERE`, keeps the first rows in a bounded buffer during the scan instead of sorting every
row, reading only the sort keys of a row until it is still among the first `n` at the end of its
chunk. `SELECT DISTINCT` (or a `GROUP BY` with no aggregate) under such a sort keeps the first `n`
distinct rows the same way instead of hashing every row; rows equal on the sort keys come out in
the order of their other columns. Both fall back to Calcite's sort when a returned value has no SQL literal of its type (`NaN`,
an infinity, `-0.0`, a string outside Latin-1, binary, `UUID`, nested), and is also capped by the 4,000
literal cells (rows times columns) one compiled `VALUES` can hold, past which Calcite sorts. An
`ORDER BY` with no `LIMIT` over a table of more than 100,000 rows is read lazily: the first 1,024 rows
come from a bounded buffer, and a client that reads further triggers another pass for eight times as
many, skipping the rows already returned. Every pass reads the whole table (the buffer bounds memory,
not I/O), so a grid that shows one page costs one pass and holds one page, while a client that reads
a 100M-row table to the end pays seven passes and holds what Calcite's own sort would (which buffers
every row before it returns the first). Ties come out in scan order, as in Calcite's stable sort.
Floats compare as DuckDB compares them, not by IEEE 754: every `NaN`, whatever its sign, equals every
other and sorts above every value, so `MAX` is `NaN` when any value is and `MIN` when all are, and `-0.0 = 0.0`. Comparisons
against a constant (`x > 1.0`, `x = CAST('NaN' AS DOUBLE)`, `IN`) pushed into the scan and
`MIN`/`MAX` and `ORDER BY` follow it, and so does every comparison Calcite evaluates itself: two
floats compare on `BIGINT` keys in that order, in a join, `CASE`, `HAVING` or a select list alike
(#896), and windows: a window `MIN`/`MAX` (#908), a window ordered by a float and an aggregate's own
ordering (`LISTAGG(...) WITHIN GROUP (ORDER BY x)`, #909). A `RANGE` frame with an offset (`RANGE
BETWEEN 1 PRECEDING ...`) on a float order key still orders through Calcite's comparator, which fails on
a `NaN` or an infinity. Rust's `vortex-sqllogictest` corpus checks these answers (#893).
`connect` is the
supported entry point; `VortexSchema`/`VortexTable` (`io.github.dfa1.vortex.calcite`) are the
underlying schema/table plumbing it assembles, exposed for callers building a Calcite schema tree
by hand instead of going through `connect`.

---

## JDBC driver

### `VortexDriver` (`io.github.dfa1.vortex.jdbc.driver.VortexDriver`)

Artifact `vortex-jdbc-driver`: a `java.sql.Driver` registered through
`META-INF/services/java.sql.Driver`, for SQL tools that take a URL. It parses the URL into a
[`VortexCalciteOptions`](#vortexcalcite-iogithubdfa1vortexcalcitevortexcalcite) and connects through
`VortexCalcite.connect(options)`, so it behaves exactly like the Java API.

| URL                                                  | Meaning                                                                         |
|------------------------------------------------------|---------------------------------------------------------------------------------|
| `jdbc:vortex:<dir>`                                  | Every `*.vortex` in `<dir>` is a table of schema `vtx`, named after the file     |
| `...?schema=<name>`                                  | Registers the tables under `<name>` instead of `vtx`                             |
| `...?table.<name>=<path>`                            | Binds one file; wins over a discovered file of the same name. `<dir>` may be empty if at least one is given |

Values are URL-decoded. An unknown key, a pair without `=`, or a URL exposing no files throws an
`SQLException` with state `08001`. Driver properties (`user`, `password`) are ignored.

The `-all` jar (attached to each GitHub release, not published to Maven Central) is the jar to hand to a tool: it merges `META-INF/services` (ours and
Calcite's `java.sql.Driver` entries), and strips signature files. Reading `vortex.zstd` files calls the zstd natives through FFM, so a host
that runs with `--illegal-native-access=deny` needs `--enable-native-access=ALL-UNNAMED`; by default the JDK only warns.
`ShadedJarIT` loads it alone in an isolated classloader and runs a query, so a lost service entry or a
stale signature fails `verify`. Needs JDK 25 or later. The jar leaves out the Calcite dependencies the driver never reaches
(the Avatica HTTP client, YAML, sketches, connection pooling), so Calcite model URLs
(`jdbc:calcite:model=...`) are not available through it; use `jdbc:vortex:`, or depend on `vortex-calcite`.

## CLI

The `-all` uber-jar is self-contained: pure-Java code plus the native `libzstd` for all
supported platforms (the FFM loader picks the right one at runtime) — no system libraries
required.

The `cli` module ships a fat jar with subcommands for inspecting and querying Vortex files.

```bash
./mvnw package -pl cli -am -DskipTests
java -jar cli/target/vortex-cli-*-all.jar <subcommand> [args]
```

| Subcommand | Syntax                                         | Description                                      |
|------------|------------------------------------------------|--------------------------------------------------|
| `inspect`  | `inspect [--html] <file.vortex \| http(s)://url>` | Layout tree, encodings, row counts, buffer sizes; `--html` emits a self-contained HTML report on stdout |
| `explore`  | `explore [--serve \| --html <out.html>] <file.vortex \| http(s)://url>` | Per-column nulls, min/max and zone sparklines from the recorded statistics. `--serve` (default) serves them on `127.0.0.1` under a random path and opens the page in the browser, where **Analyze** reads a column for its total, mean, distinct count and value counts or histogram; `--html` writes one self-contained page with every column already analyzed; see [Explore in the browser](how-to.md#explore-in-the-browser) |
| `tui`      | `tui <file.vortex \| http(s)://url>`           | Interactive layout-tree browser (lazy stats + data) |
| `view`     | `view <file.vortex \| http(s)://url>`          | Interactive spreadsheet-grid browser over the row data |
| `schema`   | `schema <file.vortex>`                         | Column names and types                           |
| `count`    | `count <file.vortex>`                          | Total row count                                  |
| `stats`    | `stats <file.vortex>`                          | Per-column min/max                               |
| `export`   | `export <file.vortex\|url> [out.csv\|out.parquet\|-]` | All columns to CSV (default) or Parquet, by output extension; `-` for CSV on stdout. A `url` source requires an explicit `out.parquet` path — CSV/stdout from a URL isn't supported |
| `select`   | `select <file.vortex> <col> [col2 ...] [--where "<expr>" ...]` | Project columns to CSV; each `--where` is a `filter` expression and all must hold (the filtered columns need not be printed) |
| `filter`   | `filter <file.vortex> "<expr>"`                | Filter rows to CSV                               |
| `rewrite`  | `rewrite [--compact] [--no-zone-maps] [--no-global-dict] [--edition <id>] <file.vortex\|url> <out.vortex>` | Re-encode a file with the current writer (`<id>` as in `Editions`, e.g. `core2026.08.0`); flat struct of primitive, bool and utf8 columns |
| `import`   | `import [--delimiter <char>] [--compact] <file.csv\|file.parquet\|url> [out.vortex\|out.parquet]` | CSV or Parquet (local or remote) source to Vortex; a `.parquet` output is CSV-only (chains through a temp Vortex file internally) — a Parquet source always produces Vortex, `.parquet` output is rejected; `--compact` is Rust's compact preset (Zstandard for text, Pco for numbers), see [Convert CSV to Vortex](how-to.md#convert-csv-to-vortex) |

Any subcommand also takes `--timing`, anywhere on the command line, including before the subcommand: it prints
`elapsed: <n> ms` to **stderr** when the command ends, so data on stdout stays clean in a pipeline. The time is printed
even if the command fails, and the exit status is unchanged. The clock starts when `main` starts, so it leaves out the
JVM's start-up (roughly half of a short command such as `count`: 33 ms of work in a 60 ms process on a 127 MB file).
For the interactive `tui` and `view` it includes the time you spend in them.

Any subcommand also takes `--allow-unknown`, anywhere on the command line: a file with an extension type the CLI has
no decoder for opens, and those columns read as their storage (`ReadRegistry.Builder#allowUnknown()`). Without it
such a file is refused, as the Rust reference refuses it. `vortex.json` and the `vortex.st.*` geometry types need no
flag: they are well-known and always read as their storage.

### `filter` expression syntax

```
<column> <op> <value>
```

| Operator  | Meaning                        |
|-----------|--------------------------------|
| `>`, `>=` | Greater than, greater-or-equal |
| `<`, `<=` | Less than, less-or-equal       |
| `=`, `==` | Equal                          |
| `!=`      | Not equal                      |

Values are parsed as integer, double, boolean, or string (in that order). A string is written **unquoted**
(`symbol = BTCUSDT`): quote characters are not stripped, so `symbol = 'BTCUSDT'` compares against the text `'BTCUSDT'`
(quotes included) and matches no row, without an error.

`filter` takes one comparison. For several conditions (all must hold) and to print only some columns, use `select` with
`--where`, repeated once per condition; an interval is two conditions:

```
select <file.vortex> open_time close --where "symbol = BTCUSDT" --where "open_time >= 1718452800000" --where "open_time < 1718456400000"
```

A `--where` column does not have to be among the printed columns. CSV output uses `\r\n` line endings.

---

## File format trailer

8 bytes at EOF:

```
version (u16 LE) | postscriptLen (u16 LE) | magic ("VTXF")
```

The postscript is a FlatBuffer blob immediately before the trailer. It points (offset + length) to:
the Footer (FlatBuffer), the DType (FlatBuffer), the Layout (FlatBuffer) and the file statistics
(FlatBuffer, one `ArrayStats` per top-level column: min, max, sum, null and NaN counts, as vortex-jni
writes them) — each stored elsewhere in the file.

See [explanation.md#memory-model](explanation.md#memory-model) for the mmap lifecycle.

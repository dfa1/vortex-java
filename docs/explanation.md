# Explanation

Background on why vortex-java is built the way it is: the design decisions, the file format, the
memory model, the internals, how Vortex compares with Parquet, and benchmarks. For tasks, see the
[how-to](how-to.md); for the API, the [reference](reference.md).

## Contents

- [Why pure Java instead of JNI](#why-pure-java-instead-of-jni)
  - [Why Java 25+](#why-java-25)
  - [Fewer layers, no boundary crossing](#fewer-layers-no-boundary-crossing)
  - [Design principles](#design-principles)
- [File layout](#file-layout)
  - [Layout nodes](#layout-nodes)
  - [Layout vs. array encoding](#layout-vs-array-encoding)
  - [Typical trees](#typical-trees)
  - [Map column layout](#map-column-layout)
  - [Pruning by zone maps](#pruning-by-zone-maps)
- [Memory model](#memory-model)
  - [Caller-owned arenas (zero-copy integration)](#caller-owned-arenas-zero-copy-integration)
  - [Per-chunk lifetime: `Chunk implements AutoCloseable`](#per-chunk-lifetime-chunk-implements-autocloseable)
- [Architecture](#architecture)
  - [Module dependency graph](#module-dependency-graph)
  - [Read path](#read-path)
  - [How `ReadRegistry` resolves encodings](#how-readregistry-resolves-encodings)
  - [Write path](#write-path)
  - [Why ZstdEncoding is excluded from the numeric cascade](#why-zstdencoding-is-excluded-from-the-numeric-cascade)
- [Vortex vs Parquet](#vortex-vs-parquet)
  - [Format model](#format-model)
  - [Format-level advantages](#format-level-advantages)
  - [Performance (read)](#performance-read)
  - [Ecosystem maturity](#ecosystem-maturity)
  - [When to choose Vortex](#when-to-choose-vortex)
  - [When to stick with Parquet](#when-to-stick-with-parquet)
- [Benchmarks](#benchmarks)
  - [Real files — full scans of every column (`RealFileScanBenchmark`)](#real-files--full-scans-of-every-column-realfilescanbenchmark)
  - [OHLC read — 10 M rows (Rust-written file, single-column projection)](#ohlc-read--10-m-rows-rust-written-file-single-column-projection)
  - [OHLC write — 10 M rows](#ohlc-write--10-m-rows)
  - [Big-file scan — 100 M rows × 4 I64 columns, ~3 GB (Rust-written file, all columns)](#big-file-scan--100-m-rows--4-i64-columns-3-gb-rust-written-file-all-columns)
  - [Parquet vs Vortex read — NYC Yellow Taxi 2024-01, 3 M rows, 19 columns](#parquet-vs-vortex-read--nyc-yellow-taxi-2024-01-3-m-rows-19-columns)

---

## Why pure Java instead of JNI

The official Vortex ecosystem provides JVM bindings via JNI (bundled native `.so`/`.dylib`).
JNI bindings are fast but add deployment friction: platform-specific artifacts, native build
toolchains, and crash-domain coupling between the JVM and native code. The JAR for
vortex-jni 0.93.0 is **77.3MB**.

This library takes a different approach — 100% Java, no JNI, no `sun.misc.Unsafe`.
It uses the Java FFM API (`MemorySegment` / `Arena`, Java 25+) for zero-copy memory-mapped
reads, making it easier to:

- embed in any JVM project without native-library management
- build and test on any platform with a standard JDK
- debug and profile with standard JVM tooling

The reader stack (`vortex-reader` + `vortex-core` + `vortex-fsst`) is ~800 KB with no other
required dependencies — `vortex-jni` is a 75 MB jar plus Arrow, Netty and Guava.

### Why Java 25+

The FFM API (`MemorySegment`, `Arena`) was finalized as a standard API in JDK 22 (JEP 454).
Java 25 is the first LTS release to ship FFM as stable — requiring it means no preview flags,
no upgrade risk, and a supported LTS for users.

### Fewer layers, no boundary crossing

```
  vortex-jni                              vortex-java
  ──────────────────────────────          ──────────────────────────
  ┌──────────────────────────┐            ┌──────────────────────┐
  │  Java App                │            │  Java App            │
  │  (BigIntVector.get(i))   │            │  (buffer.getAtIndex) │
  └────────────┬─────────────┘            └──────────┬───────────┘
               │ Arrow Java API                      │ FFM API
  ┌────────────▼─────────────┐                       │ (MemorySegment,
  │  Apache Arrow (Java)     │                       │  zero-copy slice)
  │  VectorSchemaRoot, …     │                       │
  └────────────┬─────────────┘            ┌──────────▼───────────┐
               │ Arrow C Data Interface   │  OS mmap region      │
               │ + JNI boundary crossing  │  (file on disk)      │
  ┌────────────▼─────────────┐            └──────────────────────┘
  │  Native lib (.so/.dylib) │
  │  Rust decode             │
  └────────────┬─────────────┘
               │ mmap / read
  ┌────────────▼─────────────┐
  │  OS mmap region          │
  │  (file on disk)          │
  └──────────────────────────┘

  4 layers, 1 JNI crossing,              2 layers, 0 boundary crossings,
  Arrow C Data Interface overhead         no intermediate format
```

The JNI path pays three costs per batch: (1) a JNI boundary crossing to call into native
code, (2) the Arrow C Data Interface handshake to pass decoded buffers back to the JVM as
`ArrowArray`/`ArrowSchema` structs, and (3) materializing the result into Apache Arrow
`VectorSchemaRoot` objects before the application can read a single value. The JIT cannot
inline or optimize across the JNI boundary.

`vortex-java` eliminates all of that. The FFM API (`MemorySegment`) gives Java code a
typed, bounds-checked view directly into the OS mmap region. Decoding reads bytes directly
from that view with no copies, no intermediate Arrow format, and no boundary crossings.
The JIT sees the full decode path as ordinary Java bytecode.

### Design principles

- **Behavioral parity with the Rust reference**: what it writes, what it accepts on read, and how
  its compressor picks encodings. A size or speed win is never a reason to diverge.
- **Zero-copy everywhere** via FFM `MemorySegment`.
- **No JNI, no `sun.misc.Unsafe`** ([FFM vs Unsafe](https://inside.java/2025/06/12/ffm-vs-unsafe/)).
- **Make the JIT happy**: constant layouts, predictable strides, no virtual dispatch or modulo in hot
  loops, so C2 auto-vectorizes them. The incubating Vector API is an opt-in with the same results.
- **Untrusted input is rejected, never crashes**: every malformed file fails with `VortexException`.
- **Rigorous testing**: unit, property-based, mutation, fuzzing and cross-checks against vortex-jni —
  see [testing strategy](testing.md).

---

## File layout

A Vortex file is written front-to-back: buffers first, then metadata blobs, then a small
self-describing tail. A reader bootstraps from the last 8 bytes — no scanning required.

```
 byte 0
 ┌──────────────────────────────────────────────┐
 │  "VTXF"     (4 bytes)                        │  ← leading magic, as Rust writes it.
 ├──────────────────────────────────────────────┤
 │  Buffer 0   (encoded segment)                │  ← column data, coalesced
 │  Buffer 1   (encoded segment)                │    into ~1 MB chunks per column.
 │  ...                                         │    Each starts on its largest buffer
 │                                              │    alignment (at least 8).
 │  Buffer N-1 (encoded segment)                │
 ├──────────────────────────────────────────────┤
 │  Footer    (FlatBuffer)                      │  ← SegmentSpec[]: (offset,length)
 │                                              │    for every buffer above; the
 │                                              │    encoding ids the editions allow,
 │                                              │    sorted, as Rust seeds them.
 ├──────────────────────────────────────────────┤
 │  DType     (Protobuf)                        │  ← schema: column names + types.
 ├──────────────────────────────────────────────┤
 │  Layout    (FlatBuffer)                      │  ← tree of Flat / Chunked /
 │                                              │    Zoned / Struct / Dict nodes;
 │                                              │    leaves point into Footer's
 │                                              │    SegmentSpec[] by index.
 ├──────────────────────────────────────────────┤
 │  Statistics (FlatBuffer)                     │  ← min/max/sum/null count per
 │                                              │    top-level column.
 ├──────────────────────────────────────────────┤
 │  Postscript (FlatBuffer)                     │  ← (offset,length) of Footer,
 │                                              │    DType, Layout, Statistics.
 ├──────────────────────────────────────────────┤
 │  Trailer   (8 bytes, little-endian)          │
 │    u16 version │ u16 postscriptLen │ "VTXF"  │  ← magic confirms file type;
 └──────────────────────────────────────────────┘     postscriptLen locates Postscript.
                                                EOF
```

Bootstrap sequence on open:

1. `mmap` whole file into one `MemorySegment`.
2. Read last 8 bytes → check `VTXF` magic, read `postscriptLen`.
3. Postscript sits at `EOF - 8 - postscriptLen`; parse it to get offsets of Footer, DType, Layout.
4. Parse Footer (segment table), DType (schema), Layout (tree).
5. Scans resolve Layout leaves to `SegmentSpec` → slice the mmap region zero-copy.

### Layout nodes

Every `Layout` node carries five fields: `encodingId`, `rowCount`, `metadata` (opaque
bytes for the node type), `children` (sub-layouts), `segments` (indices into the
file-level `SegmentSpec[]` table). Five node types exist today:

| ID              | Constant  | Children  | Role |
|-----------------|-----------|-----------|------|
| `vortex.struct` | `STRUCT`  | N         | Row type. One child per column. Root of every file. |
| `vortex.stats`  | `ZONED`   | 1         | Wraps a child layout and carries a per-zone stats table as a zone map. The legacy `vortex.stats` form declares its columns with a `Stat` bitset; the Rust >= 0.76 `vortex.zoned` form declares them with an aggregate-spec list, adding `sum`/`null_count` alongside `min`/`max`. Pruned at scan time when the filter predicate falls outside `[min, max]`. |
| `vortex.chunked`| `CHUNKED` | M (+1)    | Row-group sequence. Optional stats child at index 0 when `metadata[0] == 1` (per-chunk stats sidecar); remaining children are the data chunks. |
| `vortex.dict`   | `DICT`    | 2         | Dictionary-encoded leaf. `children[0]` = values layout, `children[1]` = codes layout. `metadata` holds the codes `PType` (varint, proto field 1). Decoder gathers values by code. |
| `vortex.flat`   | `FLAT`    | 0         | Leaf. References one `SegmentSpec` via `segments[0]`. Decoded by the encoding named in the segment's `arraySpec`, not by `encodingId` itself — see below. |

### Layout vs. array encoding

Two encoding-ID namespaces, easy to confuse:

- **Layout encoding** — node type in the layout tree (`vortex.flat`, `vortex.chunked`,
  `vortex.struct`, `vortex.stats`, `vortex.dict`). Tells the reader *how to navigate*.
- **Array encoding** — bytes-on-disk codec (`vortex.primitive`, `fastlanes.bitpacked`,
  `vortex.alp`, `vortex.alp_rd`, `vortex.for`, `vortex.runend`, `vortex.varbin`,
  `vortex.bool`, `vortex.constant`, `pco`, `zstd`, `fsst`, …). Tells the reader
  *how to decode the bytes* a `Flat` leaf points at.

A `Flat` leaf's `segments[0]` resolves to a `SegmentSpec` (offset + length in the file)
plus an `ArraySpec` (the array-encoding ID + child segment indices for cascaded codecs).
`ReadRegistry` looks up the array encoding and calls `decode(DecodeContext)`.

### Typical trees

Plain primitive column (e.g. `Int64`, single chunk):

```
 Struct
   └─ Zoned(stats)
        └─ Chunked              ← rowCount = total rows; one Flat per chunk
             ├─ Flat → SegmentSpec → fastlanes.bitpacked
             ├─ Flat → SegmentSpec → fastlanes.bitpacked
             └─ ...
```

Low-cardinality string column with dict layout:

```
 Struct
   └─ Zoned(stats)
        └─ Chunked
             └─ Dict
                  ├─ values:  Flat → SegmentSpec → vortex.varbin   (the unique strings)
                  └─ codes:   Flat → SegmentSpec → fastlanes.bitpacked  (one code per row)
```

### Map column layout

`vortex.map` (`DType.Map`) is a good illustration of how an array encoding's own children
cascade below a single `Flat` leaf — unlike the plain-primitive and dict examples above, its
tree has real depth. Logically, a map column stores a variable-length list of `{key, value}`
entries per row; physically, that's exactly a `ListView<Struct{key, value}>` wearing a
`vortex.map` label:

```
 Flat → SegmentSpec → vortex.map            (0 buffers, no metadata — 1 child: entries)
          └─ entries: vortex.listview       (must be a *bare* listview — see below)
               ├─ elements: vortex.struct   (non-nullable {key, value} entry structs)
               │    ├─ "key":   vortex.varbin | vortex.dict | ...  (any encoding accepting keyType)
               │    └─ "value": any encoding accepting valueType, its validity in it when nullable
               ├─ offsets: fastlanes.bitpacked | ...  (narrowed ints, one per map row — start index into elements)
               ├─ sizes:   fastlanes.bitpacked | ...  (narrowed ints, one per map row — entry count)
               └─ [validity: vortex.bool | ...]       (present only when the map itself is nullable)
```

`vortex.map` itself carries zero buffers and no metadata — every bit of information about a
map column lives either in its `DType.Map(keyType, valueType, keysSorted, nullable)` schema
(a schema-only producer assertion for `keysSorted`, never checked against the data) or in the
single `entries` child.

**Two independent nullability slots, easy to conflate:**

- **A null *map row*** (`DType.Map(..., nullable=true)`) has no representation on the
  `vortex.map` node at all — it's delegated entirely to the `entries` child's own validity,
  carried in `vortex.listview`'s optional fourth child slot (a compressed bitmap). This is
  why `entries` must be a *bare* `vortex.listview`, never wrapped in a `vortex.masked` — a
  masked wrapper would give a nullable map two different on-disk representations for the same
  logical value, so both the Rust reference and vortex-java reject it. A nullable list or list
  view column carries its validity the same way, as its own last child.
- **A null *entry value*** (`DType.Map(key, value.asNullable(), ...)`, e.g. `{a: 1, b: null}`
  inside an otherwise-present map row) is a completely different bit: it rides the entry
  struct's own `value` field validity — kept by the encoding of a primitive value and wrapped in
  `vortex.masked` otherwise, exactly like a nullable field anywhere else inside a `vortex.struct`. It has nothing to do with the map row
  being present or absent.

See [how-to.md#write-and-read-a-map-column](how-to.md#write-and-read-a-map-column) for the
write/read Java API this shape maps to, and `docs/reference.md#core-types` for `DType.Map`'s
field list.

### Pruning by zone maps

The zoned layout (`vortex.zoned`, legacy `vortex.stats`) is the pruning hook. At scan time,
when `ScanOptions` carries a predicate, the reader walks `Zoned` nodes first: it reads the
per-zone stats table (one zone per 8192 rows for `vortex.zoned`), drops chunks whose overlapping
zones' `[min, max]` cannot satisfy the predicate, and only opens segments for survivors. Smaller chunks (default 131 072 rows) →
finer-grained pruning than Parquet's row-group granularity (typically 1 M rows).

When `WriteOptions.enableZoneMaps` is false, the writer omits the wrapping `Zoned` node
and the chunk-0 stats child — the tree collapses to `Struct → Chunked → [Flat …]`.

---

## Memory model

`VortexReader` memory-maps the entire file into one `MemorySegment` (confined `Arena`).
Decoded `Array` buffers returned during a scan are zero-copy slices of that segment —
or of a per-chunk arena allocated for decode output. Close the reader to release
the mapped region.

Which of the two a column lands in depends on its **encoding**, not its layout: a plain primitive
column is a view of the mapping, a bit-packed, frame-of-reference or ALP one is decoded into the
chunk's arena, and the same column can switch between them from one chunk to the next. Both arenas
are confined: the mapping to the thread that opened the reader, a chunk's arena to the thread that
scanned it.

### Caller-owned arenas (zero-copy integration)

An engine that builds its own vectors over vortex-java's memory (a Trino `Block`, an Arrow buffer)
needs one lifetime for all of it, readable from its own threads. Both arenas can be the caller's
(#769):

```java
try (Arena split = Arena.ofShared();
     VortexReader reader = VortexReader.open(path, split);
     ScanIterator chunks = reader.scan(ScanOptions.columns(TS, VALUE).withArena(split))) {
    while (chunks.hasNext()) {
        try (Chunk chunk = chunks.next()) {
            MemorySegment ts = chunk.column(TS).materialize(split); // a view or decoded: either way
            engine.add(ts);                                         // valid, from any thread
        }
    }
}                                                                   // until the split arena closes
```

With both set, **every segment `Array#materialize` returns stays valid, from any thread, until the
caller closes the arena**, whichever encoding produced it. In exchange:

- **Nothing is freed per chunk**: decoded buffers pile up until the arena closes, so scope one to a
  unit of work (a split, a page), not to a long-lived reader. A filtered scan holds more than it
  returns: it decodes each candidate chunk's columns to test them, keeps them even for a chunk with
  no match, and copies the matching rows on top.
- **A failed open stays mapped**: a file that is not valid Vortex is mapped into the arena before it
  is rejected, and stays mapped until the arena closes (the file descriptor is released).
- **Closing a shared arena synchronizes with every thread**: close one per split, never per chunk or
  per query.
- **Both settings are needed**: with only the mapping arena, decoded buffers still die at
  `chunk.close()`; with only the decode arena, views of the file stay confined to the reader.
- The `ScanIterator` and its chunks still belong to the scanning thread; only the memory is shared.

A shared mapping costs a little on reads (0 to 6% on a full scan); the default, confined path is
unchanged.

### Per-chunk lifetime: `Chunk implements AutoCloseable`

`ScanIterator` implements `Iterator<Chunk>`. Each `Chunk` owns a confined `Arena`
that holds its decoded columnar buffers; calling `chunk.close()` releases the arena
(unless the scan decodes into a caller-owned arena, above, which `close()` leaves alone).
The idiomatic pattern is nested try-with-resources:

```java
try (var reader = VortexReader.open(path);
     var iter   = reader.scan(opts)) {           // releases iterator state
    while (iter.hasNext()) {
        try (Chunk chunk = iter.next()) {        // releases this chunk's arena
            // use chunk.column(...) — refs are valid only inside this block
        }
    }
}
```

Calling `iter.next()` while a previous chunk is still open throws
`IllegalStateException` — the API refuses to silently invalidate live references.
After `chunk.close()`, touching any previously-returned `Array` raises FFM's scope
check (`IllegalStateException` from `MemorySegment`), not undefined behavior.

For bulk consumption with auto-close per element, `ScanIterator` overrides the standard
`Iterator.forEachRemaining`:

```java
try (var iter = reader.scan(opts)) {
    iter.forEachRemaining(c -> sum += c.column(ColumnName.of("price")).fold(0.0, Double::sum));
}
```

For the reader / scan method signatures, see [reference.md#reader-api](reference.md#reader-api).

---

## Architecture

How the modules fit together, and what a read and a write do inside them.

### Module dependency graph

```
         ┌──────────────────────────────────────────┐
         │                  core                    │
         │  DType · EncodingId · LayoutId           │
         │  proto/fbs generated sources             │
         └──────────┬─────────────────┬─────────────┘
                    │                 │
          ┌─────────▼──────┐  ┌───────▼─────────────┐
          │     reader     │  │       writer        │
          │  VortexReader  │  │    VortexWriter     │
          │  ScanIterator  │  │  CascadingCompressor│
          └──┬─────────────┘  └───────┬─────────────┘
             │    ┌───────────────────┘
             │    │
     ┌───────▼────▼──┐   ┌──────────┐   ┌───────────────┐
     │  integration  │   │ parquet  │   │      csv      │
     │  (Rust oracle │   │          │   │               │
     │   for tests)  │   └────┬─────┘   └───────┬───────┘
     └───────────────┘        │                 │
                              └────────┬────────┘
                                       ▼
                               ┌───────────────┐
                               │      cli      │
                               │  fat jar      │
                               └───────────────┘
```

`performance` depends on `reader` + `writer` but is omitted for clarity, as are the
supporting/tooling modules `fsst` (standalone dependency of `reader`/`writer`), `inspector`,
`calcite`, `jdbc`, `bom`, `fuzz`, `fbs-gen`, and `proto-gen`.

### Read path

```
VortexReader.open(path)
  ├─ mmap entire file → MemorySegment (confined Arena)
  ├─ parse 8-byte trailer at EOF  →  version · postscriptLen · magic (VTXF)
  ├─ parse Postscript (FlatBuffer) → offsets to Footer / DType / Layout blobs
  ├─ parse Footer    (FlatBuffer) → SegmentSpec[] (offset+length per buffer)
  ├─ parse DType     (Protobuf)   → column names + types
  └─ parse Layout    (FlatBuffer) → tree of Flat/Chunked/Zoned/Struct nodes

vortexReader.scan(opts) → ScanIterator
  └─ pre-index Flat nodes into ChunkSpec[] — one entry per row group per column

ScanIterator.next() → Chunk (per row-group, AutoCloseable; owns its own Arena)
  └─ decodeLayout(layout, dtype, chunk.arena)
       ├─ Flat   → slice MemorySegment from mmap region
       │           └─ SerializedArrayDecoder.decode(seg, …)
       │                └─ ReadRegistry → EncodingDecoder.decode(DecodeContext)  →  Array (zero-copy)
       ├─ Chunked → collect Flat children, decode each, concatenate buffers
       ├─ Zoned   → skip zone-map metadata, recurse into child layout
       └─ Dict    → decode values layout + codes layout separately, then expand
```

Decoded `Array` buffers are either zero-copy slices of the mmap'd `MemorySegment`
or allocations in the chunk's own `Arena`. `chunk.close()` releases that arena —
after which any reference into it raises FFM's scope check.

### How `ReadRegistry` resolves encodings

`ReadRegistry.loadAll()` registers all built-in `EncodingDecoder` implementations. Each
decoder declares its identity via `encodingId()`. At decode time the registry maps the typed
id from the array node to the right `EncodingDecoder` instance and calls `decode(DecodeContext)`.

Custom decoders can be added at build time: `ReadRegistry.builder().registerDefaults().register(myDecoder).build()`.
Files with unrecognized IDs throw `VortexException` unless the builder enabled `allowUnknown()`.

For the testing strategy (unit vs. integration vs. mutation layers, the Rust oracle, and
concrete bugs it caught), see [testing.md](testing.md).

### Write path

```
VortexWriter.create(channel, schema, opts)

writer.writeChunk(c -> c.put(column, data[]).put(...))
  └─ per column:
       CascadingCompressor.compress(dtype, values)
         ├─ try structural encodings in order: Dict → RunEnd → RLE → Constant → …
         │   each may wrap a child (Dict codes → BitPacked, Dict values → FSST, …)
         └─ apply codec layer: ALP / BitPacked / FOR / Pco / Zstd / …
       → EncodeResult (EncodeNode tree + buffer list)
  └─ write buffers to FileChannel, record SegmentSpec (offset + length)
  └─ record Layout node (encoding ID + rowCount + segment index)

writer.finish()  (or close())  → WriteSummary: file size, rows, per-column size + stats
  └─ write DType blob  (FlatBuffer)
  └─ write Footer blob (FlatBuffer) → SegmentSpec[] + ArraySpec[]
  └─ write Layout blob (FlatBuffer) → Struct → Zoned(Stats) → Chunked → [Flat …]
  └─ write Statistics  (FlatBuffer) → per-column min/max/sum/null count, folded per batch
  └─ write Postscript  (FlatBuffer) → blob offsets + lengths
  └─ write 8-byte trailer           → version · postscriptLen · magic (VTXF)
```

`CascadingCompressor`'s philosophy — chain multiple lightweight, random-access-preserving
encodings and re-evaluate each child array independently, rather than picking one heavyweight
codec up front — follows [BtrBlocks](https://vortex.dev/blog/btrblocks-compressor), the design
the Rust reference's own compressor is built on.

### Why ZstdEncoding is excluded from the numeric cascade

Adding `ZstdEncoding` to `CASCADE_CODECS` improves file size (50 MB → 43 MB) because
Zstd out-compresses ALP on some F64 columns. But ZSTD decompression is an order of
magnitude slower than ALP reconstruction or bitpack unpack: single-column read throughput
collapses from 235 to 40 ops/s (6×), falling below Parquet batch (166.5 ops/s).

The smaller file is not worth the read regression. `ZstdEncoding` is retained in the
codec registry for `Utf8`/`Binary` columns where no faster structural alternative exists,
but it is not a candidate in the numeric cascade by default. `WriteOptions#withCompact` opts
into Rust's compact preset instead: Zstandard competes for strings and binary, and Pco (not Zstandard)
for integers and floats, trading read speed for size.

---

## Vortex vs Parquet

Both are columnar formats for analytics workloads. The right choice depends on your
constraints.

### Format model

| Aspect | Parquet | Vortex |
|---|---|---|
| Encoding model | Fixed set: RLE, delta, dictionary, bit-packing | Pluggable tree — any encoding wraps any other |
| Layout unit | Row group → column chunk → page | Struct → Zoned(Stats) → Chunked → Flat |
| Random access | Must decode the entire page containing row N | O(1) for fixed-width encodings (ALP, BitPacked) |
| Statistics | Row-group min/max stored in footer | Per-chunk zone maps as a first-class layout node (Zoned) |
| Schema format | Thrift | FlatBuffer + Protobuf |
| Nullability | Definition levels (RLE-encoded per row) | Validity bitmap as a child encoding |
| Nested types | Repetition + definition levels | Recursive DType tree |

### Format-level advantages

**O(1) random access within a column.**
Fixed-width encodings (ALP, BitPacked) make row N directly addressable:
`byte_offset = column_base + N * fixed_bits / 8`. Reading row 5 000 000 does not
require scanning or decompressing rows 0–4 999 999. The OS pages in only the
memory-mapped region that is actually touched, so filtered scans that skip
large ranges pay nothing for the skipped bytes. Variable-width encodings (RLE,
RunEnd) are not O(1), but they encode low-cardinality columns where the run table
is tiny and the scan is over a handful of entries, not individual rows.

**mmap zero-copy.**
Vortex reads directly from the mmap'd `MemorySegment` — the file bytes _are_ the decode
input, no intermediate copies. Hardwood reads into internal page buffers and materializes
values before batch hand-off. Parquet also pays per-page framing overhead: RLE-encoded
definition/repetition levels, page header parsing, optional dictionary decode. Vortex's
layout is a flat array of encoded values with no per-row framing.

**Typed scatter instead of per-element copy.**
`DictEncoding` expansion uses `getAtIndex`/`setAtIndex` with loop-unswitched elemSize —
a single typed load + store per row, not a `MemorySegment.copy` per element.

```
Hardwood parquetRead (per 3 M rows)       Vortex vortexRead (per 3 M rows)
────────────────────────────────────      ──────────────────────────────────
47.6 MB on disk                           40.8 MB on disk
+ page header parse × N pages             + ALP decode (branch-free ×/+)
+ definition-level RLE decode × 3 M rows  + fold() tight loop, no dispatch
```

### Performance (read)

See the [benchmark tables](#parquet-vs-vortex-read--nyc-yellow-taxi-2024-01-3-m-rows-19-columns) for
the numbers. Summary:

- **Single-column scan**: 1.27× faster than Parquet batch on one thread. Hardwood's default decode
  pool is ahead on wall time by running on several cores; Vortex scans on one.
- **Multi-column scan**: 1.05× faster than Parquet batch on one thread, on two nullable taxi columns:
  one a global dictionary, on by default
  ([ADR 0021](../adr/0021-cardinality-bounded-global-dict-buffering.md)), the other ALP or a
  dictionary per chunk. Hardwood's default pool is again ahead on wall time, on more cores.
- **Filtered scan (zone-map pruning)**: Vortex skips entire chunks when the Zoned
  min/max rules out a predicate. Parquet does the same at row-group granularity, but
  Vortex chunks are smaller (131 072 rows vs Parquet's typical 1 M row groups), so
  pruning is finer-grained.

### Ecosystem maturity

| | Parquet | Vortex |
|---|---|---|
| Tooling | Ubiquitous: Spark, DuckDB, pandas, Arrow, Hive, … | Early-stage — fewer readers outside the Rust impl |
| Spec | [Apache Parquet format spec](https://parquet.apache.org/docs/file-format/) | Rust reference implementation is the ground truth |
| Write maturity | Stable, battle-tested | Alpha — APIs will change |
| JVM library size | Parquet-mr: ~10 MB + transitive deps | vortex-java: ~800 KB, zero native deps; vortex-jni: 75 MB + Arrow/Netty/Guava |

### When to choose Vortex

- You control both writer and reader (no third-party tooling needed)
- You need sub-page random access or finer-grained zone-map pruning
- You want a zero-JNI, zero-Unsafe JVM library with no native artifacts to manage
- You are building an analytics engine and want a pluggable encoding layer

### When to stick with Parquet

- You need broad tool support: Parquet is read almost everywhere (Spark, pandas, Hive, …), Vortex by
  a few (the Rust and Python libraries, DuckDB through its extension, this library)
- You cannot use an alpha-stability API
- Your workload is write-heavy and file-size efficiency is more important than read speed

---

## Benchmarks

JMH throughput (ops/s = full-file scans or writes per second). Higher is better. Re-measured
2026-12-09 against vortex-jni 0.96.0, after the vectorized write statistics and the dictionary
gather on read: the OHLC, big-file and Parquet suites and the TPC-DS `store_sales` scan. The other
real-file scans are from 2026-10-09 (`73bf8026`, after the sequential decode work, #497–#502) and
were not re-measured.

**Environment:** Apple M5 Max (Mac Studio), Homebrew OpenJDK 25.0.5.1. Reads 3 forks (`-f 3`),
writes 5 forks (`-f 5`): the cascading write varies ~±5% from fork to fork, so fewer forks cannot
resolve it. Each suite ran on its own. Earlier snapshots ran on an M5 laptop, so compare across
dates with care.

### Real files — full scans of every column (`RealFileScanBenchmark`)

Raincloud corpus files (written by Rust through Python `vortex-data`, see
`scripts/hydrate-raincloud-corpus.sh`) plus the Java-written NYC taxi file, every column of every
chunk materialized. "Before" is `main` at the start of the read work (`b0d75ba4`); the gains come
from decoding run-end, sparse, dictionary and date-time-parts columns sequentially as Rust does
instead of a binary search per row (#497), OnPair's 16-byte over-copy (#498), bool bitmaps 8 rows
per step (#499), frame-of-reference added in place (#500) and zero-copy scan windows (#502).
2 forks per file; green taxi 2025 swings ±4–8 between forks. Re-measured 2026-12-09, `store_sales`
scans 11.41 ± 0.01 times per second (12.0× the "before"), up from 9.15 the same day once run-end
columns fill a run at a time and nullable dictionaries combine their validity bitmaps a byte at a
time.

| File                                  | Before (scans/s) | Now (scans/s) | Speedup |
|---------------------------------------|------------------|---------------|---------|
| TPC-DS `store_sales` (sf1)            | 0.95             | 6.77 ± 0.54   | 7.1×    |
| NYC taxi 2024-01 (Java-written)       | 1.07             | 8.55 ± 2.15   | 8.0×    |
| IMDB `title`                          | 4.38             | 22.48 ± 1.43  | 5.1×    |
| green taxi 2025                       | 11.6             | ~33           | 2.8×    |
| BI `corporations`                     | 8.37             | 22.76 ± 1.01  | 2.7×    |
| Appian `order`                        | 7.41             | 18.52 ± 0.05  | 2.5×    |
| TPC-H `orders` (sf1)                  | 71.1             | 97.63 ± 5.50  | 1.4×    |

### OHLC read — 10 M rows (Rust-written file, single-column projection)

| Benchmark                        | vortex-java (ops/s) | vortex-jni (ops/s) | Speedup  |
|----------------------------------|---------------------|--------------------|----------|
| close (F64/ALP)                  | 86.0 ± 0.2          | 55.6 ± 0.2         | **1.5×** |
| volume (I64/bitpacked)           | 114.8 ± 0.2         | 56.8 ± 0.1         | **2.0×** |
| symbol (Utf8)                    | 106.9 ± 0.3         | 15.2 ± 0.1         | **7.0×** |
| cascading (Java-written, volume) | 114.9 ± 0.3         | n/a                | —        |

vortex-jni reads are 2–7× faster than in the 2026-07 snapshot (vortex-jni 0.79: `close` 8.1,
`volume` 8.2, `symbol` 9.6 ops/s). These are single numeric or string columns, which the
real-file work above barely touches. Earlier snapshots under-reported `symbol` (68.8 ops/s in
October): the benchmark wrote its Java cascading file in the same JVM before every read, and the
writer's use of the shared memory-segment code skewed the JIT's profiles; only `cascading` writes
it now.

### OHLC write — 10 M rows

Both writers start from the same plain Java arrays. vortex-jni accepts only Arrow batches, so
its number includes converting each batch to Arrow vectors (~280 ms per write), as any Java
caller of vortex-jni pays; vortex-jni documents no faster path (#477).

| Benchmark                               | vortex-java (ops/s) | vortex-jni (ops/s) | Ratio |
|-----------------------------------------|---------------------|--------------------|-------|
| write, cascading depth 3 (`defaults()`) | 1.260 ± 0.002       | 1.307 ± 0.001      | 0.96× |

| vortex-java cascade depth | ops/s         | Output (bytes) |
|---------------------------|---------------|----------------|
| 0 (first match)           | 2.952 ± 0.006 | 441,573,070    |
| 1                         | 1.262 ± 0.011 | 58,656,446     |
| 2                         | 1.264 ± 0.010 | 57,546,590     |
| 3 (default, Rust's)       | 1.260 ± 0.002 | 57,546,590     |

| Output (bytes)          | vortex-java | vortex-jni |
|-------------------------|-------------|------------|
| OHLC 10 M rows          | 57,546,590  | 57,547,976 |
| NYC taxi 2024-01 (2.96 M rows, 19 cols, 2026-10-09) | 42,338,902 | 44,463,892 |

vortex-jni writes 1.5× faster than in the 2026-10-09 snapshot (0.853 ops/s on vortex-jni 0.86.1,
Arrow conversion included) and is now slightly ahead of vortex-java's single-threaded writer; Rust
overlaps part of its compression on runtime threads, and Java's writer can too with
`WriteOptions#withExecutor` (#474). The two OHLC files are now within 1.4 KB of each other, and
depth 1 compresses nearly as well as depth 3 (2% larger, against 29% in October), so depths 1–3
write at the same speed. The vectorized zone and bit-packing statistics took the default write
from 1.167 to 1.260 ops/s (+8%).

How it got here — porting the Rust compressor's decisions rather than tuning Java's own:
2026-10-08 `main` wrote 0.433 ops/s and 6.9 GB allocated per write; #464–#469 brought it to
0.881 ops/s and 2.5 GB. The large steps were Rust's verdict pass inside sample estimation plus
its run-length skips (#465: +36%), its stats-only estimates for FoR / integer Dict (#466:
+22%), and the `alp` crate's 64-value exponent search (#469: +15%). The same ports took the
taxi file from 59.9 MB to 42.3 MB, mostly `tip_amount` (20.2 → 4.6 MB): Rust's bit-packing
verdict skips arrays with a negative minimum, which 1024-row samples of rare negative tips
had hidden.

### Big-file scan — 100 M rows × 4 I64 columns, ~3 GB (Rust-written file, all columns)

| Benchmark | vortex-java (ops/s) | vortex-jni (ops/s) | Speedup  |
|-----------|---------------------|--------------------|----------|
| scan      | 19.3 ± 0.1          | 6.4 ± 0.0          | **3.0×** |

### Parquet vs Vortex read — NYC Yellow Taxi 2024-01, 3 M rows, 19 columns

Both formats store all 19 columns; projection happens at read time. 3 warmup × 3 s,
5 measurement × 5 s, 3 forks.

Three Parquet variants are measured to isolate format cost from API overhead and threading:

- **batch**: Hardwood's `ColumnReader.nextBatch()` + loop over `getDoubles()`/`getInts()` arrays, on
  Hardwood's default decode pool, which is sized to the machine
- **batch, 1 thread**: the same loop with a one-thread pool (`HardwoodContext.create(1)`). The Vortex
  reads scan on the calling thread, so this is the like-for-like comparison
- **row-by-row**: Hardwood's `RowReader.next()` + `getDouble("col")` per row — measures the full row-cursor overhead on top of
  format decode

Measured 2026-12-09 on an Apple M5 Max (18 cores), JDK 25.0.5.1, Hardwood 1.1.0.Beta2.

| Benchmark                                                                | ops/s        | vs Parquet batch, 1 thread |
|--------------------------------------------------------------------------|--------------|----------------------------|
| `parquetRead` — batch, 1 col (`trip_distance`)                           | 378.6 ± 1.3  | 1.68×                      |
| `parquetReadSingleThread` — batch, 1 thread, 1 col                       | 225.4 ± 0.5  | baseline                   |
| `parquetReadRowByRow` — row cursor, 1 col                                | 161.9 ± 0.4  | 0.72×                      |
| `vortexRead` — 1 col (`trip_distance`)                                   | 286.5 ± 3.6  | **1.27×**                  |
| `parquetReadMultiColumn` — batch, 2 cols (`fare_amount`, `PULocationID`) | 324.3 ± 1.3  | 2.31×                      |
| `parquetReadMultiColumnSingleThread` — batch, 1 thread, 2 cols           | 140.5 ± 0.2  | baseline                   |
| `parquetReadMultiColumnRowByRow` — row cursor, 2 cols                    | 103.6 ± 0.2  | 0.74×                      |
| `vortexReadMultiColumn` — 2 cols                                         | 147.2 ± 0.3  | **1.05×**                  |

`vortexReadMultiColumn` was 191.9 ops/s on 2026-10-30. The writer now picks `fare_amount`'s
encodings as Rust does, a dictionary over ALP in some chunks, which decode slower than plain ALP;
gathering dictionary values in one specialized loop took it from 107.7 back to 147.2 ops/s.

On its default pool Hardwood is ahead on wall time by using more cores: on 2026-10-30, per scan it
spent 8.5 ms of CPU on one column and 15.8 ms on two, against Vortex's 3.8 ms and 6.2 ms (process
CPU time, outside JMH). Even with a one-thread pool it keeps about 1.5 cores busy, the calling thread
consuming batches while the worker decodes the next. Both Vortex columns are nullable, read as a `MaskedArray` whose values
the benchmark folds: `PULocationID` as a global dictionary of 260 values, `fare_amount` as ALP or a
dictionary per 131 072-row chunk.

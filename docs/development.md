# Development guide

Reference for working on vortex-java itself: the module map, the full command list, test tags,
fuzzing, the code generators, file-format internals, and how to add an encoding or an extension
type. The rules every change follows are in [AGENTS.md](../AGENTS.md); the testing strategy is in
[testing.md](testing.md).

## Module structure

```
fsst    — io.github.dfa1.vortex.fsst: standalone FSST (Fast Static Symbol Table) string
          compression algorithm — Symbol, Compressor/CompressorBuilder, Decompressor/Matcher.
          Zero dependency on core/reader/writer/FFM-wire-concerns beyond the JDK's own
          java.lang.foreign; writer/reader depend on it, not the other way around.
core    — everything lives under `io.github.dfa1.vortex.core.*`:
          core.model    DType, DTypes, PType, TimeUnit, EncodingId, LayoutId, ColumnName, ExtensionId, TimeDtype, TimestampDtype, DurationDtype,
                        ExtensionMetadata, OpaqueMetadata, TimeUnitMetadata, TimestampMetadata,
                        EditionId, Edition, EditionFamily, Editions, ArrayStats
          core.io       IoBounds, PTypeIO, VortexFormat, MemorySize
          core.error    VortexException
          core.jfr      JFR events (FileOpened, HttpRange, SegmentDecoded, SegmentEncoded, ChunkFilter, Compress, Candidate, Winner, …)
          core.compute  FastLanes, PrimitiveArrays, Utf8Order, Utf8Validation
          core.simd     SimdOperations (kernels shared by reader+writer, all eleven ptypes),
                        AutoVectorizedSimdOperations (C2-shaped loops, the Rust-parity default),
                        VectorApiSimdOperations (opt-in via --add-modules jdk.incubator.vector; Rust-parity results,
                        see docs/compatibility.md), SimdOperationsSupport#preferred() (picks one)
          core.fbs / core.proto — generated wire codecs + their runtimes
reader  — VortexReader, VortexHttpReader, VortexHandle, ReadRegistry, Chunk, ArrayStatsParser, Zone,
          ScanOptions, ScanFilter; file internals (Footer, Trailer, PostscriptParser, …)
          reader.array  — Array + all subtypes (decode outputs)
          reader.decode — EncodingDecoder, DecodeContext, ArrayNode + *EncodingDecoder impls
          reader.extension — ExtensionDecoder + Date/Time/Timestamp/Uuid impls
          reader.layout — Layout, LayoutDecoder, LayoutDecodeContext, LayoutRegistry
          + built-in *LayoutDecoder impls, ZonedStatsSchema
writer  — VortexWriter, WriteSummary, WriteRegistry, WriteOptions, ColumnEncoding, ExtensionEncoder
          VortexWriter orchestrates package-private parts (one concern each):
            SegmentEncoder   — picks and runs encoders; immutable, the only state executor tasks touch
            SegmentSink      — ordered segment writes to the channel, footer, postscript, trailer
            LayoutTree       — the layout tree + footer layout_specs; the only place FbsLayout is built
            GlobalDictWriter — global dictionary columns: detect, buffer, demote, flush
            ZoneMapWriter    — zone maps (vortex.zoned, legacy vortex.stats)
          writer.encode — EncodingEncoder, EncodeContext, EncodeResult, EncodedBuffer, NullableData,
          RowCount (`RowCount.of(data)`: rows of any column carrier — never re-implement it)
          + *EncodingEncoder impls,
          extension encoders
csv, parquet, jdbc — import/export between Vortex files and CSV, Parquet, and JDBC sources
          (`jdbc` is the JDBC *import*; it is not the `jdbc:vortex:` driver)
arrow   — Vortex↔Apache Arrow: `ArrowExport` (schema, one chunk, or a scan as an `ArrowReader`, to the
          default types or a caller's target schema) and
          `ArrowImport` (batches or a stream through `VortexWriter`), Rust `vortex-arrow`'s mappings;
          depends on `reader` + `writer` + `arrow-vector`, and Arrow needs
          `--add-opens java.base/java.nio=ALL-UNNAMED`
calcite — Apache Calcite SQL adapter over `.vortex` files (`VortexCalcite`, `VortexSchemaFactory`)
          with projection, filter, aggregate, sort and group push-down
jdbc-driver — `jdbc:vortex:<dir>` JDBC driver (`VortexDriver`) over `calcite`, shipped as one
          self-contained `-all` jar for SQL tools, attached to the GitHub release
cli, inspector — command-line tool and the structural file-tree model it renders
bom     — Bill of Materials for consistent versions
fbs-gen, proto-gen — build-time generators for `core.fbs` / `core.proto` (not published)
integration, fuzz, performance, demo/* — vortex-jni interop tests, Jazzer targets, JMH
          benchmarks, examples (not published)
```

## Commands

```bash
./mvnw verify                              # build all
./mvnw verify -DskipTests                  # build, no tests
./mvnw test                                # unit only (excludes *IntegrationTest)
./mvnw test -pl reader -am                 # one module (-am: sibling jars are never installed)
./mvnw test -pl reader -am -Dtest=MyTest -Dsurefire.failIfNoSpecifiedTests=false     # one class
./mvnw test -pl reader -am -Dtest=MyTest#m -Dsurefire.failIfNoSpecifiedTests=false  # one method
./mvnw verify -pl integration -am          # integration (failsafe, NOT surefire)
./mvnw verify -pl integration -am -Dit.test="RustWritesJavaReadsIntegrationTest#method"
./bench JavaVsJniReadBenchmark.javaReadVolume   # benchmark — always ClassName.methodName filter
scripts/simd-benchmark.sh                  # auto-vectorized vs Vector API kernels, table of speedups (also a CI job)
INSTRUCTIVE_HOME=... scripts/instructive.sh <file.vortex>   # instruction-level profile of a full scan: hot loops, what the JIT left in them (docs/testing.md)
scripts/hydrate-raincloud-corpus.sh --max-mb 200   # hydrate real-world conformance corpus (#205), then:
./mvnw verify -pl integration -am -Dvortex.it.excludedGroups= -Dit.test="RaincloudConformanceIntegrationTest"   # every value against the dataset's parquet sibling
./mvnw verify -pl integration -am -Dvortex.it.excludedGroups= -Dit.test="RaincloudArrowOracleIntegrationTest"   # every read against vortex-jni through Arrow (#824)
./mvnw verify -pl integration -am -Dit.test="RustSqlLogicTestIntegrationTest"   # Rust's vortex-sqllogictest corpus through Calcite, java and jni writers (#893)
java --add-opens java.base/java.nio=ALL-UNNAMED -cp "$(cat integration/target/test-classpath.txt)" scripts/RaincloudCompare.java [slug ...]  # size/speed vs Rust and vortex-jni per slug (classpath: docs/compatibility.md)
JAZZER_FUZZ=1 JAZZER_MAX_DURATION=5m ./mvnw test -pl fuzz -am -Dtest='VortexReaderFuzzTest#scanMalformedFile' -Dsurefire.failIfNoSpecifiedTests=false  # fuzz one target (ADR 0020)
JAZZER_FUZZ=1 JAZZER_MAX_DURATION=5m ./mvnw verify -pl integration -am -Dvortex.it.excludedGroups= -Dit.test='WriteReadFuzzIntegrationTest#jniReadsJavaWrite' -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false
./mvnw test -pl fuzz -am -Dtest=SeedCorpusGenerator -Dsurefire.failIfNoSpecifiedTests=false -Dvortex.fuzz.regenerateSeeds=true  # rewrite per-encoding seeds
```

### What CI runs

Pull requests and pushes to `main` (`.github/workflows/ci.yml`) run the whole build on Linux, x64
and aarch64 (Java 25 and 27 on each), integration and slow tests included, and the build with unit tests only on
Windows and macOS (`-DskipITs`). The same workflow runs daily and on demand
(`gh workflow run ci.yml`) with the integration tests on every OS, since vortex-jni loads a native
library per platform; the README's Daily badge shows those runs. A red daily run on Windows or
macOS is a platform-only break the pull request could not see.

The Vector API kernels (`jdk.incubator.vector`, opt-in for users) are tested on JDK 27 only: the
JDK 27 build runs with the module and the `no-vector-api` job without it. The JDK 25 builds run
without the module (`-Dtest.vector.args=`), the configuration users get by default.

### Tagged tests

Tag-excluded from a routine local build, even when named with `-Dit.test`/`-Dtest`; clear the
exclusion with `-Dvortex.it.excludedGroups=`:
- **Slow integration tests** (`@Tag("slow")`, failsafe): seconds per test (big fixtures, S3
  downloads). The integration `ci` profile (auto-active when `CI` is set, as on GitHub Actions)
  runs them. Tag any new integration test taking over ~1 s.
- **Raincloud corpus** (`@Tag("raincloud")`, failsafe). Not run by the `ci` profile.
- **Integration fuzz targets** (`@Tag("fuzz")` in `integration`, failsafe): replaying them floods
  the log with Jazzer instrumentation output. Not run by the `ci` profile; the weekly `Fuzz`
  workflow runs them.
- **Large integration tests** (`@Tag("large")`, failsafe): data past 2 GiB in one chunk, several GB
  of memory, too big for CI runners. Not run by the `ci` profile.

### Fuzzing

Jazzer fuzz targets in the `fuzz` module (`@FuzzTest`, ADR 0020) are not excluded: without
`JAZZER_FUZZ=1` each replays its saved inputs (`*Inputs/<method>/`: seeds plus every past finding)
in about a second, as part of the routine build. `JAZZER_FUZZ=1` explores new inputs, one target per
run, bounded by `JAZZER_MAX_DURATION`; the weekly `Fuzz` workflow does that for every target.
Targets: reader `open`/`scan`/`filter`/metadata-blob, `VortexHttpReader` over an in-memory server
that can also misbehave (`VortexHttpReaderFuzzTest`), FSST round-trip and `VortexException`
message sanitization (`VortexExceptionFuzzTest`, also asserted on every exception the reader
targets catch) in `fuzz`; write→read
round-trip and the vortex-jni differential in `integration` (`WriteReadFuzzIntegrationTest`).

A hang is not reported: a JUnit `@Timeout` would also bound the whole fuzzing session, so a run that
stops printing progress is the sign; take a thread dump. A finding is written next to the target's
inputs as `crash-<hash>`: rename it after the bug, fix, and commit it with the fix, plus a
`MalformedFileInteropIntegrationTest` case when it is a file vortex-jni also reads.

### Code generators

Regenerate after editing `.fbs`/`.proto` (both generators are in-house, no external tools):

```bash
./mvnw compile -pl fbs-gen,proto-gen                     # build the generators
./mvnw generate-sources -pl core -P regenerate-sources   # then commit
```

Both schema languages are compiled in-process to MemorySegment-native Java, with no
`flatc`/`protoc` and no `com.google.flatbuffers`/`protobuf-java` runtime (ADR 0017):
- **`.fbs` → `fbs-gen`** (`io.github.dfa1.vortex.fbsgen`): generates readers extending
  `FbsTable` (vtable-based) or `FbsMemorySegment` (fixed-offset inline) and builders over
  `FbsBuilder`, all in the same generated package `io.github.dfa1.vortex.core.fbs`. Every
  generated `getRootAsX` first runs `FbsVerifier` over the whole buffer (Rust's
  `flatbuffers::root`: bounds, vtables, required fields, ≤ 64 nested tables, ≤ 1M tables), so
  reader code never guards FlatBuffer offsets itself. The runtime base classes
  `FbsTable`/`FbsMemorySegment` are package-private (only generated readers extend them);
  `FbsBuilder` is public because the writer module assembles FlatBuffers with it. Schema names
  with a trailing `_` (e.g. `Struct_`) have the underscore stripped in the generated Java class
  name (`FbsStruct`) — the upstream uses `_` to avoid C++ conflicts, which should not appear in Java.
- **`.proto` → `proto-gen`**: one record per message (`ProtoXxx`) with static
  `decode(MemorySegment, long, long)` + `encode()` operating directly on a segment. The records
  live in `io.github.dfa1.vortex.core.proto`; the runtime (`ProtoReader`, `ProtoWriter`) is
  package-private. For oneof messages (e.g. `ScalarValue`) prefer the static `ofXxxValue(v)`
  factory over the multi-arg constructor.

## File format internals

8-byte trailer at EOF: `version(u16 LE) | postscriptLen(u16 LE) | magic(VTXF)`. The postscript
(FlatBuffer, immediately before the trailer) points (offset+length) to the Footer (FlatBuffer),
DType (FlatBuffer), Layout (FlatBuffer) and file statistics (FlatBuffer: one `ArrayStats` per
top-level field, folded per chunk in stream order as Rust's `file_stats.rs`, `FileStatsAccumulator`)
blobs elsewhere in the file.

Layout tree: `Struct → Zoned(Stats) → Chunked → [Flat, Flat, ...]`
- **Flat** single encoded segment · **Chunked** sequence of Flats · **Struct** one child/column
- **Struct** also stands for a struct *column*: a validity child when nullable, then one child per
  field, each its own Chunked/Zoned/Dict layout (`StructColumns` flattens fields to `parent/field`
  leaf columns). Rust zones the fields only while no struct above them is nullable, and a field
  holds its type's zero at the rows its struct hides (`StructColumns.normalize`, Rust's
  `normalize_field`)
- **Zoned** wraps a child with a per-zone stats table for zone-map pruning. By default the writer
  emits Rust's `vortex.zoned`: fixed 8192-row zones independent of `writeChunk` batches
  (`ZoneAccumulator`), Rust's per-dtype aggregate set, no zone sum (#447). Targets before
  `core2026.08.0` get the legacy `vortex.stats` table Rust's `legacy_stats` writer emits over the
  same zones: max, min (with `_is_truncated` flags), null count and, for floats, NaN count, no sum.
  The reader takes a legacy zone length as a stride, as Rust does, and places the zones of older
  files (one per batch, declared length `0` when batches differ) on their chunks

Encoding IDs are strings (`"vortex.primitive"`, `"fastlanes.bitpacked"`). `ReadRegistry` maps IDs →
`EncodingDecoder`; immutable after construction, built-in decoders are registered explicitly by
`registerDefaults()` — register custom decoders on the builder:
`ReadRegistry.builder().registerDefaults().register(myDecoder).build()`.

## Adding an encoding

Add an `EncodingId.WellKnown` constant `VORTEX_FOO("vortex.foo")` (re-exported on the interface), then per side:
- **Decode:** `FooEncodingDecoder implements EncodingDecoder` in `reader.decode` + a
  `.register(new FooEncodingDecoder())` call in `ReadRegistry.Builder#registerDefaults()`
- **Encode:** `FooEncodingEncoder implements EncodingEncoder` in `writer.encode` + a
  `.register(new FooEncodingEncoder())` call in `WriteRegistry.Builder#registerDefaults()`.
  Every buffer is an `EncodedBuffer` declaring its element alignment (see
  [AGENTS.md](../AGENTS.md#memory-and-hot-loops)).

Decode and encode are separate classes in separate modules (writer never depends on reader) —
there is no unified class implementing both directions. A non-trivial `FooEncodingDecoder`/
`FooEncodingEncoder` factors its logic into a single private static inner class named after its
own direction (shared low-level helpers live with their owner):

```java
public final class FooEncodingEncoder implements EncodingEncoder {
    @Override public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        return Encoder.encode(dtype, data, ctx);
    }
    private static final class Encoder { static EncodeResult encode(DType dtype, Object data, EncodeContext ctx) { ... } }
}
```

Simple encodings (≤ ~30 lines, e.g. `NullEncodingDecoder`, `NullEncodingEncoder`) are exempt and
put their logic straight in the class body — no inner helper class.

Metadata-only encodings (all data in proto3 metadata, no buffers/children, e.g.
`SequenceEncodingEncoder`/`SequenceEncodingDecoder`): `EncodeResult` uses an `EncodeNode` with
`metadata` set and empty `bufferIndices`; the decoder reads `ctx.metadata()` (not `ctx.buffer(n)`):

```java
EncodeNode node = new EncodeNode(encodingId, MemorySegment.ofArray(meta.encode()), new EncodeNode[0], new int[]{});
// decode:
MemorySegment metaSeg = ctx.metadata();
FooMetadata meta = FooMetadata.decode(metaSeg, 0, metaSeg.byteSize());
```

## Adding an extension type

Add an `ExtensionId.WellKnown` constant `VORTEX_FOO("vortex.foo")` (re-exported on the interface), then per side:
- **Decode:** singleton `FooExtensionDecoder implements ExtensionDecoder<Domain>` in `reader.extension` +
  a `.register(FooExtensionDecoder.INSTANCE)` call in `ReadRegistry.Builder#registerDefaults()`.
- **Encode:** `FooExtensionEncoder implements ExtensionEncoder` in `writer.encode` + a
  `.register(FooExtensionEncoder.INSTANCE)` call in `WriteRegistry.Builder#registerDefaultExtensions()`.
- Both may override `validate(DType.Extension)` (Rust's `validate_dtype`). Third-party types skip the
  constant: `ExtensionId.parse("acme.foo")` gives a `Custom` id, registered the same way.

## Caller-owned arenas

`VortexReader` memory-maps the whole file into one confined-`Arena` `MemorySegment`. All `Array`
buffers returned during scan are zero-copy slices of it — lifetime tied to the reader; close to
release. `VortexReader.open(path, arena)` and `ScanOptions.withArena(arena)` put the mapping and the
decode output in a caller-owned arena instead (#769), lent through `BorrowedArena` so the reader,
chunks and cached flats never close it. Any arena whose memory a returned `Array` can reach must
go through `ScanIterator#outputArena()`; scan-internal arenas (zone tables, dict pruning pools)
stay confined.

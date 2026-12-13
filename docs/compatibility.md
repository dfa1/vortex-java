# Compatibility

Tested against the [Rust reference implementation](https://github.com/vortex-data/vortex) v0.97.0.
For the rest of the API surface (reader, writer, scan, CLI), see [reference.md](reference.md).

## Read-only deployment

The reader and inspector modules carry no transitive dependency on the writer module.
A consumer that only needs to read Vortex files can depend on a strict subset:

```xml
<dependency>
  <groupId>io.github.dfa1.vortex</groupId>
  <artifactId>vortex-reader</artifactId>
  <version>0.21.0</version>
</dependency>

<!-- optional: inspector for layout-tree introspection -->
<dependency>
  <groupId>io.github.dfa1.vortex</groupId>
  <artifactId>vortex-inspector</artifactId>
  <version>0.21.0</version>
</dependency>
```

The zstd binding is optional on both sides: files using `vortex.zstd` need
`io.github.dfa1.zstd:zstd` plus `io.github.dfa1.zstd:zstd-platform` on the classpath (versions
pinned by the vortex BOM); without them, touching a `vortex.zstd` segment fails with a
`VortexException` that names the two artifacts. All other encodings are pure Java.

`./mvnw -pl core,reader,inspector verify` builds the read-only artifact set
without the writer module on the classpath. `ReadRegistry.loadAll()` registers
only the built-in decoders in `reader`; no encoder class is loaded.

## Known wire-format gaps

| Item | Introduced | Java status |
|------|------------|-------------|
| `DType::Union` (`fbs.DType.Type.Union = 12`) | Rust 0.71.0 | ⚠️ Read: `DType.Union` (Rust's shape rules) and the `vortex.union` sparse union array (`UnionArray`). Not written: `vortex.union` is in no Rust edition. No interop test: vortex-jni's Arrow bridge rejects unions, so no Rust producer exists. |
| `vortex.onpair` experimental string encoding | Rust 0.74.0 | ✅ Read and written. In `core2026.08.1`, so default cascading writes offer it, as Rust's default compressor does; the trained dictionary is valid for Rust but not byte-identical to Rust's (Rust's sampling RNG is not portable). |
| `vortex.variant` arbitrary nested objects | Rust (`vortex.parquet.variant`) | ⚠️ Java reads `vortex.parquet.variant`, the Apache Variant binary encoding vortex-jni's default writer uses for Arrow `arrow.parquet.variant` columns, as a struct of per-row `metadata`/`value` binaries; reading does not interpret the Variant binary itself, while the Arrow export of a shredded variant parses and rebuilds it (#843). Java writes variant columns of **typed scalar** values only (constant / chunked-of-constants core, optional shredded child), via `vortex.variant`; writing `vortex.parquet.variant` is not implemented ([ADR 0014](../adr/0014-variant-encoding-strategy.md)). |
| Arrow extension array import affecting Variant shape | Rust 0.74.0 (#8125) | Untested against the currently pinned v0.88.0 fixtures; #8125 not yet re-verified. |
| `vortex.dict` **layout** over a values pool that is neither VarBin-, primitive- nor decimal-shaped (e.g. a dict layout over a whole `vortex.uuid`, whose storage is `FixedSizeList(U8, 16)`) | Not written by Rust: its dict layout admits only `Primitive \| Decimal \| Utf8 \| Binary` (`dict_layout_supported`, Decimal since 0.95); a uuid's dictionary is an array-level one over its bytes | ⚠️ Unreachable from Rust- or Java-written files. Every type vortex-jni writes reads back exactly, dict-encoded or not (`DictAllTypesInteropIntegrationTest`, which also fails if a Rust bump starts dict-encoding another type). A foreign file with such a pool fails with `VortexException("unsupported dict values shape: …")`. |
| File bytes vs vortex-jni's | Rust 0.96 `vortex-file` writer | ⚠️ Since [#853](https://github.com/dfa1/vortex-java/issues/853) the leading magic, the footer's encoding list (with editions: every id they allow, sorted; without them Java seeds its own encoders, where Rust seeds its whole array registry), each segment's alignment and the primitive, bool, null and fixed-size-list segments match vortex-jni byte for byte. Decimal, text, temporal and nested segments still differ in length (stats and metadata per encoding), and the footer region after the segments (blob order, postscript) is laid out differently. |
| Duplicate struct field names | Rust writer rejects ("StructLayout must have unique field names"); Rust reader tolerates foreign files (first-match access) | ⚠️ Deliberate divergence: the `DType.Struct` constructor rejects duplicate names at every nesting level with `VortexException("duplicate field name")`, where Rust's in-memory `StructFields` tolerates them. So Java can neither build such a schema to write nor read such a file — the name-keyed `Chunk` API cannot represent both columns, and silent column loss is worse than a loud failure on a file the reference writer refuses to produce. |
| Decimal values beyond their declared precision | Wire-legal (a decimal array stores whatever its unscaled integers hold). Rust's Arrow import rejects them from 0.91 ([vortex-data/vortex#10897](https://github.com/vortex-data/vortex/pull/10897): "Arrow decimal import requires every valid value to be within the precision"); 0.90 kept them | ✅ Rust parity from 0.91: vortex-java's writer refuses a value with more digits than its column's precision, or more fractional digits than its scale (`IllegalArgumentException` naming the column and row, pinned by `ChunkImplTest`), whether the value comes through the API or a Parquet import. A value outside its declared type is wrong data, not a wider decimal. |
| Blank / control-character field names | Wire-legal; the Rust writer produces `""` and whitespace-only names. NUL (`U+0000`) additionally aborts the Rust toolchain: Arrow FFI schema export hits a panic-cannot-unwind in `arrow-rs` (`ffi_stream::get_schema`) and SIGABRTs the process (measured against vortex-jni 0.75.0) | ⚠️ Deliberate strictness BOTH ways: vortex-java's writer refuses blank and control-character field names (`IllegalArgumentException`), and its reader rejects files carrying them (`VortexException` naming the producing pipeline as the likely bug) — the JSON-`""`-key principle: wire-legal is a floor, not a policy. Printable names of any shape (`$`-runs, spaces inside, emoji) are legal and round-trip intact both directions (measured; pinned by `ColumnNameEdgeCasesIntegrationTest`). |

## SIMD kernels and the Vector API

Bulk loops (min/max, sums, run counting, widening, bit-packing, ...) live behind `SimdOperations`.
Two implementations exist: the default, plain Java loops shaped for C2's auto-vectorizer, and one written
with the incubating Vector API, selected only when the JVM is launched with
`--add-modules jdk.incubator.vector` (omitting the flag is the opt-out; the JVM prints
`WARNING: Using incubator modules` once). Both give Rust's results, pinned by a differential test:
floating-point sums are sequential (lane-wise accumulation would change the last bits), and the `I64` sum
sums in vector lanes only when no prefix can overflow (every element in `[-2^k, 2^k)` with `n * 2^k <= 2^63`), otherwise it runs
Rust's checked add per element, so `[MAX, 1, -1]` is dropped in both. `F16` sum and min/max are scalar in both.

Separate from the Vector API, found while comparing against the Rust source:

- Float min/max statistics order `-0.0` before `0.0` and skip `NaN`, as Rust's `total_compare` with
  `skip_nans` does.
- Float filters order values in IEEE 754 total order, Rust's `f64::total_cmp`, as vortex-jni does: `-0.0 < 0.0`,
  a `NaN` with the sign bit set below `-inf`, one without it above `+inf` (so `NaN >= 0.0` matches, where IEEE
  says it does not), and two `NaN`s equal only when their bits are. Zone-map pruning follows Rust: a float
  zone that may hold a `NaN` (`nan_count` nonzero, or absent as in a legacy `vortex.stats` table) is never
  pruned by a comparison. Pinned by `JavaWritesRustReadsIntegrationTest#javaWriter_jniReader_filteredFloats_matchJni`
  ([#518](https://github.com/dfa1/vortex-java/issues/518)) and `NaNFilterInteropIntegrationTest`.
- A float or decimal filter operand on an integer column is refused (`VortexException`), as Rust's
  compare refuses operands of different dtypes. Integer operands of any width are still accepted, a
  deliberate leniency: Rust would refuse an `i32` literal against an `i64` column too. Pinned by
  `FractionalOperandInteropIntegrationTest` ([#701](https://github.com/dfa1/vortex-java/issues/701)).
- Zone statistics also prove a predicate *true*: when every zone covering a chunk shows, by its
  min/max (and no null), that every row passes a conjunct, that conjunct's row test is skipped for
  the chunk. Rust uses zone statistics only to skip zones and tests every remaining row. The rows
  returned are the same; only the work differs. Pinned by `ZoneProvenFilterInteropIntegrationTest`.
- `U64` min/max and the dense-counter span in `ArrayStats` are computed in unsigned order, as Rust's
  `typed_int_stats` does.
- The zoned float `Sum` skips `NaN`, as Rust's `skip_nans()` binding does; an all-`NaN` zone sums to `0.0`
  ([#523](https://github.com/dfa1/vortex-java/issues/523)).

## Arrow export and import

`vortex-arrow`'s `ArrowExport` follows Rust `vortex-arrow`'s default export (`ArrowSession::to_arrow_field`,
pinned tag): `Utf8`/`Binary` become `Utf8View`/`BinaryView`, and a dictionary column becomes views,
since Rust exports an Arrow dictionary only when the caller's target field asks for one. With a target
schema (`execute_arrow` with a target field, #842) it exports strings and binaries to any offset or view
layout (a binary to a string checked to be UTF-8 where valid), lists to `LargeList`/`ListView`/`LargeListView`,
containers child by child, an extension to a field that imports back as it or to its storage under a
field naming its Vortex id (Rust's `ensure_field_keeps_extension`), and a top-level column to an Arrow
dictionary: a Vortex dictionary hands over its codes and values, as Rust's `to_dictionary` does, any
other column is hashed. Not yet: primitive, decimal and temporal casts, a dictionary below the top
level, and Rust's join of a chunked column's dictionaries without hashing. A stream with a dictionary
target replaces the dictionary every batch (Arrow IPC's dictionary replacement), as each Vortex chunk
has its own. Checked against vortex-jni's default output value by value
(`ArrowTargetExportInteropIntegrationTest`), since vortex-jni has no target export. Schema and
rows match vortex-jni's Arrow output for full, filtered, row-range and limited scans
(`ArrowOracle`, `ArrowExportInteropIntegrationTest`, `ArrowExportNestedExtensionsInteropIntegrationTest`).
Exported: `Null`, `Bool`, every primitive, `Decimal` (`Decimal128` up to precision 38, else
`Decimal256`; as Rust's `narrow_values`, a valid value too wide for it throws),
`vortex.date`/`vortex.time`/`vortex.timestamp`/`vortex.duration` (Arrow `Date`/`Time`/`Timestamp`/`Duration`
of the same unit, no Arrow extension metadata), `Utf8`, `Binary`, `List` (a list view with gaps between
its rows, as a filter leaves it, is packed as Rust rebuilds it), `FixedSizeList`, `Struct` (its own
validity, so a present struct of null fields stays present), `Map`, `Variant` (`arrow.parquet.variant`),
and the other extensions as the Arrow plugins of vortex-jni's session export them (`arrow.json`,
`arrow.uuid`, `geoarrow.*` with the CRS as GeoArrow JSON), else as their storage carrying the Vortex id.
`Union` throws `IllegalArgumentException`, as Rust's `to_data_type_naive` bails. A shredded variant
is unshredded into that `{metadata, value}` struct, as Rust exports it (#843): each row's typed value
is folded back into its Parquet Variant `value` binary with arrow-rs's `unshred_variant` rules
(parquet-variant-compute 60.2.0: a row's residual copied as is, a field's or list element's rebuilt,
shredded object fields first and the header sorted by name, short strings up to 63 bytes), byte for
byte what vortex-jni exports (`ArrowExportShreddedVariantInteropIntegrationTest`). Typed values of
bool, the signed integers, floats, strings, binaries, objects and lists are unshredded; a decimal,
date, time, timestamp or uuid typed value, which Rust also unshreds, throws `IllegalArgumentException`
for now. Rust validates every value in full (`Variant::try_new_with_metadata`); vortex-java checks the
structure it walks (bounds, nesting to 128 levels, metadata version and UTF-8 keys), so a row residual
it copies as it is and whose inner bytes are malformed exports where vortex-jni errors.

`ArrowImport` follows Rust's import (`from_arrow_data_type`, the import plugins of vortex-jni's
session, `ext_metadata`): the Arrow layouts of one Vortex type import as that type, a list view stays a
list view, extensions through the same plugins (a dictionary-encoded field keeps its extension name, a
well-known id with no metadata takes empty metadata, metadata is base64 only under
`vortex:extension:metadata:encoding`, and a named temporal id must agree with its Arrow type), a
non-nullable leaf's nulls as zeros (`import_leaf`) and a non-nullable container's rows as they are
(`level_validity`). Two deliberate differences:
a dictionary or run-end encoded column is expanded to its values, where Rust keeps a `DictArray` or
run-end array for the compressor to start from, and `arrow.parquet.variant` is refused, since
vortex-java does not write `vortex.parquet.variant`. `WriteParityOracle` writes the same Arrow batches
with vortex-jni and through `ArrowImport` and compares data and encoding trees
(`ArrowImportInteropIntegrationTest`); the columns whose trees still differ are listed there. File
sizes differ by about 900 bytes: Rust's footer lists every encoding the session can write, sorted,
where vortex-java's lists those the file uses.

`vortex.duration` (Rust 0.96, `I64` counting a unit finer than days) reads and writes
(`DurationInteropIntegrationTest`, over a fixture Rust writes under `unstable2026.10.0`, since
vortex-jni's session does not enable that edition). As in Rust, the writer admits it only with
`unstable2026.10.0` enabled, and both writers refuse it under the default editions.

## Real-world conformance: the Raincloud corpus

Cross-implementation conformance against [Raincloud](https://github.com/spiraldb/raincloud)
(tracked in [#205](https://github.com/dfa1/vortex-java/issues/205)): 430 curated public
datasets whose `.vortex` files are written by the Vortex **Python** bindings
(`vortex-data 0.86.1`, pinned via Raincloud `v0.3.0`) with a Parquet sibling built from the
same Arrow table. `RaincloudConformanceIntegrationTest` reads each hydrated `.vortex` with
vortex-java, exports CSV, and diffs it against the Parquet sibling read by hardwood (the
oracle) — a zero-diff proves every value survived the Python-write / Java-read boundary.

```bash
scripts/hydrate-raincloud-corpus.sh --max-mb 200      # cache → mirror → local build
./mvnw verify -pl integration -am -Dvortex.it.excludedGroups= -Dit.test=RaincloudConformanceIntegrationTest
```

The 96 `tpcgen-rs-tpcds-*` datasets are generated by `tpcgen-cli`, which Raincloud does not
install: build it once, with a Rust toolchain, from a `tpcgen-rs` checkout at the commit the
error message names (`<version>+git.<commit>`). The checkout's `rust-toolchain.toml` fetches the
pinned compiler; the installer drops the binary and the receipt Raincloud checks into the venv.

```bash
brew install rustup && export PATH="$(brew --prefix rustup)/bin:$PATH"
git clone https://github.com/clflushopt/tpchgen-rs tpcgen-rs && git -C tpcgen-rs checkout <commit>
~/.cache/raincloud/conformance-venv-v0.3.0/bin/python -m raincloud.pipeline.generators.install_tpcgen --source tpcgen-rs
```

The conformance test proves values match; `scripts/RaincloudCompare.java` reports what they cost.
Per hydrated slug it prints the Parquet size, two Rust sizes (Raincloud's file, from the
`vortex-data` its release pins, and that file rewritten by vortex-jni at the Rust version
vortex-java mirrors), the Java size with default and compact write options, the import time,
and the full-scan time of the Rust file and of Java's, flagging a Java file over 2% larger than
vortex-jni's. It reports and never fails: size is information, not a reason to diverge from
Rust. vortex-jni rewrites the batches its scan yields, not the Parquet row groups Java imports,
so its chunk boundaries can differ slightly. It needs vortex-jni and Arrow, so it runs with the
`integration` module's test class path and Arrow's JVM flags:

```bash
./mvnw -q -pl integration -am -DskipTests package dependency:build-classpath \
    -Dmdep.includeScope=test -Dmdep.outputFile=target/test-classpath.txt
java --enable-native-access=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED \
    --sun-misc-unsafe-memory-access=allow -cp "$(cat integration/target/test-classpath.txt)" \
    scripts/RaincloudCompare.java [slug ...]   # no slug: the last manifest
```

Per-slug status lives in `integration/src/test/resources/raincloud/expected-status.csv`
(`ok` must pass; `gap:<issue>` must still fail, so a fix flips the entry in the same change;
`untriaged` runs and reports without failing the build; `missing_auth` marks a slug that can't
even be hydrated without credentials this environment lacks — Kaggle, gated HuggingFace, etc. —
distinguishing "blocked on a credential" from plain `untriaged`). No CI job runs it: the corpus is
hydrated and checked locally. Current triage —
398 `ok`, 0 known gaps, 32 `missing_auth` (all Kaggle), 0 untriaged: on the v0.3.0 corpus, all
398 datasets that hydrate match their Parquet sibling exactly. Every gap found so far is fixed
([#206](https://github.com/dfa1/vortex-java/issues/206)–[#211](https://github.com/dfa1/vortex-java/issues/211),
[#215](https://github.com/dfa1/vortex-java/issues/215)–[#217](https://github.com/dfa1/vortex-java/issues/217),
[#221](https://github.com/dfa1/vortex-java/issues/221),
[#225](https://github.com/dfa1/vortex-java/issues/225) RunEnd run-values validity,
[#226](https://github.com/dfa1/vortex-java/issues/226) Sparse null fill / nullable patches,
[#257](https://github.com/dfa1/vortex-java/issues/257) CsvExporter FixedSizeList/List support,
[#259](https://github.com/dfa1/vortex-java/issues/259) conformance-test pipe deadlock,
[#261](https://github.com/dfa1/vortex-java/issues/261) oracle repeated/list column support, plus
two bugs the widened oracle then caught: `CsvExporter` list offsets assumed I32/I64 only (any
integer width is wire-legal, mirroring `VarBinArray`), and `ScanIterator` could not slice a shared
`ListArray`/`FixedSizeListArray` spanning several split windows). The v0.3.0 bump
found three more, all fixed: `vortex.bool` bit offsets ([#429](https://github.com/dfa1/vortex-java/pull/429)), CSV export of
decimals ([#430](https://github.com/dfa1/vortex-java/pull/430)) and nulls in nullable `decimal_byte_parts` columns
([#431](https://github.com/dfa1/vortex-java/pull/431)).

## Encodings

| Encoding ID                 | Decoder                          | Encoder                          | Decode | Encode | Notes                                                                 |
|-----------------------------|----------------------------------|----------------------------------|--------|--------|-----------------------------------------------------------------------|
| `vortex.primitive`          | `PrimitiveEncodingDecoder`       | `PrimitiveEncodingEncoder`       | ✅      | ✅      | All `PType` (I8–I64, U8–U64, F16, F32, F64)                              |
| `vortex.bool`               | `BoolEncodingDecoder`            | `BoolEncodingEncoder`            | ✅      | ✅      | Bool (bit-packed). A nullable bool keeps its validity as a compressed child when cascading, as Rust's `BoolArray`: no bool scheme takes a nullable array, so it stays a `vortex.bool` unless it is all null or its valid rows hold one value ([#854](https://github.com/dfa1/vortex-java/issues/854)) |
| `vortex.null`               | `NullEncodingDecoder`            | `NullEncodingEncoder`            | ✅      | ✅      | Null. A null column (struct fields included) with the default encodings is one null `vortex.constant` chunk, as Rust's `ConstantStrategy` writes it ([#852](https://github.com/dfa1/vortex-java/issues/852)) |
| `vortex.bytebool`           | `ByteBoolEncodingDecoder`        | `ByteBoolEncodingEncoder`        | ✅      | ✅      | Bool (byte-per-element)                                               |
| `vortex.zigzag`             | `ZigZagEncodingDecoder`          | `ZigZagEncodingEncoder`          | ✅      | ✅      | Signed integer PTypes                                                 |
| `vortex.constant`           | `ConstantEncodingDecoder`        | `ConstantEncodingEncoder`        | ✅      | ✅      | Primitive, Utf8, Binary, Bool, Null, Decimal, Extension, and (decode) List, FixedSizeList, Map and Struct, which Rust 0.95 writes for a constant chunk; the cascade writes it for Primitive, Bool, Utf8, Binary and Extension. A whole column of one value (null included) is written as one flat `vortex.constant` with no stats, as Rust 0.95's `ConstantStrategy` does, for flat dtypes, fixed-size lists of non-null primitives (a uuid) and extensions over them. Rust also does this for other nested columns and fixed-size lists of other or nullable elements, which Java still writes through the normal pipeline |
| `vortex.ext`                | `ExtEncodingDecoder`             | `ExtEncodingEncoder`             | ✅      | ✅      | Extension. When cascading, a constant extension array, masked or not, is checked first as in Rust 0.96: it is a bare `vortex.constant` when that is smaller, else its storage compressed as `vortex.ext`, with no extension scheme competing (#849). The storage is compressed at the write's cascade depth, as Rust's fresh root does, rather than one level below the `vortex.ext` (#861). A nullable primitive storage keeps its validity in the encoding that stores its values, as Rust compresses any array, and a timestamp's extension scheme (`vortex.datetimeparts`) competes on the array's sample, as in Rust 0.96: it must come in under the plain storage's bytes, and the storage compressed as `vortex.ext` wins when strictly smaller than it; only the winner runs on the full column. When cascading, a nullable fixed-size-list storage (uuid) keeps its validity in its own list or is a `vortex.sparse`, as Rust compresses a fixed-size list; at cascade depth 0 it is still a `vortex.masked` |
| `vortex.runend`             | `RunEndEncodingDecoder`          | `RunEndEncodingEncoder`          | ✅      | ✅      | Primitive, Utf8/Binary, Bool                                          |
| `vortex.varbin`             | `VarBinEncodingDecoder`          | `VarBinEncodingEncoder`          | ✅      | ✅      | Utf8, Binary. When cascading, the offsets are narrowed to the smallest type holding the last one and compressed as a child, as Rust's `VarBinScheme` does |
| `vortex.varbinview`         | `VarBinViewEncodingDecoder`      | `VarBinViewEncodingEncoder`      | ✅      | ✅      | Utf8, Binary                                                          |
| `vortex.alp`                | `AlpEncodingDecoder`             | `AlpEncodingEncoder`             | ✅      | ✅      | F64, F32                                                              |
| `vortex.alprd`              | `AlpRdEncodingDecoder`           | `AlpRdEncodingEncoder`           | ✅      | ✅      | F64, F32                                                              |
| `vortex.dict`               | `DictEncodingDecoder`            | `DictEncodingEncoder`            | ✅      | ✅      | Primitive, Utf8/Binary and Decimal. A decimal chunk competes Rust 0.95's `DecimalDictScheme` against byte parts, the default: the dictionary's estimate (the integer cost model at the stored width, skipped over half the valid values distinct) must not lose to byte parts measured on the sample. Its values are the distinct valid ones by descending count, a tie by ascending value, and its codes carry the validity, as Rust 0.96's `DecimalDictScheme` builds them. Writes `DictMetadata` + children `[codes, values]`, both cascaded (a float pool goes through ALP). The data cascade dictionary-encodes integers too, as Rust 0.95's file writer compresses data with its full compressor; only the codes of a dict layout compress without a dictionary, as Rust's codes compressor leaves `IntDictScheme` out (Rust 0.93 left it out of all data). Any primitive column can qualify, as in Rust's `dict_layout_supported`, by Rust's probe: the cascade, run on the column's first 8,192 rows, must pick `vortex.dict` (Rust's `DictStrategy`). A decimal column qualifies by the same probe, as in Rust 0.95: a `vortex.dict`, or a `vortex.decimal_byte_parts` whose one part is a `vortex.dict` (`probe_dict_codes`), and only under `vortex.zoned`, since earlier Rust never dict-encoded a decimal layout. Utf8 columns qualify by the same probe, its string dictionary estimated on a trial as Rust 0.95's is; binary ones, for which the cascade has no dictionary, need under half of those rows distinct. Neither has a cardinality cap: whenever the open dictionary reaches 65,535 entries or 2 MiB of values (Rust 0.95's `DictLayoutConstraints`; 1 MiB before) the writer closes it and starts the next, and a column of several dictionaries is a chunked layout of dict layouts, as in Rust. The codes are U16, or U8 over non-nullable 8-bit values, as Rust's dict builder sizes the codes for the most entries the values' range allows, a null entry included (a nullable 8-bit column may need 257). With `cascading(0)` there is no cascade to probe, so the distinct count of those rows (under half, and more than one) decides. A cascade dictionary (integer or float, e.g. a zone table's min column) orders its values as Rust 0.96's `IntDictScheme`/`FloatDictScheme` do, by descending count, a tie by ascending value in `total_compare` order, so values and codes are byte for byte Rust's ([#651](https://github.com/dfa1/vortex-java/issues/651), [#808](https://github.com/dfa1/vortex-java/pull/808)). A cascade string dictionary is estimated as Rust 0.95's `StringDictScheme` estimates it, after every sampled scheme: a probe of 64-row ranges spread over the input estimates the distinct count (Chao1), a cost model rejects a dictionary that cannot beat the best estimate so far, and otherwise a trial dictionary of the complete input (at most 65,536 entries and 4 MiB) is measured exactly; its output is reused when it wins and taken over a winner that comes out larger. Below a dictionary's values only the same dictionary scheme is barred, as Rust bars a scheme anywhere in its own chain: an FSST pool under a string dictionary may still dictionary-encode its integer lengths. A float dictionary's values also bar the integer dictionary, as Rust 0.96's `FloatDictScheme` does, since ALP turns them into integers that are already deduplicated. A cascade string dictionary orders its entries, the null entry among them, by descending count, a tie in first-seen order (Rust 0.96's `dict_encode_by_frequency`). A dict layout's first dictionary starts with the distinct values of the column's first 8,192 rows in that order (`seed_encoder_from_sample`); values those rows never held, and every later dictionary, follow in first-seen order. Decode also accepts the pre-0.14.5 Java shape (1-byte metadata, `[values, codes]`) so older Java-written files stay readable; that shape was never readable by Rust |
| `vortex.sparse`             | `SparseEncodingDecoder`          | `SparseEncodingEncoder`          | ✅      | ✅      | Primitive, Bool, Utf8/Binary, and List, FixedSizeList, Map and Struct as Rust 0.95 writes them (decode); Primitive, Utf8 and nullable FixedSizeList of primitives (encode). A fixed-size list with nulls is sparse as Rust 0.96's `FixedSizeListSparseScheme` decides it: its valid rows and their positions with a null fill, when that beats the dense list on the array's sample. Text is sparse only when more than 90% of it is null, as Rust 0.95's `NullDominatedSparseScheme` decides it: a null fill, the valid rows' positions, and their values compressed by the other text schemes |
| `vortex.sequence`           | `SequenceEncodingDecoder`        | `SequenceEncodingEncoder`        | ✅      | ✅      | Primitive (encode: integer only, as Rust; decode also float)         |
| `vortex.struct`             | `StructEncodingDecoder`          | `StructEncodingEncoder`          | ✅      | ✅      | Struct                                                                |
| `vortex.chunked`            | `ChunkedEncodingDecoder`         | `ChunkedEncodingEncoder`         | ✅      | ✅      | Primitive + Struct concat                                             |
| `vortex.fsst`               | `FsstEncodingDecoder`            | `FsstEncodingEncoder`            | ✅      | ✅      | Utf8, Binary. The symbol table is the one Rust's `fsst-rs` 0.7 trains, byte for byte ([#583](https://github.com/dfa1/vortex-java/issues/583)): its sample, five generations, candidate gains, cut, tie order and final code order. A column with nulls keeps its validity as a third `vortex.bool` child, never compressed (Rust's `fsst_compress` rebuilds it from the rows' mask, its padding bits as that decode leaves them), and trains on its valid rows only, as Rust's `fsst_compress` and `fsst_train_compressor` do |
| `vortex.list`               | `ListEncodingDecoder`            | `ListEncodingEncoder`            | ✅      | ✅      | A nullable list's validity is its optional third child, as in Rust     |
| `vortex.listview`           | `ListViewEncodingDecoder`        | `ListViewEncodingEncoder`        | ✅      | ✅      | Validity lives in the encoding's own fourth child slot, not under a `vortex.masked` wrapper. Read: both shapes decode. Write (cascading, as Rust's `compress_list_view_array`): the elements compressed like a column of their own, offsets and sizes narrowed to the smallest integer type and compressed; a list view whose rows reference no element is written as a `vortex.list`, as Rust's `compress_canonical` converts it ([#851](https://github.com/dfa1/vortex-java/issues/851)) |
| `vortex.map`                | `MapEncodingDecoder`             | `MapEncodingEncoder`             | ✅      | ✅      | Written by the cascading compressor, which compresses the entries list view as Rust's `compress_map_array` does, or by `MapEncodingEncoder` without cascading. Single `entries` child, a bare `vortex.listview` of non-nullable `{key, value}` structs (any other entries encoding is rejected, as in Rust); map validity is delegated to that child's validity slot. Single-flat columns only: neither `ChunkedArrayCombiner` nor `ScanIterator`'s row-window slicing has a `MapArray` arm yet, so a chunked map column or a split-window scan fails as `VortexException`. Pre-existing gap shared with `vortex.listview`; tracked separately |
| `vortex.fixed_size_list`    | `FixedSizeListEncodingDecoder`   | `FixedSizeListEncodingEncoder`   | ✅      | ✅      | When cascading, the elements are compressed like a column of their own, as Rust's `compress_fsl_dense` ([#855](https://github.com/dfa1/vortex-java/issues/855)), and a nullable list's validity is its second child ([#854](https://github.com/dfa1/vortex-java/issues/854)). A nullable list of primitives with nulls, a uuid's storage included, is a `vortex.sparse` of its valid rows when that wins on the sample, as Rust's `FixedSizeListSparseScheme`. Not ported: Rust's constant check for a chunk of one list (a constant layout still takes a whole column of one), and its sparse scheme on lists of non-primitive elements |
| `vortex.zstd`               | `ZstdEncodingDecoder`            | `ZstdEncodingEncoder`            | ✅      | ✅      | Primitive, Utf8, Binary                                               |
| `vortex.masked`             | `MaskedEncodingDecoder`          | `MaskedEncodingEncoder`          | ✅      | ✅      | NullableData carrier. A nullable bool or fixed-size list is not masked when cascading either, its validity a child of its own array ([#854](https://github.com/dfa1/vortex-java/issues/854)). A nullable primitive or decimal column is not masked when cascading: as in Rust, its validity is a child of the encoding that stores the values (`vortex.primitive`, `fastlanes.bitpacked`, the run values of `vortex.runend`, the indices of `fastlanes.rle`, the codes of `vortex.dict`, the left parts of `vortex.alprd`, `vortex.pco` over the valid values only), compressed as Rust 0.95 compresses a bitmap: a `vortex.runend` or `vortex.sparse` (its patch values one `vortex.constant`) when Rust's estimate favors one and its buffers are smaller than the bitmap's, else a plain `vortex.bool`; an all-valid bitmap of 17 rows or more is dropped, as Rust reads the `constant(true)` it compresses to as all valid (the patch values of a null-fill float `vortex.sparse` keep theirs, as Rust stores them uncompressed), passed down by `fastlanes.for`, `vortex.zigzag` and `vortex.alp` (which patches only valid exceptions), and one whose valid rows hold one value is a `vortex.constant`, masked by a plain bitmap when some row is null (bare when none is, #856). A batch's validity is resolved where it enters the writer, as Rust's Arrow import does: without a null it is dropped at every level, a nested struct, list, map or fixed-size list included ([#857](https://github.com/dfa1/vortex-java/issues/857)); an all-valid bitmap of 16 rows or fewer, cut from a batch with nulls elsewhere, is kept, and an all-null one is a constant at any length, but an all-null such cut of 16 rows or fewer is a constant where Rust keeps its bitmap ([#856](https://github.com/dfa1/vortex-java/issues/856)). The validity child of a masked array and of a nullable struct or list, and the values of a bool column, are compressed the same way, Rust's bool schemes by their estimates, with no bool RLE ([#828](https://github.com/dfa1/vortex-java/issues/828)). A nullable Utf8 or Binary column is not masked when cascading either (including under a `ColumnEncoding` override): without a null it has no validity at all, as Rust's all-valid string array has ([#650](https://github.com/dfa1/vortex-java/issues/650)), and with nulls the text schemes compete on it with the validity in their own arrays, as Rust's do: `vortex.fsst` (compressed like any validity since Rust 0.96, which no longer rebuilds it as a plain bitmap) and `vortex.onpair` as their last child, `vortex.varbinview` and `vortex.varbin` too, `vortex.zstd` as its first, and a dictionary as one more, invalid, values entry with non-nullable codes, as Rust's dict builder writes it. One whose valid rows hold one value is a `vortex.constant`, masked by a plain bitmap when some row is null (bare when none is, #856), and an all-null one a null constant. At cascade depth 0 nullable text is still masked. Other nullable columns: inner values cascade (Dict/FSST/ALP/…) when cascading is enabled; Utf8/Primitive still compete on measured size even at depth 0, else first-match FixedSizeList when not cascading |
| `vortex.decimal`            | `DecimalEncodingDecoder`         | `DecimalEncodingEncoder`         | ✅      | ✅      | Precision 1–76 (i8 … i256 storage by precision), negative scales. Written from `BigDecimal[]`. A nullable column keeps its validity as an optional `vortex.bool` child, not a `vortex.masked` wrapper ([#646](https://github.com/dfa1/vortex-java/issues/646)). Read with Rust 0.95's rules ([#662](https://github.com/dfa1/vortex-java/issues/662)): one buffer of exactly one value per row, declaring the value width's alignment (16 bytes for i256), a validity child only on a nullable column, and, at a width other than its precision's, every valid value within the precision; a node at its precision's width is not scanned |
| `vortex.decimal_byte_parts` | `DecimalBytePartsEncodingDecoder`| `DecimalBytePartsEncodingEncoder`| ✅      | ✅      | Write: one mantissa, no low parts, so a decimal is split only when every unscaled value fits a long (any precision, as Rust's `narrowed_decimal` finds from the data). As Rust's `DecimalScheme`, the mantissa is narrowed to the smallest of i8–i64 holding the values and cascaded (frame of reference, bit-packing, …); a chunk of fewer than two values stays `vortex.decimal`, as Rust leaves it un-narrowed. The byte parts are kept only when strictly smaller than the plain decimal, and a column of equal values is one `vortex.constant`. A nullable column keeps its validity on the mantissa child, or has none when every row is valid, rather than in a `vortex.masked` wrapper ([#646](https://github.com/dfa1/vortex-java/issues/646)) |
| `vortex.decimal_byte_parts.v2` | `DecimalBytePartsV2EncodingDecoder` | —                      | ✅      | ❌      | Read only (`preview2026.11.0`, opt-in in Rust 0.95): a signed most significant part, then one (precision up to 38) to three (wider) unsigned 64-bit lower parts, most significant first, each a 64-bit window of the value. Rust writes it for byte parts whose values pass `i64`, only with that edition enabled. Interop-tested against a Rust-written fixture (`scripts/fixtures/preview-2026-11`) |
| `vortex.widen`              | `WidenEncodingDecoder`           | —                                | ✅      | ❌      | Read only (`preview2026.11.0`, opt-in in Rust 0.95): an integer stored in a narrower child of the same signedness, or a decimal in a lower-precision child at the same scale, the child carrying the validity; an integer reads at the parent ptype, sign- or zero-extended. Interop-tested against the same fixture |
| `vortex.datetimeparts`      | `DateTimePartsEncodingDecoder`   | `DateTimePartsEncodingEncoder`   | ✅      | ✅      |                                                                       |
| `vortex.pco`                | `PcoEncodingDecoder`             | `PcoEncodingEncoder`             | ✅      | ✅      | Decode: all modes. Encode: Classic + Consecutive (orders 1–7) delta + IntMult, in Rust's chunk/page layout and byte-identical to pco 1.0.1 for those; FloatMult/FloatQuant and Lookback deferred |
| `fastlanes.bitpacked`       | `BitpackedEncodingDecoder`       | `BitpackedEncodingEncoder`       | ✅      | ✅      | Unsigned integer PTypes. Patches are written as Rust's `compress_patches` leaves them: narrowed indices, values as a `vortex.constant` when all equal, and per-1024-value chunk offsets. As in Rust 0.96, an array stays a `vortex.primitive` unless its best width saves at least two bits (`MIN_BITS_SAVED`) |
| `fastlanes.delta`           | `DeltaEncodingDecoder`           | `DeltaEncodingEncoder`           | ✅      | ✅      | Integer PTypes. In `preview2026.08.0` (Rust 0.95): cascading writes offer it (bases/deltas cascaded, as Rust's `DeltaScheme`) only when that edition is enabled (`WriteOptions.withEdition(Editions.PREVIEW_2026_08_0)`) or with `WriteOptions.withoutEditions()` |
| `fastlanes.for`             | `FrameOfReferenceEncodingDecoder`| `FrameOfReferenceEncodingEncoder`| ✅      | ✅      | Integer PTypes. Competes as Rust 0.96's v1 `FoRScheme` does: skipped on a zero minimum, a constant, a range no narrower than plain bit-packing or, for a signed type, one reaching the sign bit; otherwise measured on four aligned 1024-row chunks (all rows inside a parent's sample), biased by the whole array's minimum and bit-packed, against the sample's raw bytes. Its residuals are bit-packed at once, never cascaded |
| `fastlanes.rle`             | `RleEncodingDecoder`             | `RleEncodingEncoder`             | ✅      | ✅      | Chunk-based RLE. Integers and floats (Rust's int and float RLE schemes); float runs compare raw bits, so -0.0 and NaN payloads round-trip. Cascades values/indices/offsets; the indices never become a `vortex.runend`, as Rust 0.95 bars it there |
| `vortex.patched`            | `PatchedEncodingDecoder`         | `PatchedEncodingEncoder`         | ✅      | ✅      | Primitive PTypes; base + chunked patches (1024-elem blocks)            |
| `vortex.patched.integer`    | `ChunkPatchedEncodingDecoder`    | —                                | ✅      | ❌      | Rust 0.97's chunk-relative patches (`unstable2026.10.0`): a base, `u16` positions local to each 1024-row chunk, the patch values and per-chunk starts. No encoder of its own, as Rust has no scheme for it: `SparseEncodingEncoder` writes it as Rust 0.97's `refine` does when the edition (or a guard-off write) allows the id: the integer sparse scheme around a constant fill. Bit-packing and FoR do not refine to it yet |
| `vortex.patched.float`      | `ChunkPatchedEncodingDecoder`    | —                                | ✅      | ❌      | As `vortex.patched.integer`, over floats, written by `AlpEncodingEncoder`: ALP with its exceptions moved out to the wrapper, their positions, values and chunk starts kept uncompressed, as Rust 0.97's `refine` does |
| `vortex.patched.bool`       | `ChunkPatchedEncodingDecoder`    | —                                | ✅      | ❌      | As `vortex.patched.integer`, over booleans. Read only: no Rust 0.97 scheme writes it |
| `vortex.variant`            | `VariantEncodingDecoder`         | `VariantEncodingEncoder`         | ✅      | ✅      | Canonical container; constant / chunked-of-constants core + optional shredded child. Typed-scalar values only — nested objects need `parquet.variant` (ADR 0014) |
| `vortex.union`              | `UnionEncodingDecoder`           | —                                | ✅      | ❌      | Read only: sparse union, `U8` type ids (nullable iff the union is) + one row-aligned child per variant; in no edition, so never written |
| `vortex.parquet.variant`    | `ParquetVariantEncodingDecoder`  | —                                | ✅      | ❌      | Read only: decodes to a struct `{metadata, value?, typed_value?}` of Apache Variant binaries (Arrow's `arrow.parquet.variant` storage shape), masked by row validity. Writing is not implemented; Java writes typed-scalar variants through `vortex.variant` (ADR 0014) |
| `vortex.zstd_buffers`       | `ZstdBuffersEncodingDecoder`     | —                                | ✅      | ❌      | Read only (`zstd2026.02.0`, opt-in in Rust): each buffer of any wrapped encoding is Zstd-decompressed at its declared alignment, then the inner encoding decodes with its own children. Needs the optional zstd binding, like `vortex.zstd`. Interop-tested against a Rust-written fixture (`scripts/fixtures/zstd-buffers`) |
| `vortex.onpair`             | `OnPairEncodingDecoder`          | `OnPairEncodingEncoder`          | ✅      | ✅      | Utf8 (read: Utf8, Binary), as Rust's `OnPairScheme` matches Utf8 only; `core2026.08.1`, a cascade candidate under the default edition (competes with FSST, as in Rust), each child narrowed by its values |

### Array stats on flat segments

A flat segment's `ArrayNode` tree carries array stats, and Rust's flat layout does not compute them: it keeps
the ones the compressor had cached on the array, and each encoding passes on only some
(#583). The writer mirrors that for every node of the tree the compressor encodes, the root and the children
it cascades into alike:

| Column | Root encoding | Stats written |
|---|---|---|
| integer | `vortex.primitive`, `fastlanes.bitpacked` | `min`, `max`, `is_constant` (only without nulls), `null_count`, `uncompressed_size_in_bytes` |
| float | `vortex.primitive` | `is_constant` (only without nulls), `null_count`, `uncompressed_size_in_bytes`; no bounds |
| bool | `vortex.bool` | `is_constant`, `uncompressed_size_in_bytes` |
| any | any other encoding (`vortex.alp`, `vortex.alprd`, `vortex.fsst`, `vortex.onpair`, `vortex.constant`, `fastlanes.for`, `vortex.dict`, strings, ...) | none |

A parent can set stats on a child it rebuilds around, as Rust's constructors keep what they validate: FSST's codes
offsets carry `is_sorted`, and `min`/`max` (the first and last offset), on top of what their own encoding keeps,
whatever they compressed to, a `vortex.sequence` included, as Rust's `VarBinArray` validation sets them ([#708](https://github.com/dfa1/vortex-java/issues/708)).

So a Java-written string column has no bound in its flat segments, as a Rust-written one has none:
`VortexReader.columnStats()` reports no string `min`/`max` for either, and a string bound lives only in the
zoned layout's stats table. A decimal column's min and max are decoded from the zone table too: `columnStats()` reports them and
zone-map pruning uses them, compared by value at the column's scale.

A primitive without nulls whose values are all equal but would not be smaller as a `vortex.constant` (its scalar's
proto bytes, e.g. one or two small integers) stays `vortex.primitive` and carries only `is_constant`, as Rust's
compressor checks for a constant before computing any other stat ([#709](https://github.com/dfa1/vortex-java/issues/709)).

The nodes below the root follow the same table, plus four shapes of their own: a `vortex.sequence` carries
`is_sorted` and `is_strict_sorted` (false for a falling step), the primitive values of ALP, ALP-RD and bit-packed
patches carry `is_constant = false`, the indices of bit-packed patches (not ALP's) carry `min`, `max` and `null_count`,
which Rust's `compress_patches` computes to narrow them, unless narrowing shrinks their type below the one picked
by the array's length (U8 under 255 values, U16 under 65,535, else U32), as that cast builds a new array ([#821](https://github.com/dfa1/vortex-java/issues/821)), and the `vortex.bool` validity bitmap of a nullable primitive carries `is_constant`
when every row is valid (or none is) and otherwise `min`, `max`, `sum` (the valid-row count) and `null_count`.
`NodeStatsInteropIntegrationTest` compares every flat root, and the whole tree of the numeric columns, against
vortex-jni. The string columns' children (FSST lengths and codes, whose values depend on the trained symbol
table) are not covered there; `ZoneTableFsstInteropIntegrationTest` compares the zone table of string columns whose
bounds FSST compresses, its encodings, stats and buffers byte for byte ([#709](https://github.com/dfa1/vortex-java/issues/709)).
Text is `vortex.varbinview` unless a scheme beats its size (`vortex.varbin` is a binary-only scheme, as in Rust), and that node carries `is_constant`, `null_count` and the size of its views
([#583](https://github.com/dfa1/vortex-java/issues/583)).

### Decode shape

Per [ADR 0010](../adr/0010-lazy-decode.md) and [ADR 0012](../adr/0012-zero-copy-layout-decoding.md), each
decoder falls into one of three shapes:

- **Zero-copy** — output is a view over the memory-mapped file (or a wrapper over child arrays).
  No arena allocation, no per-element copy.
- **Lazy** — output is a `LazyXxxArray` / `ChunkedXxxArray` record that holds the encoded child
  plus the transform parameters. Per-row `getXxx(i)` applies the transform on demand. No
  output buffer is allocated unless a caller explicitly materializes via
  `Array.materialize(arena)`.
- **Materialized** — output is a buffer allocated from `ctx.arena()` populated during `decode()`.
  Required for decompression-style encodings (Bitpacked, Pco, Zstd, etc.) where reading element
  `i` would require decoding a window.

| Encoding ID                 | Now           | Target        | Notes                                                                    |
|-----------------------------|---------------|---------------|--------------------------------------------------------------------------|
| `vortex.primitive`          | Zero-copy     | Zero-copy     | mmap slice                                                               |
| `vortex.bool`               | Zero-copy     | Zero-copy     | mmap slice (bit-packed)                                                  |
| `vortex.null`               | n/a           | n/a           | no per-row data                                                          |
| `vortex.bytebool`           | Zero-copy     | Zero-copy     | `LazyByteBoolArray` — mmap slice read byte-per-row; bitmap on `materialize` |
| `vortex.zigzag`             | Lazy          | Lazy          | `LazyZigZagXxxArray` (I8/I16/I32/I64); broadcast → `LazyConstantXxxArray`, ADR 0010 + 0015 |
| `vortex.constant`           | Lazy          | Lazy          | `LazyConstantXxxArray` (primitive + bool + decimal) + `VarBinConstantArray` (Utf8/Binary); per-row broadcast, no buffer, ADR 0015 |
| `vortex.ext`                | Zero-copy     | Zero-copy     | wraps storage                                                            |
| `vortex.runend`             | Lazy          | Lazy          | `LazyRunEndXxxArray` (primitive + bool) + `VarBinRunEndArray` (Utf8/Binary); run resolved per access, no expansion, ADR 0015 |
| `vortex.varbin`             | Zero-copy     | Zero-copy     | bytes + offsets slices                                                   |
| `vortex.varbinview`         | Lazy          | Lazy          | `VarBinViewArray` — keeps views + data buffers as mmap slices            |
| `vortex.alp`                | Lazy          | Lazy          | `LazyAlpXxxArray`; broadcast → `LazyConstantXxxArray`; patched stays Materialized, ADR 0010 + 0015 |
| `vortex.alprd`              | Lazy          | Lazy          | `LazyAlpRdDoubleArray`/`LazyAlpRdFloatArray` — left/right + patches on access |
| `vortex.dict`               | Lazy          | Lazy          | `DictXxxArray` (numeric) + `VarBinDictArray` (string), ADR 0012. The `vortex.dict` **layout** resolves the same way for any VarBin-shaped values pool — a StringView pool, or any VarBin-backed extension dtype — normalizing a pool no longer than its codes whole and a longer one only up to the entries the codes reach, never the rows; a `vortex.constant` pool collapses to `VarBinConstantArray`. A decimal values pool (Rust 0.95 dict-encodes decimals) is the exception: it is gathered eagerly into a flat `LazyDecimalArray`, every code checked against the pool first |
| `vortex.sparse`             | Lazy          | Lazy          | `LazySparseXxxArray` (primitive + bool) + `VarBinSparseArray` (Utf8/Binary); fill broadcast, patch resolved per access; patch-free range → `VarBinConstantArray`, ADR 0015 |
| `vortex.sequence`           | Lazy          | Lazy          | `LazySequenceXxxArray`; `base + i * multiplier` per access, no buffer, ADR 0015 |
| `vortex.struct`             | Zero-copy     | Zero-copy     | `StructArray` wraps fields                                               |
| `vortex.chunked`            | Lazy          | Lazy          | `ChunkedXxxArray` (primitive/Bool) + `VarBinChunkedArray` (Utf8/Binary), ADR 0012 |
| `vortex.fsst`               | Lazy          | Lazy          | `LazyFsstVarBinArray` — per-row code range is independent, so `getBytes(i)` decompresses only row `i`; `getByteLength`/`forEachByteLength` read the uncompressed-lengths child directly, no decompression at all, ADR 0026 |
| `vortex.list`               | Lazy          | Lazy          | `ListArray` wraps elements + offsets children; shape inherits from child; a validity child yields a `MaskedArray` over it |
| `vortex.listview`           | Lazy          | Lazy          | `ListViewArray` wraps elements + offsets + sizes children; a validity child yields a `MaskedArray` over it |
| `vortex.map`                | Lazy          | Lazy          | `MapArray` wraps the entries child (a `ListViewArray`, or a `MaskedArray` over one when the map is nullable) |
| `vortex.fixed_size_list`    | Lazy          | Lazy          | `FixedSizeListArray` wraps flat elements child; no per-row alloc          |
| `vortex.zstd`               | Materialized  | Materialized  | block decompression                                                      |
| `vortex.masked`             | Zero-copy     | Zero-copy     | wraps inner + validity                                                   |
| `vortex.decimal`            | Lazy          | Lazy          | `LazyDecimalArray` — `BigDecimal` materialized per row on `getDecimal(i)` |
| `vortex.decimal_byte_parts` | Lazy          | Lazy          | `LazyDecimalBytePartsArray` — reassembles byte parts on access           |
| `vortex.decimal_byte_parts.v2` | Lazy      | Lazy          | `LazyDecimalBytePartsArray` with its lower parts — reassembles on access |
| `vortex.widen`              | Materialized  | Lazy          | integer: copied out at the parent width (sign- or zero-extended); decimal: `WidenedDecimalArray` over the child |
| `vortex.datetimeparts`      | Lazy          | Lazy          | `LazyDateTimePartsLongArray` — reassembles parts on access               |
| `vortex.pco`                | Materialized  | Materialized  | range-encoded decompression                                              |
| `fastlanes.bitpacked`       | Materialized  | Materialized  | window unpacks bits                                                      |
| `fastlanes.delta`           | Materialized  | Materialized  | cumulative sum requires sequential decode; output is one arena segment at the ptype's width, and only the chunks the row window touches are reconstructed |
| `fastlanes.for`             | Lazy          | Lazy          | `LazyForXxxArray` (I8/U8/I16/U16/I32/U32/I64/U64), ADR 0010 + 0015      |
| `fastlanes.rle`             | Lazy          | Lazy          | `LazyRleXxxArray` reads run values and the index table straight from their mmapped segments; validity → `OffsetBoolArray`; empty → `LazyConstantXxxArray`, ADR 0015 |
| `vortex.patched`            | Materialized  | Materialized  | inner is full base + chunked patches (1024-elem blocks, lane-window-sorted); per-row access requires 2 laneOffsets reads + binary search inside the chunk window, so eager scatter wins for full scans |
| `vortex.patched.integer`   | Materialized  | Materialized  | base copied, then each patch's value and validity scattered over it  |
| `vortex.patched.float`     | Materialized  | Materialized  | base copied, then each patch's value and validity scattered over it  |
| `vortex.patched.bool`      | Materialized  | Materialized  | base copied, then each patch's value and validity scattered over it  |
| `vortex.variant`            | Lazy          | Lazy          | container wraps constant/chunked core (inner-typed) + optional shredded child |
| `vortex.onpair`             | Materialized  | Materialized  | codes walked in order into one `VarBinOffsetArray`                       |
| `vortex.union`              | Lazy          | Lazy          | `UnionArray` over its decoded type ids and variant children              |

Decompression-style encodings (Bitpacked / Pco / Zstd / Delta) stay Materialized by design —
element-at-`i` requires decoding a window, so they must allocate output (ADR 0010). Their output
can itself be wrapped in a 1:1 lazy transform (e.g. ALP over Bitpacked produces
`LazyAlp(MaterializedXxx)`). Fsst is the one exception: its per-row code range is independent of
every other row, so it stays Lazy instead (ADR 0026).

A scan filtered on a `vortex.dict` layout column skips the chunks of a dictionary none of whose
values satisfies the filter, when a null row cannot satisfy it either, deciding from the values
without reading a code. Rust evaluates a dictionary filter over the values too, but always reads the
codes: results are the same, but a corrupt codes buffer under such a filter goes unreported where
Rust fails the scan. This is a deliberate divergence, for `WHERE col = 'x'` with `x` absent from the
dictionary. The row test `Compute.matcher(ScanFilter)` builds for a string dictionary follows Rust:
the filter is evaluated once per dictionary value per scan, and `u8`/`u16` codes are mapped to the
selected rows in one pass, Rust's `values.take(codes)`.

### Unknown encodings

Files containing unrecognized encoding IDs throw `VortexException` by default. The message names
which [edition](#editions) the id belongs to, or says the id is unknown to every edition if it
belongs to none. Opt
in to passthrough mode to read such files without failing:

```java
ReadRegistry registry = ReadRegistry.builder()
        .registerDefaults()
        .allowUnknown()
        .build();
try (VortexReader vf = VortexReader.open(path, registry)) {
    // columns with unknown encodings are returned as UnknownArray
}
```

## Editions

Frozen, named, additive sets of encoding IDs, each carrying a forever read-compatibility
guarantee once frozen (ADR 0023) — a write-time/read-time policy, not part of the wire format.
`WriteOptions.defaults()` targets the latest frozen `core` edition; see
[the reference doc](reference.md#editions) for the writer/reader integration.

| Edition | Family | Adds |
|---|---|---|
| `core2025.05.0` | `core` | 23 baseline: `fastlanes.bitpacked`/`for`, `vortex.alp`/`alprd`/`bool`/`bytebool`/`chunked`/`constant`/`datetimeparts`/`decimal`/`decimal_byte_parts`/`dict`/`ext`/`fsst`/`list`/`null`/`primitive`/`runend`/`sparse`/`struct`/`varbin`/`varbinview`/`zigzag` |
| `core2025.06.0` | `core` | `vortex.pco`, `vortex.sequence`, `vortex.zstd` |
| `core2025.10.0` | `core` | `fastlanes.rle`, `vortex.fixed_size_list`, `vortex.listview`, `vortex.masked` |
| `core2026.08.0` | `core` | no encoding; Rust adds the `vortex.zoned` layout, which the writer emits from this edition on (older targets get `vortex.stats`) |
| `core2026.08.1` | `core` | `vortex.onpair` |
| `core2026.08.2` | `core` | `vortex.map` |
| `core2026.08.3` | `core` | `vortex.variant`, `vortex.parquet.variant` (read only) — **default write target** |
| `preview2026.08.0` | `preview` | `fastlanes.delta` |
| `preview2026.11.0` | `preview` | `vortex.decimal_byte_parts.v2`, `vortex.widen` (both read only) |
| `unstable2026.10.0` | `unstable` | the `vortex.duration` dtype, which vortex-java reads and writes; `vortex.patched.{integer,float}`, which it reads and writes through the integer sparse and ALP schemes' refine, and `vortex.patched.bool`, which it reads only, as no Rust scheme writes it (see the encoding table); `vortex.fixed_size_binary` and the `vortex.enum` dtype, which it neither reads nor writes yet. A draft that never freezes |
| `zstd2026.02.0` | `zstd` | `vortex.zstd_buffers` (read only; buffer-level Zstd for GPU decode; declared by Rust's `vortex-zstd` plugin, opt-in) |

Mirrors Rust's `vortex-edition` declarations at the pinned vortex-jni release (0.97.0);
`EditionCatalogParityIntegrationTest` fails the build on drift. `core` editions are frozen with a
forever read-compatibility guarantee; `preview` holds opt-in components not yet adopted by `core`;
`zstd` is declared by Rust's `vortex-zstd` plugin crate rather than the core declarations, and is
never enabled by default; `unstable` has no compatibility guarantee at all.
Zone maps follow the edition too. A write targeting `core2026.08.0` or later (the default)
emits Rust's `vortex.zoned` with fixed 8192-row zones and the aggregate set vortex-jni writes;
earlier targets emit the legacy `vortex.stats` table Rust 0.96 writes over the same zones and
repartitioned chunks (max, min with their `_is_truncated` flags, null count, NaN count for floats,
no sum), byte for byte as vortex-jni writes it for that edition. Up to 0.22 vortex-java wrote one
legacy zone per `writeChunk` batch with a sum, as older Rust did; those files still read and prune,
and Calcite's zone-sum push-down still answers `sum` from them. vortex-java
readers from 0.12.1 read `vortex.zoned`; before this release they placed a dictionary column's
`vortex.zoned` zones by its code chunks rather than the stride, which can mis-attribute zone stats
when the chunk count happens to equal the zone count, so read new files with this release or later.

Per-column encoder choice (`WriteOptions.withColumnEncoding`) mirrors Rust's
`WriteStrategyBuilder::with_field_writer` with a compressor restricted to chosen schemes, but is
narrower: a Rust field writer replaces the column's whole layout strategy, while vortex-java
keeps the column's zone map and chunking and only restricts its encodings.

`fastlanes.delta` and `vortex.patched` are in no edition: as in Rust, only a write with the guard
off (`WriteOptions.withoutEditions()`) may emit them. Rust editions also gate layouts, extension
dtypes and zone-map aggregates; vortex-java's catalog models array encodings and the extension dtypes
Rust's edition declarations list (`vortex.date`, `vortex.time`, `vortex.timestamp`, `vortex.uuid`,
`vortex.duration`), and gates both. Dtypes declared by Rust's extension crates (`vortex.json`,
`vortex.st.*`) are not modeled yet, so not gated ([#548](https://github.com/dfa1/vortex-java/issues/548)). (Upstream
additionally records each edition's minimum *Rust* Vortex release; that number belongs to a
different implementation's release train and isn't surfaced in any vortex-java API.)

## Extension types

Extension dtypes wrap a primitive storage array with a logical-id tag plus optional
metadata. The Rust catalog lives in
[`vortex-array/src/extension/`](https://github.com/vortex-data/vortex/tree/develop/vortex-array/src/extension);
each subdir below names a canonical extension id and its on-disk shape.

Read-side extensions live in `io.github.dfa1.vortex.reader.extension` (write-side encoders
implement `ExtensionEncoder` in the writer module). Both are registered on their registry, the
built-ins by `registerDefaults()`, as Rust registers an `ExtVTable` on the session. Each spec
extension is a singleton with typed decode methods on the concrete impl — grab the singleton
directly:

```java
DType.Extension dtype = (DType.Extension) schema.field(ColumnName.of("birthdays"));
List<LocalDate> values = DateExtensionDecoder.INSTANCE.decodeAll(dtype, chunk.column(ColumnName.of("birthdays")));
```

End-to-end round-trip — write a `List<LocalDate>`, read it back:

```java
var schema = DType.structBuilder()
        .field(ColumnName.of("birthdays"), DateExtensionDecoder.INSTANCE.dtype(false))
        .build();
writer.writeChunk(c -> c.put(ColumnName.of("birthdays"), dates));              // Collection auto-routed

try (var iter = reader.scan(ScanOptions.all());
     Chunk chunk = iter.next()) {
    List<LocalDate> back = chunk.as(ColumnName.of("birthdays"), LocalDate.class);
}
```

`Chunk.as(name, Class)` decodes through the `ExtensionDecoder` registered for the column's id
(`LocalDate` ↔ `vortex.date`, `LocalTime` ↔ `vortex.time`, `Instant` ↔ `vortex.timestamp`,
`UUID` ↔ `vortex.uuid`, plus any registered third-party type). Both sides run the registered
`validate(DType.Extension)` — Rust's `validate_dtype` — on every extension dtype, at
`VortexWriter.create` and at open, and on the dtypes embedded in Variant metadata. The four
built-ins apply Rust's `deserialize_metadata` + `validate_dtype` rules
(`ExtensionId.WellKnown#validate`): `vortex.date` Days → `I32`, Milliseconds → `I64`;
`vortex.time` s/ms → `I32`, μs/ns → `I64`; `vortex.timestamp` metadata ≥ 3 bytes with a
UTF-8 zone and `I64` storage; `vortex.uuid` 0–1 metadata bytes (a known version) over
`FixedSizeList(non-null U8, 16)`. An extension dtype must carry its metadata field, empty when
there is none, as Rust requires; the writer always emits it. As in Rust, the metadata is parsed when
the file opens (a malformed one refuses the file) and kept typed; a timestamp's zone is kept as the
string the file stores, so a zone this JDK's database does not know still opens and round-trips,
and only `TimestampMetadata#zone()` parses it; an id nothing parses keeps its bytes (`OpaqueMetadata`, Rust's
`ForeignExtMetadata`).

`ExtensionId` is a sealed `WellKnown`/`Custom` type like `EncodingId`: the spec ids
(`VORTEX_DATE`, `VORTEX_TIME`, `VORTEX_TIMESTAMP`, `VORTEX_UUID`) plus any third-party id.
The ids the vortex-jni session registers by default are `ExtensionId.WellKnown`: besides the
four above, `vortex.json` and the `vortex.st.*` geometries (`wkb`, `point`, `linestring`,
`polygon`, `multipoint`, `multilinestring`, `multipolygon`, `box`). A file with one of them opens
without a decoder and the column reads as its storage — JSON text as `Utf8`, WKB as `Binary`,
geometries as GeoArrow coordinate structs and lists — validated with Rust's storage rules (the
spatial CRS metadata is not decoded). Java has no JSON or geometry domain type, so `Chunk.as`
refuses them.

As in Rust, opening a file with any other extension id that has no registered decoder fails
(`VortexException`; Rust: "No such DType extension ID"), unless
`ReadRegistry.Builder#allowUnknown()` is set — then the id round-trips verbatim through
`DType.Extension`'s raw `String` field and the column reads as its storage array, Rust's
`ForeignExtDType`. vortex-jni 0.97.0 exposes no `allow_unknown`, so it cannot read a file with a
custom extension id at all. A blank id, or one with a control character, fails the read with
`VortexException` (Rust accepts any string).

| Extension id        | Impl                   | Storage                                         | Metadata                                  | Round-trip |
|---------------------|------------------------|-------------------------------------------------|-------------------------------------------|------------|
| `vortex.date`       | `DateExtension`        | `I32` days (Arrow `Date32`) or `I64` milliseconds (`Date64`) since 1970-01-01 | 1 byte: `TimeUnit` (Days or Milliseconds) | ✅ (writes Days) |
| `vortex.time`       | `TimeExtension`        | I32 (s/ms) or I64 (μs/ns) since midnight        | 1 byte: `TimeUnit`                        | ✅          |
| `vortex.timestamp`  | `TimestampExtension`   | I64 epoch count in the recorded `TimeUnit`      | unit byte + u16 LE tz_len + UTF-8 tz      | ✅          |
| `vortex.uuid`       | `UuidExtension`        | `FixedSizeList(Primitive(U8), 16)`              | none                                      | ✅          |
| `vortex.json`       | _none (storage)_       | `Utf8`                                          | empty                                     | storage    |
| `vortex.st.*`       | _none (storage)_       | `Binary` (wkb) or GeoArrow coordinate `Struct`/`List` | spatial protobuf (not decoded)       | storage    |
| _custom ids_        | _registered decoder_   | _whatever the column declares_                  | _opaque bytes_                            | ✅ when registered; storage with `allowUnknown()` |

`TimeUnit` (see [`extension/datetime/unit.rs`](https://github.com/vortex-data/vortex/blob/develop/vortex-array/src/extension/datetime/unit.rs))
encodes precision in the first metadata byte:

| Value | Unit         |
|-------|--------------|
| 0     | Nanoseconds  |
| 1     | Microseconds |
| 2     | Milliseconds |
| 3     | Seconds      |
| 4     | Days         |

For unsupported extension ids the inspector falls back to a placeholder cell
(`<GenericArray ext<vortex.X>>`); the underlying storage array still decodes
correctly via the primitive accessors, callers just have to format the value
themselves.

## S3 Fixture Status (v0.88.0)

> **Note:** the oracle round-trip suite is pinned to `v0.88.0/` (current Rust
> release). The bucket reuses identical fixture file names across versions but
> rewrites the bytes, so the local cache is version-keyed; bump the
> `RustFixtures.VERSION` constant in the integration tests and refresh this section
> when a newer set is published.

Cross-language round-trips tested against Rust-written fixture files hosted at
`s3://vortex-compat-fixtures/v0.88.0/arrays/`.

| Fixture                             | Status |
|-------------------------------------|--------|
| `primitives.vortex`                 | ✅      |
| `alp.vortex`                        | ✅      |
| `bitpacked.vortex`                  | ✅      |
| `booleans.vortex`                   | ✅      |
| `constant.vortex`                   | ✅      |
| `for.vortex`                        | ✅      |
| `fsst.vortex`                       | ✅      |
| `runend.vortex`                     | ✅      |
| `sequence.vortex`                   | ✅      |
| `varbin.vortex`                     | ✅      |
| `struct_nested.vortex`              | ✅      |
| `null.vortex`                       | ✅      |
| `bytebool.vortex`                   | ✅      |
| `zigzag.vortex`                     | ✅      |
| `datetime.vortex`                   | ✅      |
| `dict.vortex`                       | ✅      |
| `sparse.vortex`                     | ✅      |
| `varbinview.vortex`                 | ✅      |
| `chunked.vortex`                    | ✅      |
| `rle.vortex`                        | ✅      |
| `alprd.vortex`                      | ✅      |
| `decimal.vortex`                    | ✅      |
| `decimal_byte_parts.vortex`         | ✅      |
| `datetimeparts.vortex`              | ✅      |
| `list.vortex`                       | ✅      | Covered by a vortex-jni-written file instead (`RustListsInteropIntegrationTest`: nulls, empty and varying-length lists) |
| `listview.vortex`                   | ✅      | Covered by a vortex-jni-written file instead (`RustListsInteropIntegrationTest`) |
| `fixed_size_list.vortex`            | ✅      |
| `zstd.vortex`                       | ✅      |
| `tpch_lineitem.compact.vortex`      | ✅      | Full scan of every column compared against vortex-jni |
| `tpch_lineitem.regular.vortex`      | ✅      | Full scan of every column compared against vortex-jni |
| `tpch_orders.compact.vortex`        | ✅      | Full scan of every column compared against vortex-jni |
| `tpch_orders.regular.vortex`        | ✅      | Full scan compared against vortex-jni, including its `vortex.onpair` string columns |
| `pco.vortex`                        | ✅      |
| `clickbench_hits_5k.compact.vortex` | ✅      |
| `clickbench_hits_5k.regular.vortex` | ✅      | Full scan of every Utf8 column (`vortex.onpair`) compared against vortex-jni |
| `masked.vortex`                     | ❓      | No fixture through v0.88.0, and vortex-jni's writer folds validity into each encoding rather than emitting `vortex.masked` for nullable primitive, string, struct or list input |
| `patched.vortex`                    | ❓      | No fixture through v0.88.0; `vortex.patched` is in no edition, so vortex-jni's default writer never emits it |
| `variant.vortex`                    | ✅      | No fixture through v0.88.0; covered instead by `ParquetVariantInteropIntegrationTest`, which has vortex-jni write an Arrow `arrow.parquet.variant` column (`vortex.variant` over `vortex.parquet.variant`, plain and shredded) |
| `map.vortex`                        | ✅      | New in v0.86.1; also covered directly (both directions, nullable) by the vortex-jni oracle (issue #351) |

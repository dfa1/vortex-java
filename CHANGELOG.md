# Changelog

All notable changes to **vortex-java** are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- Linux on ARM (aarch64, e.g. AWS Graviton) is tested on every change, Rust interop included, next to Linux and Windows on x64 and macOS on Apple silicon. ([#952](https://github.com/dfa1/vortex-java/pull/952))

### Changed
- Scans are faster: bit-packed integer columns up to 2× and real files 7–24%, Zstd-compressed strings 1.75×, dictionary-encoded string lengths 1.5×. ([#922](https://github.com/dfa1/vortex-java/issues/922), [#924](https://github.com/dfa1/vortex-java/issues/924), [#925](https://github.com/dfa1/vortex-java/issues/925), [#926](https://github.com/dfa1/vortex-java/issues/926))
- The CLI and JDBC driver `-all` jars are attached to the GitHub release instead of published to Maven Central. ([#946](https://github.com/dfa1/vortex-java/issues/946))

### Fixed
- A bit-packed chunk of more than 2^31 rows reads every value instead of zeros past that row. ([#922](https://github.com/dfa1/vortex-java/issues/922))
- A crafted OnPair column fails as `VortexException` instead of exhausting memory. ([#923](https://github.com/dfa1/vortex-java/issues/923))
- A dictionary-encoded column whose null rows hold out-of-range codes reads, as Rust reads it, instead of failing. ([#959](https://github.com/dfa1/vortex-java/pull/959))
- Crafted ALP-RD, decimal, bool and sequence columns fail as `VortexException` instead of a raw JDK exception, as Rust rejects them. ([#958](https://github.com/dfa1/vortex-java/pull/958))
- A crafted file can no longer inject log lines, terminal escapes or megabyte-long text through a `VortexException` message. ([#495](https://github.com/dfa1/vortex-java/issues/495))

## [0.23.1] — 2026-12-18

### Added
- SQL reads list columns as `ARRAY` and struct columns as `ROW`, with field access such as `person.info.age`, and compares whole structs by value in `DISTINCT`, `GROUP BY`, set operations and joins. ([#899](https://github.com/dfa1/vortex-java/issues/899), [#928](https://github.com/dfa1/vortex-java/issues/928))
- `JdbcImporter` imports `STRUCT` columns, their type declared with `JdbcImportOptions.withColumnType`. ([#898](https://github.com/dfa1/vortex-java/issues/898))

### Changed
- Scans are faster: sparse integer and boolean columns and dictionaries holding nulls up to 1.7×, Pco columns up to 9×, OnPair strings 1.4×, and sequence, constant and run-length encoded columns too. ([#901](https://github.com/dfa1/vortex-java/issues/901), [#920](https://github.com/dfa1/vortex-java/issues/920), [#921](https://github.com/dfa1/vortex-java/issues/921), [#923](https://github.com/dfa1/vortex-java/issues/923))

### Fixed
- A scan filter `isNull`/`isNotNull` on a nullable struct column sees the struct's null rows. ([#919](https://github.com/dfa1/vortex-java/pull/919))

## [0.23.0] — 2026-12-13

### Added
- vortex 0.97 parity: reads its `vortex.patched.*` encodings, and writes them with the unstable edition. ([#891](https://github.com/dfa1/vortex-java/pull/891))
- `JdbcImporter` imports `ARRAY` columns as lists. ([#898](https://github.com/dfa1/vortex-java/issues/898))

### Changed
- vortex 0.97 parity: the compressor picks sparse, run-end, OnPair, delta and ALP as vortex 0.97 does, and compact writes cut wide text into ~1 MiB Zstd frames. ([#889](https://github.com/dfa1/vortex-java/pull/889), [#890](https://github.com/dfa1/vortex-java/pull/890))
- SQL matches names in any case and has PostgreSQL's functions (`repeat`, `lpad`, …), as DuckDB does. ([#897](https://github.com/dfa1/vortex-java/issues/897))
- Scans of sparse and ALP-RD float columns are up to 1.8× faster. ([#905](https://github.com/dfa1/vortex-java/issues/905))

### Fixed
- SQL is now checked against Rust's `vortex-sqllogictest` suite on every build ([#893](https://github.com/dfa1/vortex-java/issues/893)), and orders floats as DuckDB does in filters, `MIN`/`MAX`, `ORDER BY`, windows, joins and `CASE`, where `NaN`, infinities and `-0.0` gave wrong answers or failed. ([#894](https://github.com/dfa1/vortex-java/pull/894), [#895](https://github.com/dfa1/vortex-java/issues/895), [#896](https://github.com/dfa1/vortex-java/issues/896), [#902](https://github.com/dfa1/vortex-java/pull/902), [#908](https://github.com/dfa1/vortex-java/issues/908), [#909](https://github.com/dfa1/vortex-java/issues/909))
- Float filters order `NaN` by its sign and bits, as Rust's `total_cmp` does. ([#902](https://github.com/dfa1/vortex-java/pull/902))

## [0.22.1] — 2026-12-12

### Added
- `ScanOptions.withSelection(ScanSelection.include(rows...))` or `.exclude(rows...)` reads or skips rows by file position, skipping chunks it keeps no row of, as Rust's `ScanBuilder::with_selection`. ([#841](https://github.com/dfa1/vortex-java/issues/841))

### Changed
- Mostly-null uuid and fixed-size-list columns read hundreds of times faster: a sparse list is decoded by copying its valid rows into place instead of row by row through scalars. ([#880](https://github.com/dfa1/vortex-java/pull/880))
- Writes run about 8% faster: zone statistics and bit-packing's value histogram run in loops the JIT vectorizes. ([#868](https://github.com/dfa1/vortex-java/pull/868))
- Dictionary-encoded integer and float columns read faster, gathering their values in one loop per code width; a two-column read of the NYC taxi file runs about 35% faster. ([#868](https://github.com/dfa1/vortex-java/pull/868))
- `ArrowExport` decodes fixed-width columns straight into the Arrow buffers and `ArrowImport` reads each validity bitmap once, making both about 8% faster. ([#868](https://github.com/dfa1/vortex-java/pull/868))
- Full scans of run-end and nullable dictionary columns run faster, filling each run at once and combining validity bitmaps a byte at a time; a TPC-DS `store_sales` scan runs about 25% faster. ([#869](https://github.com/dfa1/vortex-java/pull/869))

### Fixed
- A write targeting an edition before `core2026.08.0` writes the legacy `vortex.stats` zone map as Rust 0.96 does, byte for byte as vortex-jni writes it, and reads such zones on their stride. ([#885](https://github.com/dfa1/vortex-java/pull/885))
- Filtered scans on a uuid or fixed-size byte-list column work, ordering the bytes unsigned as Rust does, prune zones on their min and max, and `columnStats()`/`columnZoneStats()` report those bounds, where the filter threw and the bounds were missing. ([#884](https://github.com/dfa1/vortex-java/pull/884))
- `ArrayStats` compares, hashes and prints a `byte[]` min, max or sum by content, so two summaries of the same binary or byte-list column are equal. ([#883](https://github.com/dfa1/vortex-java/pull/883))
- uuid and other fixed-size byte-list columns record each zone's min and max, and a byte list its file min and max, as Rust does, so their zone tables match vortex-jni's byte for byte. ([#882](https://github.com/dfa1/vortex-java/pull/882))
- A nullable extension column declared over a non-nullable storage dtype is written nullable, as Rust ties the two, where its file declared the column non-nullable. ([#879](https://github.com/dfa1/vortex-java/pull/879))
- A nullable fixed-size-list or uuid column with nulls is written as a `vortex.sparse` of its valid rows when that is smaller, as Rust does, and a uuid's validity is no longer under `vortex.masked`. ([#878](https://github.com/dfa1/vortex-java/pull/878))
- A nullable column, or a nested value in one, without a null writes no validity child, as Rust imports it all valid. ([#857](https://github.com/dfa1/vortex-java/issues/857))
- An all-valid validity of 16 rows or fewer, cut from a column with nulls elsewhere, stays a bitmap as Rust keeps it, and an all-null one is no constant with `vortex.constant` excluded. ([#856](https://github.com/dfa1/vortex-java/issues/856))
- Files start with the `VTXF` magic, list every encoding id the editions allow in their footer, sorted, and align each segment and its metadata as Rust does, so primitive, bool, null and fixed-size-list segments are laid out byte for byte as vortex-jni writes them. ([#853](https://github.com/dfa1/vortex-java/issues/853))
- A null column is written as one `vortex.constant` chunk as Rust does, instead of zoned, chunked `vortex.null` flats. ([#852](https://github.com/dfa1/vortex-java/issues/852))
- Fixed-size-list columns compress their elements as Rust does, where they were written plain. ([#855](https://github.com/dfa1/vortex-java/issues/855))
- Nullable bool and fixed-size-list columns keep their validity in their own array as Rust does, instead of under `vortex.masked`. ([#854](https://github.com/dfa1/vortex-java/issues/854))
- List view and map columns compress their elements, offsets and sizes as Rust does, where they were written plain or masked. ([#851](https://github.com/dfa1/vortex-java/issues/851))

## [0.22.0] — 2026-12-09

### Added
- New `vortex-arrow` module exports scans as Apache Arrow vectors with Rust's default type mapping. ([#729](https://github.com/dfa1/vortex-java/issues/729))
- `ArrowImport` writes Arrow batches or a whole Arrow stream as a Vortex file, with Rust's import mapping. ([#840](https://github.com/dfa1/vortex-java/issues/840))
- `ArrowExport` exports a shredded variant column, unshredded into Parquet Variant binaries byte for byte as Rust does, where it used to throw. ([#843](https://github.com/dfa1/vortex-java/issues/843))
- `ArrowExport` exports to a target schema the caller chooses, such as `Utf8` instead of views or an Arrow dictionary built from the Vortex dictionary's codes, as Rust does. ([#842](https://github.com/dfa1/vortex-java/issues/842))
- `ScanOptions.withRowRange(ScanRowRange.of(begin, end))` reads only the rows in that range, decoding no chunk outside it, as Rust's `ScanBuilder::with_row_range`. ([#830](https://github.com/dfa1/vortex-java/issues/830))
- `VortexReader.open(path, arena)`, `ScanOptions.withArena(arena)` and `VortexReader.decodeChunk(index, columns, arena)` put the file mapping and decoded buffers in an arena the caller owns, so every segment a read materializes stays valid, from any thread when the arena is shared, until the caller closes it. ([#769](https://github.com/dfa1/vortex-java/issues/769))

### Changed
- The writer refuses an extension dtype outside its enabled editions, as vortex does: `vortex.duration` needs `unstable2026.10.0` and `vortex.uuid` `core2026.08.3`. ([#827](https://github.com/dfa1/vortex-java/issues/827))
- The patch indices of a bit-packed array carry the min, max and null count vortex writes on them. ([#821](https://github.com/dfa1/vortex-java/issues/821))
- A constant primitive array too small to store as a constant carries only Rust's constant flag in its stats, so the zone table of a text column matches what vortex writes. ([#709](https://github.com/dfa1/vortex-java/issues/709))
- A filtered scan skips the row test of a condition that a chunk's zone statistics prove true for every row, so time-range queries over time-sorted data run about 20% faster. ([#815](https://github.com/dfa1/vortex-java/pull/815))
- An equality filter on a dictionary-encoded column no longer allocates a lookup table of up to 64 KB on every scan. ([#815](https://github.com/dfa1/vortex-java/pull/815))
- Integers are left unpacked when bit-packing saves a single bit, as vortex 0.96 does. ([#808](https://github.com/dfa1/vortex-java/pull/808))
- Frame-of-reference competes on its measured size over four sampled blocks, as vortex 0.96 does, instead of an estimate from the value range. ([#808](https://github.com/dfa1/vortex-java/pull/808))
- Dictionary values are ordered by descending frequency, as vortex 0.96 orders them, so the most common values take the smallest codes. ([#808](https://github.com/dfa1/vortex-java/pull/808))
- A decimal dictionary marks its nulls in its codes, as vortex 0.96 writes it, instead of in a null dictionary entry. ([#808](https://github.com/dfa1/vortex-java/pull/808))
- The validity of an FSST-compressed text column is compressed like any other, as vortex 0.96 does, instead of a plain bitmap. ([#808](https://github.com/dfa1/vortex-java/pull/808))
- Below a dictionary's values only another dictionary of the same kind is barred, as vortex does, so an FSST-compressed string pool can dictionary-encode its lengths and more sparse text columns get a dictionary layout. ([#808](https://github.com/dfa1/vortex-java/pull/808))
- A field of a nullable struct holds its type's zero, not its value, at the rows the struct hides, as vortex 0.96 writes it. ([#808](https://github.com/dfa1/vortex-java/pull/808))
- A timestamp column is split into date-time parts only when that beats its plain storage on a sample, as vortex 0.96 decides. ([#808](https://github.com/dfa1/vortex-java/pull/808))
- Every dictionary keeps delta and zigzag off its codes and run-end and RLE off its values, as vortex does. ([#809](https://github.com/dfa1/vortex-java/issues/809))

### Fixed
- An all-null chunk of a uuid, json or other extension over non-primitive storage reads as its storage with every row null, as vortex reads it, where it read as a `NullArray` that `ArrowExport` refused. ([#866](https://github.com/dfa1/vortex-java/pull/866))
- A binary array of one value is a `vortex.constant`, as vortex writes it, such as a binary column's zone-table bounds. ([#850](https://github.com/dfa1/vortex-java/issues/850))
- A `vortex.varbin` array's offsets are narrowed and compressed, as vortex does, where they were written as plain 64-bit integers. ([#850](https://github.com/dfa1/vortex-java/issues/850))
- A binary column is never OnPair-encoded and OnPair's codes are narrowed by the tokens they use, as vortex does, so text columns get vortex's encoding tree. ([#850](https://github.com/dfa1/vortex-java/issues/850))
- A uuid or other fixed-size-list column of one value is written as one `vortex.constant`, as vortex writes it, instead of a zoned fixed-size list. ([#862](https://github.com/dfa1/vortex-java/issues/862))
- An extension's storage is compressed at the write's cascade depth instead of one level below, as vortex does, so a timestamp column gets the encodings vortex writes. ([#861](https://github.com/dfa1/vortex-java/issues/861))
- A constant temporal array, such as a zone table's min of one date, is written as a bare `vortex.constant` and a timestamp that is constant never splits into `vortex.datetimeparts`, as vortex writes them. ([#849](https://github.com/dfa1/vortex-java/issues/849))
- The validity of a masked array and of a nullable struct or list, and the values of a bool column, are compressed with Rust's bool schemes and estimates, so they get the encoding vortex writes. ([#828](https://github.com/dfa1/vortex-java/issues/828))
- A null column writes with the default encoders; it failed with "no encoder for dtype: Null" unless the caller passed a `NullEncodingEncoder`. ([#840](https://github.com/dfa1/vortex-java/issues/840))
- A list column given as `ListViewData` writes as a list view without a `vortex.listview` column encoding, instead of failing with a `ClassCastException`. ([#840](https://github.com/dfa1/vortex-java/issues/840))
- Files with a `vortex.duration` column, which vortex 0.96 writes for an Arrow `Duration`, open and read as `java.time.Duration`; `DurationDtype` and a `Duration` encoder write them under the `unstable2026.10.0` edition. ([#827](https://github.com/dfa1/vortex-java/issues/827))
- A constant uuid, JSON or geometry column, which vortex writes when every row is equal, no longer fails to read with "constant extension storage must be primitive". ([#836](https://github.com/dfa1/vortex-java/issues/836))
- A filtered or row-range scan over a variant column no longer fails with "cannot select rows of VariantArray" or "cannot slice shared array". ([#837](https://github.com/dfa1/vortex-java/issues/837))
- A scan over a uuid or geometry column no longer fails with a `ClassCastException` when the file's columns are chunked on different boundaries. ([#835](https://github.com/dfa1/vortex-java/issues/835))
- A scan over an F16 column no longer fails with "cannot slice shared array" when the file's columns are chunked on different boundaries. ([#834](https://github.com/dfa1/vortex-java/issues/834))
- A nullable struct keeps its own validity when read, so a null struct row is no longer read as a struct of null fields, and a one-field struct reads as a struct. ([#825](https://github.com/dfa1/vortex-java/issues/825))
- Files written by vortex 0.96 read again: an array with no metadata, such as a string column with 8-bit offsets, no longer fails with "missing metadata". ([#808](https://github.com/dfa1/vortex-java/pull/808))
- A dictionary column whose codes are not integers, or are nullable under a non-nullable column, is refused when the file opens, as vortex 0.96 refuses it, instead of being read with guessed codes. ([#808](https://github.com/dfa1/vortex-java/pull/808))

## [0.21.2] — 2026-12-04

### Security
- The optional zstd dependency is now 0.18, which bundles zstd 1.6.0 (CVE-2026-124851). ([#806](https://github.com/dfa1/vortex-java/pull/806))

### Build
- CI goes green in about 5 minutes instead of 8–11, for contributors' pull requests too: test classes run concurrently, and checkstyle and javadoc run once. ([#792](https://github.com/dfa1/vortex-java/pull/792), [#793](https://github.com/dfa1/vortex-java/pull/793), [#794](https://github.com/dfa1/vortex-java/pull/794), [#805](https://github.com/dfa1/vortex-java/pull/805))

## [0.21.1] — 2026-11-29

### Added
- `ParquetImporter`, `CsvImporter` and `JdbcImporter` return the `WriteSummary` of the file they write. ([#728](https://github.com/dfa1/vortex-java/issues/728))
- Files Rust writes under its opt-in `preview2026.11.0` edition now read: `vortex.widen` and `vortex.decimal_byte_parts.v2`. ([#662](https://github.com/dfa1/vortex-java/issues/662))

### Changed
- The edition catalog matches Rust 0.95: `fastlanes.delta` joins `preview2026.08.0`, and `preview2026.11.0` and the `unstable` family are declared. ([#662](https://github.com/dfa1/vortex-java/issues/662))

### Fixed
- Float columns Rust compresses with Pco's FloatMult mode now decode to Rust's values instead of wrong numbers and NaN. ([#787](https://github.com/dfa1/vortex-java/issues/787))
- A Pco chunk combining Conv1 delta with a non-Classic mode is refused instead of decoding to wrong values. ([#788](https://github.com/dfa1/vortex-java/pull/788))
- List, map and fixed-size-list columns are cut into Rust's ~1 MB chunks of 8192-row blocks instead of one chunk per batch, so a list column such as Raincloud `coig`'s `conversations` is chunked as Rust chunks it. ([#723](https://github.com/dfa1/vortex-java/issues/723))
- The codes offsets of a `vortex.fsst` node carry the sorted flag and the bounds Rust writes on them, whatever they compress to. ([#708](https://github.com/dfa1/vortex-java/issues/708))
- A malformed zone table claiming more zones than its layout covers reports no zone stats instead of running the heap out. ([#779](https://github.com/dfa1/vortex-java/pull/779))
- A malformed `vortex.fsst` symbol table is rejected as Rust rejects it instead of escaping as an `IndexOutOfBoundsException`. ([#786](https://github.com/dfa1/vortex-java/pull/786))
- A `fastlanes.rle` array claiming more rows than its indices cover is rejected as in Rust instead of escaping as an `ArrayIndexOutOfBoundsException`. ([#786](https://github.com/dfa1/vortex-java/pull/786))
- A file whose layout row counts disagree, which a 2 KB file can use to make a scan loop for good or allocate petabytes, is rejected at open as in Rust. ([#786](https://github.com/dfa1/vortex-java/pull/786))
- An HTTP range response is read no further than the range, so a hostile server can no longer fill the heap with an oversized body. ([#786](https://github.com/dfa1/vortex-java/pull/786))
- Over HTTP, footer, layout and dtype blobs outside the file are rejected before they are requested, as on a local file. ([#786](https://github.com/dfa1/vortex-java/pull/786))

## [0.21.0] — 2026-11-28

### Added
- Parquet export writes `Struct`, `List`, `FixedSizeList` and `Map` columns as Parquet groups, and an unsupported column fails with a `VortexException` naming it. ([#721](https://github.com/dfa1/vortex-java/issues/721))
- `vortex rewrite` re-encodes a file with the current writer. ([#749](https://github.com/dfa1/vortex-java/pull/749))
- `Chunk.prefetch` and `VortexHandle.prefetch` start the range requests of several columns together over HTTP, merged into few requests, and an HTTP handle keeps the segments it has read. ([#744](https://github.com/dfa1/vortex-java/issues/744))

### Fixed
- A chunk of 723,200 rows or more is sampled as whole, aligned 1024-row chunks, as Rust 0.95 samples it, so its encodings are the ones Rust picks. ([#774](https://github.com/dfa1/vortex-java/pull/774))
- A decimal chunk is dictionary-encoded when Rust 0.95's estimate prefers a dictionary to byte parts, as Rust writes it. ([#773](https://github.com/dfa1/vortex-java/pull/773))
- A Rust-written `vortex.dict` over decimals, as Rust 0.95 writes a zone table's decimal bounds, now reads instead of failing. ([#773](https://github.com/dfa1/vortex-java/pull/773))
- A text column more than 90% null is written as `vortex.sparse` when Rust 0.95 would write it so, keeping only its valid rows. ([#772](https://github.com/dfa1/vortex-java/pull/772))
- A nullable text column written as FSST keeps its validity as a plain bitmap, as Rust 0.95 writes it, instead of compressing it. ([#772](https://github.com/dfa1/vortex-java/pull/772))
- The values of a text dict layout can dictionary-encode their own parts, such as FSST's lengths, as Rust 0.95 does. ([#772](https://github.com/dfa1/vortex-java/pull/772))
- A malformed `vortex.decimal` node that Rust 0.95 rejects now fails the read too: a buffer that is not exactly one value per row, an under-aligned buffer, a validity child on a non-nullable column, or a value outside the precision at a non-canonical width. ([#662](https://github.com/dfa1/vortex-java/issues/662))
- A column whose rows all hold one value, null included, is written as one constant chunk, as Rust 0.95 writes it, instead of zoned 8192-row chunks. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- A dict layout holds up to 2 MiB of values before the writer starts the next dictionary, as in Rust 0.95, instead of 1 MiB. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- A zone map's metadata is byte for byte what Rust 0.95 writes: a statistic without options, such as the null count, carries an empty options field. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- A low-cardinality decimal column is written as a dict layout, as Rust 0.95 writes it. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- A nullable column's validity is compressed as Rust 0.95 compresses it, run-end or sparse where that is smaller, instead of always a plain bitmap. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- An integer chunk can be dictionary-encoded inside its compression, as Rust 0.95 allows everywhere but a dict layout's codes. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- An ALP-RD array with exceptions records where each 1024-row chunk's patches start, as Rust 0.95 writes it. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- A float dictionary inside a column's compression orders its values as Rust 0.95 does. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- A nullable timestamp column is written as its compressed storage when that is smaller than its date-time parts, as Rust 0.95 writes it, instead of always as date-time parts. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- A string column is dictionary-encoded when a trial dictionary of the whole chunk wins, as Rust 0.95 decides it, instead of whenever under half its values are distinct. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- An RLE array's indices are never run-end encoded, as in Rust 0.95, so nullable columns of wide runs are written as run-end, as Rust writes them. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- Frame of reference is never used below a dictionary's codes, as in Rust, so run ends under dict codes are bit-packed, as Rust writes them. ([#768](https://github.com/dfa1/vortex-java/pull/768))
- A decimal column that Rust 0.95 writes as a dict layout now reads its values instead of failing. ([#763](https://github.com/dfa1/vortex-java/pull/763))
- A list, fixed-size list, map or struct column that Rust 0.95 writes as a constant or sparse chunk now reads its values instead of failing. ([#762](https://github.com/dfa1/vortex-java/pull/762))
- A string column whose first 8192 rows hold a single value is written as plain chunks, as Rust does, instead of a dict layout up to 9% bigger. ([#722](https://github.com/dfa1/vortex-java/issues/722))
- A Rust-written `vortex.varbin` column with 8- or 16-bit offsets, as Rust writes a data buffer under 64 KiB, reads its values instead of failing. ([#721](https://github.com/dfa1/vortex-java/issues/721))
- A Parquet import no longer fails on a null struct holding a required list or struct field. ([#721](https://github.com/dfa1/vortex-java/issues/721))
- An unexpected HTTP status now reports the server's own explanation and `Retry-After`, so a Hugging Face rate limit (`429`) says what to do instead of just the code. ([#743](https://github.com/dfa1/vortex-java/issues/743))
- `vortex inspect` over HTTP fetches only the end of each segment, several at a time, instead of the whole file, and shows a progress bar. ([#743](https://github.com/dfa1/vortex-java/issues/743))
- `vortex view` no longer freezes while it fetches data over HTTP: it shows a loading spinner, `q` quits at once, and it fetches only the columns on screen. ([#744](https://github.com/dfa1/vortex-java/issues/744))
- A decimal min or max in a flat node's stats is decoded as a `BigDecimal` instead of text, so a filtered scan can prune on it and `columnStats()` reports it. ([#710](https://github.com/dfa1/vortex-java/issues/710))
- A `vortex.uuid` column's file statistics carry its min and max, as Rust writes them from 0.92, and `WriteSummary` reports them as `UUID`s. ([#730](https://github.com/dfa1/vortex-java/pull/730))
- Opening a file over HTTP follows redirects (`Redirect.NORMAL`), so hosts that answer with a 302/307 to their storage CDN (e.g. Hugging Face's `/resolve/`) work. ([#742](https://github.com/dfa1/vortex-java/issues/742))
- A `416` to the opening suffix `Range` retries once with the total from `Content-Range: bytes */<total>`, so files smaller than 65 KiB open from servers (e.g. Hugging Face's storage) that reject over-long suffix ranges. ([#741](https://github.com/dfa1/vortex-java/issues/741))

### Changed
- A struct column is written as Rust's `vortex.struct` layout, each field chunked and compressed on its own, so files are smaller and a reader can prune one field. ([#724](https://github.com/dfa1/vortex-java/issues/724))
- Tested against vortex-jni 0.95.0, up from 0.91.0. ([#730](https://github.com/dfa1/vortex-java/pull/730), [#768](https://github.com/dfa1/vortex-java/pull/768))

### Contributors
- Thanks to @bfs2021 for the HTTP redirect and `416` retry fixes ([#741](https://github.com/dfa1/vortex-java/issues/741), [#742](https://github.com/dfa1/vortex-java/issues/742)), and to @prajwalpoojari04 ([#754](https://github.com/dfa1/vortex-java/pull/754)), @Contributerr27 ([#757](https://github.com/dfa1/vortex-java/pull/757)) and @jay23606 ([#770](https://github.com/dfa1/vortex-java/pull/770)) for their cleanups.

## [0.20.0] — 2026-11-10

### Changed
- `EncodeContext` has a new last component, `trace`, so code calling its canonical constructor passes `EncodeTrace.NONE`. ([#601](https://github.com/dfa1/vortex-java/issues/601))
- **Breaking:** `ArrayStats` moves from `io.github.dfa1.vortex.reader` to `io.github.dfa1.vortex.core.model`, and `ArrayStats.fromFbs` becomes `ArrayStatsParser.parse`. ([#664](https://github.com/dfa1/vortex-java/issues/664))
- Writes are about 6% faster: a segment is summed only for the legacy `vortex.stats` zone map, the one that records the sum. ([#712](https://github.com/dfa1/vortex-java/pull/712))

### Removed
- `CompressorBuilder#seed(long)` of the `vortex-fsst` module: training takes Rust's fixed sample, not a seeded one. ([#583](https://github.com/dfa1/vortex-java/issues/583))

### Fixed
- FSST symbol tables are trained as Rust's `fsst-rs` 0.7 does, so a text column without a null gets Rust's FSST encoding byte for byte, its offsets a `vortex.sequence` where Rust's cascade finds one. ([#583](https://github.com/dfa1/vortex-java/issues/583))
- `VortexReader.columnStats()` reports the min and max of a decimal column, and a decimal filter compares by value instead of by the long it truncates to. ([#583](https://github.com/dfa1/vortex-java/issues/583))
- A nullable text column without a null is written without a validity, as Rust writes it, instead of under `vortex.masked` (with cascading on). ([#650](https://github.com/dfa1/vortex-java/issues/650))
- The nulls of a nullable text field in a Rust-written list of structs read back as nulls instead of empty strings. ([#650](https://github.com/dfa1/vortex-java/issues/650))
- A nullable text column with nulls keeps its validity in its text encoding instead of under `vortex.masked`, and FSST trains on its valid rows only, so it is written as Rust writes it, byte for byte (with cascading on). ([#650](https://github.com/dfa1/vortex-java/issues/650))
- 8-bit, 16-bit and `F32` columns get Rust's dict layout when its probe picks one, so a nullable low-cardinality `SMALLINT` is written up to 30% smaller. ([#651](https://github.com/dfa1/vortex-java/issues/651))
- A filtered read of a decimal column whose flat node carries min/max stats no longer fails with `VortexException`; those bounds are not used for pruning. ([#583](https://github.com/dfa1/vortex-java/issues/583))
- A struct with duplicate field names now fails with `VortexException` when it is built, at any nesting level; the writer used to check only top-level names. ([#696](https://github.com/dfa1/vortex-java/pull/696))
- **Breaking:** a `Double`, `Float` or `BigDecimal` filter operand on an integer column fails with `VortexException`, as vortex-jni does, instead of being truncated so that `x >= 1.5` matched `x = 1`. ([#701](https://github.com/dfa1/vortex-java/issues/701))
- A `vortex.variant` column whose shredded dtype has a control character in a field or variant name fails with `VortexException` instead of `IllegalArgumentException`. ([#694](https://github.com/dfa1/vortex-java/issues/694))
- Written files carry the per-column file statistics (min, max, null and NaN counts, uncompressed size) in the footer, as vortex-jni 0.91 writes them. ([#664](https://github.com/dfa1/vortex-java/issues/664))
- A column written as one chunk has no `vortex.chunked` layout around it, as Rust writes it. ([#711](https://github.com/dfa1/vortex-java/pull/711))
- An integer or float dictionary inside the cascade, such as a zone table's min column, orders its values as Rust does, so its codes and their encoding are Rust's. ([#651](https://github.com/dfa1/vortex-java/issues/651))

### Added
- JDK Flight Recorder events for file open, HTTP range requests, segment decode and encode, chunk filtering, writer back-pressure and the compressor's scheme choices, which mirror Rust's compressor trace. ([#601](https://github.com/dfa1/vortex-java/issues/601))
- `VortexWriter.finish()` returns a `WriteSummary` with the file size, row count and each column's compressed size and statistics, so a write needs no read to learn them; `close()` after it does nothing. ([#664](https://github.com/dfa1/vortex-java/issues/664))

## [0.19.1] — 2026-11-07

### Changed
- `VortexWriter` is split into smaller internal parts and writes byte-identical files. ([#663](https://github.com/dfa1/vortex-java/issues/663))

### Fixed
- An uncompressed write (`WriteOptions.cascading(0)`) of a nullable bool or struct column writes the file instead of failing with "no inner encoding". ([#689](https://github.com/dfa1/vortex-java/pull/689))
- An uncompressed write of a timestamp column from a Parquet import stores the timestamps instead of failing with "Argument is not an array". ([#689](https://github.com/dfa1/vortex-java/pull/689))
- `vortex.onpair` compression collects its codes in off-heap chunks and keeps them as `int`s instead of sizing a `long` array for one code per input byte, lowering its peak memory on large text chunks. ([#657](https://github.com/dfa1/vortex-java/issues/657))
- Parquet import closes a chunk once its text and binary reach 64 MiB, so a wide-string file such as `websight-v01` no longer runs out of heap at `-Xmx8g`. ([#657](https://github.com/dfa1/vortex-java/issues/657))
- The array stats on a flat segment's root node are the ones Rust keeps: integers under `vortex.primitive` and `fastlanes.bitpacked` carry min, max, `is_constant`, `null_count` and the uncompressed size, and every other encoding carries none, so a Java-written string column reports no flat `min`/`max`, as a Rust-written one. ([#583](https://github.com/dfa1/vortex-java/issues/583))
- The child nodes of a flat segment carry the array stats Rust keeps: a sequence its sorted flags, a nullable integer's validity bitmap its true count, and patch values `is_constant = false`. ([#583](https://github.com/dfa1/vortex-java/issues/583))
- The zone table of a column holds Rust's shape: no validity or mask on a column without nulls, and a constant bool stays a `vortex.bool` until the constant is smaller. ([#583](https://github.com/dfa1/vortex-java/issues/583))
- Text columns stay `vortex.varbinview`, Rust's canonical form, unless a scheme is smaller, and a `vortex.varbin` is only chosen for binary. ([#583](https://github.com/dfa1/vortex-java/issues/583))
- A numeric column keeps its dict layout past 2,048 distinct values, admitted by Rust's probe on its first 8,192 rows and starting a new dictionary at 65,535 entries as Rust does. ([#649](https://github.com/dfa1/vortex-java/issues/649))
- A text column keeps its dict layout past 32,768 distinct values, starting a new dictionary at 65,535 entries or 1 MiB as Rust does, and is admitted by its first 8,192 rows. ([#650](https://github.com/dfa1/vortex-java/issues/650))
- The compact preset writes text columns as zstd frames of 8192 values, as Rust does, so a row-range scan decompresses only the frames it overlaps. ([#636](https://github.com/dfa1/vortex-java/issues/636))
- A nullable decimal column keeps its validity in its own encoding, or has none when every row is valid, instead of a `vortex.masked` wrapper, and a column of equal decimals is one constant, as Rust writes them: decimal zone-stats tables are smaller. ([#646](https://github.com/dfa1/vortex-java/issues/646))
- `VortexAggregates` summarizes a `U64` column exactly: `MIN`, `MAX` and `SUM` compare and add unsigned instead of failing past 2^63. ([#665](https://github.com/dfa1/vortex-java/issues/665))
- A list column's elements and offsets are compressed by the cascade, and a nullable list or struct keeps its validity as a child instead of a `vortex.masked` wrapper, as Rust does: nested columns are smaller. ([#648](https://github.com/dfa1/vortex-java/issues/648))
- SQL reads a `U64` column as `DECIMAL(20, 0)`, so values past 2^63 show correctly instead of failing. ([#665](https://github.com/dfa1/vortex-java/issues/665))
- Parquet export writes a decimal column as a Parquet `DECIMAL` instead of failing, so a Parquet import followed by an export is lossless. ([#655](https://github.com/dfa1/vortex-java/issues/655))
- A string or binary chunk past 2 GiB no longer aborts the write when `vortex.onpair` is a candidate: it steps aside and another string encoding takes the chunk, as with a Parquet import of `websight-v01`. ([#643](https://github.com/dfa1/vortex-java/issues/643))
- Parquet import reads Snappy-compressed files, the default of Spark, parquet-rs and DuckDB, instead of failing for lack of `snappy-java`. ([#645](https://github.com/dfa1/vortex-java/issues/645))
- A decimal column's values are narrowed and compressed under `vortex.decimal_byte_parts`, as Rust does, instead of stored as plain 64-bit integers: TPC-H's decimal columns are 2.5 to 16 times smaller. ([#644](https://github.com/dfa1/vortex-java/issues/644))
- A nullable timestamp column holding nulls is written as `vortex.datetimeparts` with the validity on its days part, as Rust writes it, instead of `vortex.ext` over a masked i64. ([#627](https://github.com/dfa1/vortex-java/issues/627))
- A timestamp column's `vortex.datetimeparts` parts are narrowed as Rust narrows them, so runny days with nulls run-length encode (9% smaller files), and its zone-stats bounds stay plain storage when splitting them is no smaller. ([#634](https://github.com/dfa1/vortex-java/issues/634))
- A pre-epoch timestamp column is split into `vortex.datetimeparts` as Rust splits it, with negative seconds and sub-seconds, so vortex-jni's filters on a Java-written file return the right rows. ([#634](https://github.com/dfa1/vortex-java/issues/634))
- A Rust-written timestamp column whose `vortex.datetimeparts` parts all fit in a byte (day 0, at most 255 seconds and 255 sub-second ticks) reads instead of failing with missing metadata. ([#634](https://github.com/dfa1/vortex-java/issues/634))
- A string or binary column whose FSST codes pass 2 GiB in one chunk, such as large audio blobs, writes and reads back instead of failing with an integer overflow. ([#629](https://github.com/dfa1/vortex-java/issues/629))
- A string or binary chunk past 2 GiB writes and reads back as `vortex.varbin`, `vortex.varbinview` and compact `vortex.zstd` too, and Rust-written `varbin` columns with `u32` offsets past 2 GiB read instead of failing as out of range. ([#633](https://github.com/dfa1/vortex-java/issues/633))
- Parquet import reads a `DECIMAL` column as a Vortex decimal with its precision and scale, in all four physical encodings, and names the column of one wider than Vortex's 76 digits; `INT32`/`INT64` ones lost their scale and the byte-array ones failed. ([#628](https://github.com/dfa1/vortex-java/issues/628))
- Parquet import keeps the nulls of a nullable `TIMESTAMP` column instead of failing as if the column were `REQUIRED`. ([#627](https://github.com/dfa1/vortex-java/issues/627))

## [0.19.0] — 2026-11-01

### Performance
- A filter on a timestamp column compares each chunk's values in one pass instead of row by row, about 7× faster on a one-hour window over the NYC taxi pickups. ([#616](https://github.com/dfa1/vortex-java/pull/616), [#620](https://github.com/dfa1/vortex-java/pull/620))
- A filtered scan copies the matching rows into flat arrays, as Rust's `filter` does, instead of reading them through a per-row index lookup, and allocates up to 11× less. ([#602](https://github.com/dfa1/vortex-java/issues/602))
- Scanning an integer column with a dict layout folds its codes against the dictionary instead of expanding every row first, about 16% faster on a two-column taxi scan. ([#603](https://github.com/dfa1/vortex-java/pull/603))
- Folding dict-encoded float columns and scan windows reads their buffers directly, about 3% faster on a two-column taxi scan. ([#600](https://github.com/dfa1/vortex-java/pull/600))

### Added
- A CSV import schema can declare any integer type from `I8` to `U64`, range-checked per value, and `F32`; an unsupported type fails in `withSchema` instead of at the first chunk. ([#593](https://github.com/dfa1/vortex-java/pull/593))
- `ScanIterator.chunkStats` is public: each chunk's own array stats, which carry a string column's exact min/max where the zone map only bounds it. ([#608](https://github.com/dfa1/vortex-java/pull/608))
- `vortex explore` shows what is in a file: null %, min/max and a zone sparkline per column at once, then each column's total, mean, distinct count and value counts or histogram, served to the browser or written to one HTML file with `--html`. ([#608](https://github.com/dfa1/vortex-java/pull/608))

### Changed
- **Breaking:** `RowFilter` is renamed `ScanFilter`, matching `ScanOptions`. ([#598](https://github.com/dfa1/vortex-java/pull/598))
- **Breaking:** a filtered scan returns only the rows that match, and a limit counts those rows, as Rust's scan does; the filter only skipped whole chunks before, so a scan returned their non-matching rows too and a limit could cut matching ones. ([#598](https://github.com/dfa1/vortex-java/pull/598))
- **Breaking:** `ScanOptions.filter()` and `limit()` return `Optional<ScanFilter>` and `Optional<ScanLimit>`, as Rust's `ScanBuilder` holds them; `withLimit` takes a `ScanLimit`, and `NO_LIMIT`, `ScanOptions.limit(long)`, `rowFilter()`, `hasFilter()` and `hasLimit()` are gone. ([#598](https://github.com/dfa1/vortex-java/pull/598))
- **Breaking:** CSV import stores an empty cell in a number or boolean column as null instead of `0` or `false`, so inferred number and boolean columns are now nullable (read through `MaskedArray`), and an empty cell or a missing column fails the import where the schema declares the column non-nullable. ([#592](https://github.com/dfa1/vortex-java/issues/592))
- **Breaking:** the shared non-nullable dtypes move from `DType` to the new `DTypes` class: `DTypes.I64`, `DTypes.UTF8`, … ([#624](https://github.com/dfa1/vortex-java/pull/624))
- **Breaking:** an extension dtype's metadata is a typed `ExtensionMetadata` record instead of a `MemorySegment`, parsed when a file opens and serialized when it is written, as Rust does: `TimeUnitMetadata` for date and time, `TimestampMetadata` (its zone kept as stored) for timestamp, `OpaqueMetadata` for bytes nothing parses, and a third-party record through `ExtensionDecoder#parseMetadata` and `ExtensionEncoder#serializeMetadata`. ([#625](https://github.com/dfa1/vortex-java/pull/625))
- **Breaking:** `DType.Extension#extensionId()` is an `ExtensionId` instead of a `String`; build one with `ExtensionId.VORTEX_DATE` or `ExtensionId.parse("acme.money")`. ([#626](https://github.com/dfa1/vortex-java/pull/626))
- **Breaking:** `MemorySize` moves from `io.github.dfa1.vortex.core.model` to `io.github.dfa1.vortex.core.io`. ([#625](https://github.com/dfa1/vortex-java/pull/625))

### Fixed
- Two threads first using `DType` at the same time no longer deadlock the JVM, as they could when, for example, two Parquet imports started together. ([#624](https://github.com/dfa1/vortex-java/pull/624))
- ALP writes patch values that are all equal as a `vortex.constant`, as Rust does. ([#619](https://github.com/dfa1/vortex-java/pull/619))
- Bit-packing writes its patches as Rust does: indices and per-1024-value chunk offsets narrowed to the smallest unsigned type that holds them, and equal values as a `vortex.constant`. ([#619](https://github.com/dfa1/vortex-java/pull/619))
- The cascade tries encodings in Rust's registration order, so a tie between two equally small encodings goes the way Rust breaks it. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- ALP-RD packs its left and right parts at the dictionary's widths, as Rust does, instead of narrower widths that made it win where Rust picks a dictionary. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- ALP on an `F32` column compresses its encoded integers through the cascade, as Rust does for both float widths, instead of storing them raw. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- A nullable integer or float column keeps its validity in the encoding that stores its values instead of a `vortex.masked` wrapper, as Rust writes it, so the cascade and the dict layout pick what Rust picks. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- Zone stats tables are compressed with integer dictionaries among the candidates, as Rust's stats compressor has them. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- Run-end ends and RLE indices and offsets are stored in the narrowest unsigned type that holds them, as Rust narrows them, instead of fixed `u32`, `u16` and `u64`. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- Frame-of-reference bit-packs its residuals directly, as Rust's FoR scheme does, instead of letting the cascade pick another encoding for them. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- The cascade costs a child encoding by what it encodes to, as Rust does, not by its estimate, which made it pick run-end where Rust picks RLE. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- The cascade keeps an encoding only when it comes out smaller than the raw array, as Rust does, so a short column no longer bit-packs into more bytes than it holds. ([#604](https://github.com/dfa1/vortex-java/issues/604))
- An all-null chunk is written as one null `vortex.constant`, as Rust writes it, instead of a masked constant `0`. ([#594](https://github.com/dfa1/vortex-java/pull/594))
- An all-null chunk stored as a null constant (as vortex-jni writes it) reads as a masked array with every row null, like any nullable chunk, instead of a `NullArray` that the CLI, SQL and Parquet export failed on. ([#594](https://github.com/dfa1/vortex-java/pull/594))
- An all-null date, time, timestamp or uuid chunk is written as a bare null `vortex.constant`, as Rust writes it, without a `vortex.ext` around it. ([#595](https://github.com/dfa1/vortex-java/pull/595))
- An all-null decimal chunk reads as a masked array too, and a filter selects every row of an all-null uuid or list chunk for `IS NULL`, where it selected none. ([#595](https://github.com/dfa1/vortex-java/pull/595))
- A non-null integer or float column gets a dict layout only when the compressor picks a dictionary for its first 8192 rows, as Rust's writer decides, so a column that bit-packs better is no longer dictionary-encoded. ([#599](https://github.com/dfa1/vortex-java/pull/599))
- The writer cuts string and nullable columns into the same chunks as vortex-jni 0.89, which measures its 8192-row blocks by the bytes their rows reference. ([#596](https://github.com/dfa1/vortex-java/pull/596))
- `filter` and `select --where` on the command line work on a nullable column, where they failed; a null row matches no comparison, as in SQL. ([#593](https://github.com/dfa1/vortex-java/pull/593))
- The command line prints sizes past 1 GiB in GB, TB, PB or EB, where a 2.3 GB file read as `2179.1 MB`. ([#608](https://github.com/dfa1/vortex-java/pull/608))

## [0.18.1] — 2026-10-22

### Added
- `VortexWriter` accepts a `Utf8` column as its UTF-8 bytes (`byte[][]`), skipping the per-string encoding; malformed UTF-8 is rejected. ([#590](https://github.com/dfa1/vortex-java/pull/590))

### Changed
- **Breaking:** SQL identifiers are quoted with double quotes, as IntelliJ and DBeaver generate them, instead of back-ticks, so opening a table or sorting its grid works; write `"date"` where you wrote `` `date` ``. ([#588](https://github.com/dfa1/vortex-java/pull/588))
- **Breaking:** the `ScanIterator` constructor and the reader's Pco helpers (`PcoTansDecoder`, `PcoBin`, `LeBitReader`) are no longer public, and the built-in extension codecs are reached only through their `INSTANCE`. ([4ba6ea12](https://github.com/dfa1/vortex-java/commit/4ba6ea12))
- CSV import is about 40% faster: it parses bytes instead of `String`s and overlaps parsing with writing; the delimiter must be an ASCII character. ([#590](https://github.com/dfa1/vortex-java/pull/590))
- SQL `ORDER BY ... LIMIT` on a string column is up to 3 times faster: rows that cannot make the top are ranked by their bytes without building a `String`, and a chunk stored in the opposite order is read backward. ([#575](https://github.com/dfa1/vortex-java/pull/575))

### Fixed
- A dictionary-encoded string column written for a target before `core2026.08.0` orders its min/max by UTF-8 bytes, as Rust does, not UTF-16. ([#590](https://github.com/dfa1/vortex-java/pull/590))

## [0.18.0] — 2026-10-20

### Added
- `vortex-jdbc-driver` is a `jdbc:vortex:<dir>` JDBC driver in one self-contained jar, so IntelliJ, DBeaver and other SQL tools can query a directory of `.vortex` files. ([#566](https://github.com/dfa1/vortex-java/issues/566))
- `VortexSchemaFactory` builds the Calcite schema from a `jdbc:calcite:model=...` URL, so SQL tools can query a directory of `.vortex` files without Java code. ([#566](https://github.com/dfa1/vortex-java/issues/566))
- `VortexCalcite.connect(Path)` and `VortexCalciteOptions` expose every `.vortex` file in a directory as a SQL table. ([#566](https://github.com/dfa1/vortex-java/issues/566))
- `Compute.matcher` returns a `RowSelection`, whose `nextSelected(long)` jumps to the next selected row instead of testing each one. ([#580](https://github.com/dfa1/vortex-java/pull/580))
- `Compute.matcher(RowFilter)` gives the row test of each chunk of one scan, evaluating a dictionary the chunks share once. ([#576](https://github.com/dfa1/vortex-java/pull/576))
- `DecimalArray.getUnscaledLong(long)` reads a decimal's unscaled value without building a `BigDecimal`. ([#563](https://github.com/dfa1/vortex-java/pull/563))
- `Compute.groupedAggregate(Chunk, ColumnName, RowFilter, ColumnName)` folds an aggregate per value of a dictionary-encoded string, boolean or integer column. ([#555](https://github.com/dfa1/vortex-java/pull/555))
- `Chunk.slice(offset, length)` gives a zero-copy view of a row range. ([#550](https://github.com/dfa1/vortex-java/pull/550))
- The Calcite adapter tells the planner each table's row count, so join order and costing use the real table size. ([#550](https://github.com/dfa1/vortex-java/pull/550))
- `Compute.matcher(Chunk, RowFilter)` lowers a filter once per chunk and returns a row test, for callers that test many rows. ([#552](https://github.com/dfa1/vortex-java/issues/552))
- `vortex.json` and the `vortex.st.*` geometry columns open without a decoder and read as their storage, as vortex-jni reads them. ([#547](https://github.com/dfa1/vortex-java/pull/547))
- The CLI takes `--allow-unknown` to open files with extension types it has no decoder for, and CSV `ExportOptions.withReadRegistry` picks the registry an export opens the file with. ([#547](https://github.com/dfa1/vortex-java/pull/547))
- Custom extension types: register an `ExtensionDecoder` on `ReadRegistry` and an `ExtensionEncoder` on `WriteRegistry`, with a `validate` hook on both sides, and `Chunk.as` decodes any registered type. ([#530](https://github.com/dfa1/vortex-java/issues/530))

### Changed
- **Breaking:** `ArrayStats` has one component per field of Rust's array stats, so `minExact`, `maxExact`, `isSorted`, `isStrictSorted`, `isConstant`, `uncompressedSizeInBytes` and `nanCount` are read from the file and `trueCount` is gone (a bool column's true count is its `sum`). ([#581](https://github.com/dfa1/vortex-java/pull/581))
- **Breaking:** `VortexWriter.create` refuses a nullable root struct: Rust reads a nullable struct only with a validity child the writer never wrote, so such files were unreadable outside vortex-java. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- **Breaking:** a file that does not embed its dtype is refused when it opens, as Rust refuses it unless the caller supplies the dtype, instead of failing the scan with `NullPointerException`. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- **Breaking:** every FlatBuffer in a file is verified before it is read, as Rust verifies it, so corrupt file metadata fails with `VortexException`, and like Rust the reader now refuses tables nested more than 64 deep. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- **Breaking:** `VarBinDictArray` and `VarBinConstantArray` are final classes instead of records, with the same accessors. ([#551](https://github.com/dfa1/vortex-java/issues/551))
- **Breaking:** opening a file with an extension id that has no registered decoder fails unless `ReadRegistry.Builder#allowUnknown()` is set, as in Rust; the column then reads as its storage array. ([#530](https://github.com/dfa1/vortex-java/issues/530))
- **Breaking:** `vortex.date`, `vortex.time`, `vortex.timestamp` and `vortex.uuid` dtypes are checked as Rust checks them (time unit, storage type, metadata) when writing and reading, and a file whose extension dtype has no metadata field is refused, as Rust refuses it. ([#547](https://github.com/dfa1/vortex-java/pull/547))
- **Breaking:** `DateExtensionDecoder.decode` and `decodeAll` take the column's `DType.Extension`, which carries the time unit. ([#547](https://github.com/dfa1/vortex-java/pull/547))
- **Breaking:** `ExtensionDecoder` is generic in its domain type and declares `domainType()` and `decodeAll(DType.Extension, Array)`. ([#530](https://github.com/dfa1/vortex-java/issues/530))
- **Breaking:** `ExtensionId` is a sealed `WellKnown`/`Custom` type like `EncodingId`, so third-party extension ids can be named, and `ExtensionId.parse` returns the id instead of an `Optional`. ([#530](https://github.com/dfa1/vortex-java/issues/530))
- SQL `WHERE` on a dictionary-encoded string column visits only the matching rows, up to a third faster for a selective `=` or `IN`. ([#580](https://github.com/dfa1/vortex-java/pull/580))
- SQL `WHERE col = 'x'` on a dictionary-encoded string column is about twice as fast, and skips the column's rows entirely when `x` is not in the dictionary. ([#576](https://github.com/dfa1/vortex-java/pull/576))
- SQL `SELECT DISTINCT` of one dictionary-encoded string column with `ORDER BY ... LIMIT` is about a third faster: it ranks the dictionary values the rows use instead of every row. ([#574](https://github.com/dfa1/vortex-java/pull/574))
- A scanned `Chunk` decodes each column the first time it is read, so SQL `ORDER BY ... LIMIT` over a wide table is about 13% faster. ([#574](https://github.com/dfa1/vortex-java/pull/574))
- SQL `SELECT DISTINCT ... ORDER BY ... LIMIT n` keeps only the first distinct rows during the scan instead of hashing every row, and `ORDER BY` on a column stored in the opposite order is up to 3.5 times faster. ([#572](https://github.com/dfa1/vortex-java/pull/572))
- SQL `ORDER BY` with no `LIMIT` over a large table returns its first rows without sorting the whole table first. ([#570](https://github.com/dfa1/vortex-java/pull/570))
- SQL `SUM` and `AVG` of a decimal column, grouped or not, are 4 to 6 times faster: they are totalled exactly as unscaled longs in the scan instead of by Calcite with a `BigDecimal` per row. ([#563](https://github.com/dfa1/vortex-java/pull/563))
- SQL `COUNT(DISTINCT col)` is up to 4 times faster: distinct values are counted in the scan, integers by their bits in a primitive map, instead of Calcite hashing a boxed value per row. ([#562](https://github.com/dfa1/vortex-java/pull/562))
- A SQL `WHERE` comparing a `SMALLINT` or `TINYINT` column with a literal is pushed into the scan and its aggregates, instead of being left to Calcite because of the cast Calcite adds. ([#560](https://github.com/dfa1/vortex-java/pull/560))
- SQL `MIN`/`MAX` of a date, time or timestamp column is answered from zone maps, and scans read those columns without building a `java.time` object per row. ([#559](https://github.com/dfa1/vortex-java/pull/559))
- The Calcite adapter declares `TIME` and `TIMESTAMP` columns with millisecond precision, so `getString` shows the milliseconds the values carry. ([#559](https://github.com/dfa1/vortex-java/pull/559))
- SQL `LIKE 'prefix%'` on a string column is about 5 times faster: it is pushed into the scan as a string range that prunes chunks, instead of being matched by Calcite row by row. ([#558](https://github.com/dfa1/vortex-java/pull/558))
- SQL `ORDER BY ... LIMIT n` is up to 9 times faster: the first rows are kept in a bounded heap during the scan instead of sorting the whole table. ([#557](https://github.com/dfa1/vortex-java/pull/557))
- SQL `GROUP BY` on a dictionary-encoded string column is 10 to 30 times faster: rows are counted and summed per dictionary code instead of being built one by one for Calcite. ([#555](https://github.com/dfa1/vortex-java/pull/555))
- SQL `GROUP BY` on a boolean or integer column is 2 to 4 times faster: rows are folded per group value through a primitive map instead of being built one by one for Calcite. ([#561](https://github.com/dfa1/vortex-java/pull/561))
- A filtered SQL `COUNT`/`MIN`/`MAX` answered from zone maps decodes the zones its filter cuts once per query instead of up to six times. ([#555](https://github.com/dfa1/vortex-java/pull/555))
- The Calcite adapter pushes `IN` lists, comparisons with the literal on the left and `IS NULL` into the scan, so they prune chunks instead of being re-checked row by row. ([#550](https://github.com/dfa1/vortex-java/pull/550))
- The Calcite adapter answers a filtered `COUNT`, `MIN` or `MAX` from Rust's `vortex.zoned` zone maps, the default, decoding only the zones the filter cuts. ([#550](https://github.com/dfa1/vortex-java/pull/550))
- The Calcite adapter reads a table's schema and row count once instead of reopening the file for every planning call. ([#550](https://github.com/dfa1/vortex-java/pull/550))
- Reading strings from a dictionary-encoded column is about 4× faster, and SQL over it about 30% faster: each distinct value is decoded once, not once per row. ([#551](https://github.com/dfa1/vortex-java/issues/551))
- SQL filters on a dictionary-encoded string column are about twice as fast: the filter is evaluated once per dictionary value, as in Rust, not once per row. ([#552](https://github.com/dfa1/vortex-java/issues/552))
- Writing high-cardinality string columns is about 6% faster: their min/max is found by comparing the UTF-8 bytes the encoder already holds instead of the strings. ([#565](https://github.com/dfa1/vortex-java/issues/565))

### Fixed
- **Breaking:** `DType.Decimal` refuses a precision outside 1 to 76 or a scale above the precision, as Rust does, so the writer no longer writes decimal columns that Rust and vortex-java cannot read, and a variant's decimal is checked as it is read. ([#571](https://github.com/dfa1/vortex-java/pull/571))
- Files written by vortex-java mark their array min/max as exact, which Rust read as inexact bounds. ([#581](https://github.com/dfa1/vortex-java/pull/581))
- `VortexReader.columnStats()` and SQL `MIN`/`MAX` no longer report a truncated (inexact) bound as a column's minimum or maximum. ([#581](https://github.com/dfa1/vortex-java/pull/581))
- A negative code in a nullable dictionary-encoded column fails with `VortexException` instead of a raw `IndexOutOfBoundsException`. ([#576](https://github.com/dfa1/vortex-java/pull/576))
- The CLI's terminal UI runs on JDK 28, whose arenas no longer over-align `allocate(size)`. ([8858286](https://github.com/dfa1/vortex-java/commit/8858286a1addb5ffca289c42e6106c7395564a57))
- vortex-jni no longer aborts the JVM when it filters a string column vortex-java compressed with FSST, whose symbol table could hold two symbols Rust hashes to one slot, and FSST columns are about 5% smaller. ([#573](https://github.com/dfa1/vortex-java/pull/573))
- Frame-of-reference encoding takes the unsigned minimum of a `u64` column whose values span 2^63 as its reference, as Rust does, instead of a reference that left those values at full width. ([#571](https://github.com/dfa1/vortex-java/pull/571))
- SQL `ORDER BY ... LIMIT` and `GROUP BY` with a few thousand result cells no longer fail with "Code grows beyond 64 KB"; past the limit Calcite scans instead. ([#569](https://github.com/dfa1/vortex-java/pull/569))
- `VortexCalcite.connect` no longer fails with "No suitable driver" when the jar is loaded by its own classloader, as an IDE or application server does. ([#566](https://github.com/dfa1/vortex-java/issues/566))
- A file whose array FlatBuffer holds a corrupt offset fails the read with `VortexException` instead of `IndexOutOfBoundsException`. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- A column whose dtype does not fit its bit-packed, delta or RLE encoding fails with `VortexException` instead of `ClassCastException`, and an empty RLE boolean chunk reads. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- A struct dtype missing its field names or types, or a struct layout whose children do not match its fields, is rejected when the file opens, as Rust does, instead of failing the scan with `ArrayIndexOutOfBoundsException`. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- An empty `vortex.runend` array reads instead of being refused as an empty ends buffer. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- A `vortex.zstd_buffers` array whose wrapped encoding id holds a control character fails with `VortexException` instead of `IllegalArgumentException`. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- A constant `u8`, `u16` or `u32` column past the signed range of its width is written so vortex-jni reads it; its value was written sign-extended, which Rust refuses. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- `vortex.sequence` is written only where Rust writes it: not for empty or constant data, nor for a step that overflows the column type (a decreasing unsigned column, an `i8` step of 255), and unsigned values past the signed range are written so vortex-jni reads them. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- A file whose encoded child holds fewer values than its array needs, other than the single value of a constant child, fails with `VortexException` instead of dividing by zero or silently repeating values. ([#493](https://github.com/dfa1/vortex-java/issues/493))
- SQL `WHERE` on an `I16`, `U8` or `I8` column no longer fails with a `ClassCastException`. ([#556](https://github.com/dfa1/vortex-java/pull/556))
- SQL `COUNT(DISTINCT col)` and aggregates with a `FILTER (WHERE ...)` clause return the right answer; the statistics push-down returned the row count and ignored the filter. ([#554](https://github.com/dfa1/vortex-java/pull/554))
- SQL `MIN`/`MAX` of a string column whose values fall outside Latin-1 answers instead of failing the query. ([#554](https://github.com/dfa1/vortex-java/pull/554))
- The Calcite adapter reads decimal, binary, date, time, timestamp and uuid columns, and a list, struct, map, union or variant column no longer stops the other columns of its table from being queried. ([#550](https://github.com/dfa1/vortex-java/pull/550))
- An extension dtype read from a file stays usable after its `VortexReader` is closed, instead of failing with "Already closed". ([#550](https://github.com/dfa1/vortex-java/pull/550))
- `vortex count`, `schema`, `stats` and `export` report a malformed file as an error instead of crashing with a stack trace. ([#547](https://github.com/dfa1/vortex-java/pull/547))
- `vortex.date` columns in milliseconds, as Rust writes an Arrow `Date64`, decode to the right dates instead of failing or reading the count as days. ([#547](https://github.com/dfa1/vortex-java/pull/547))
- An extension column with no metadata no longer writes a file Rust refuses to read. ([#547](https://github.com/dfa1/vortex-java/pull/547))
- `VortexWriter.create(…, WriteRegistry)` uses the registry's extension encoders instead of the built-in ones, and a `Collection` for an extension column with no encoder fails with a `VortexException`. ([#530](https://github.com/dfa1/vortex-java/issues/530))

## [0.17.2] — 2026-10-17

### Changed
- Cascading writes allocate about 13% less and run faster, from cheaper ALP-RD encoding, dictionary string statistics and float statistics. ([#543](https://github.com/dfa1/vortex-java/pull/543))
- The opt-in Vector API kernels now sum floats and check 64-bit overflow exactly as Rust does. ([#535](https://github.com/dfa1/vortex-java/issues/535))

## [0.17.1] — 2026-10-11

### Added
- Opt-in Vector API kernels for min/max, sums, run counting, widening and bit-packing, enabled by `--add-modules jdk.incubator.vector` (over 10× faster on byte and short columns); float sums and 64-bit overflow checks differ slightly from Rust's order, see `docs/compatibility.md`. ([#516](https://github.com/dfa1/vortex-java/issues/516))

### Changed
- Pco encodes 16-bit ramps (and any data suiting second-order or higher consecutive delta) about 13× smaller, matching pco 1.0.1. ([#520](https://github.com/dfa1/vortex-java/issues/520))
- Float min/max statistics order `-0.0` before `0.0` and skip `NaN`, and `U64` min/max compare unsigned, as Rust does. ([#516](https://github.com/dfa1/vortex-java/issues/516))

### Fixed
- Float filters follow Rust's total order: `-0.0` is below `0.0` and `NaN` equals itself and is the largest value, so `NaN >= 0.0` now matches. ([#518](https://github.com/dfa1/vortex-java/issues/518))
- Float column sum statistics skip `NaN`, as Rust does. ([#523](https://github.com/dfa1/vortex-java/issues/523))
- Nulls written by Rust come back as null, not as zeros or empty strings, in fixed-size list, FSST, decimal, bytebool, varbinview and delta columns, and a fixed-size list can hold nullable elements or a list, struct or fixed-size list as its element. ([0c910d2f](https://github.com/dfa1/vortex-java/commit/0c910d2f), [4404effe](https://github.com/dfa1/vortex-java/commit/4404effe), [6018bd57](https://github.com/dfa1/vortex-java/commit/6018bd57), [581bf894](https://github.com/dfa1/vortex-java/commit/581bf894), [692c991f](https://github.com/dfa1/vortex-java/commit/692c991f), [7079aed0](https://github.com/dfa1/vortex-java/commit/7079aed0), [c74e7432](https://github.com/dfa1/vortex-java/commit/c74e7432), [07171ffa](https://github.com/dfa1/vortex-java/commit/07171ffa))
- A forced `vortex.sparse` on a column of equal values no longer writes a file Rust refuses to read. ([#519](https://github.com/dfa1/vortex-java/issues/519))

## [0.17.0] — 2026-10-10

### Added
- `WriteOptions#withExecutor(Executor)` compresses columns and chunks concurrently (4.4× on 8 threads). ([#474](https://github.com/dfa1/vortex-java/issues/474))
- `vortex import --compact` and `WriteOptions#withCompact` follow Rust's compact preset: Zstandard for text and Pco for numbers compete in the cascade, e.g. a 4.6M-row ClinVar summary 392 → 251 MB. ([#510](https://github.com/dfa1/vortex-java/pull/510))
- Every `vortex` subcommand takes `--timing`, which prints the elapsed time to stderr without counting the JVM's start-up. ([#507](https://github.com/dfa1/vortex-java/issues/507))
- `vortex select` takes `--where "<expr>"` (repeatable) to print only some columns of the rows that match, e.g. one price column over a time interval. ([#507](https://github.com/dfa1/vortex-java/issues/507))

### Changed
- **Breaking:** all options types (`WriteOptions`, `ScanOptions`, and the CSV, Parquet and JDBC import and export options) have a private constructor: start from `defaults()` (or `ScanOptions.all()`) and adjust with `withXxx`; `ScanOptions` and the import/export options are classes, not records. ([#514](https://github.com/dfa1/vortex-java/pull/514))
- **Breaking:** `WriteOptions#withZstd`, `enableZstd()` and the constructor's `enableZstd` argument are removed: Zstandard now competes for text, with Pco for numbers, through `withCompact` (Rust's compact preset); `withColumnEncoding` still forces `vortex.zstd` on one column. ([#510](https://github.com/dfa1/vortex-java/pull/510))
- **Breaking:** the reader takes `ColumnName` where it took a `String` column name (`ScanOptions`, `RowFilter`, `Chunk#column`, `Chunk#as`, `VortexReader#decodeChunk`, `ScanIterator#columnZoneStats`, `ScanIterator#columnZones`, `StructArray#field`, `DType.Struct#field`, `ZoneReducer#sum`, `Compute#filteredAggregate`, `DType.StructBuilder#field`, the CSV/Parquet `ExportOptions`, Calcite's `VortexTable`), matching the writer. ([#504](https://github.com/dfa1/vortex-java/pull/504))
- **Breaking:** `WriteOptions` is a final class instead of a record. ([#474](https://github.com/dfa1/vortex-java/issues/474))
- Full scans of real files are up to 6× faster (Raincloud, all columns: TPC-DS `store_sales` 0.95 → 5.88 scans/s, IMDB `title` 4.4 → 19.6, green taxi 2025 11.6 → 30.8): run-end, sparse, dictionary and date-time-parts columns decode sequentially, as Rust does, instead of a binary search per row ([#497](https://github.com/dfa1/vortex-java/pull/497)).
- Pco encoding is 3–4× faster (1M random integers 54 → 13 ms, 1M prices 46 → 16 ms): bins come from Rust's quickselect histogram instead of a full sort, the delta encoding is chosen on a sample, random data no longer tries IntMult, and bits are written branch-free a batch at a time. ([#511](https://github.com/dfa1/vortex-java/pull/511), [#513](https://github.com/dfa1/vortex-java/pull/513))
- `vortex import` of a string-heavy file is about 25% faster (a 4.6M-row, 43-column TSV 14.7 → 10.9 s): the columns of a chunk are sized and converted concurrently; the file is byte-identical. ([#508](https://github.com/dfa1/vortex-java/issues/508))
- `vortex import` compresses on the common pool while it parses, about 20% faster (a 4.2M-row CSV 5.2 → 4.2 s); the file is byte-identical. ([#507](https://github.com/dfa1/vortex-java/issues/507))
- Cascading writes are about 9% faster and allocate 11% less. ([#476](https://github.com/dfa1/vortex-java/issues/476))
- `vortex.onpair` strings decode up to 36% faster (Raincloud full scans: BI `corporations` 14.0 → 19.0 scans/s, TPC-H `orders` 69.6 → 85.9): each token is one fixed 16-byte over-copy, as Rust's `onpair` decoder does, and dictionaries are validated as Rust validates them (tokens 1–16 bytes, read padding after the last one) ([#498](https://github.com/dfa1/vortex-java/pull/498)).
- A scan window over a column shared by several windows materializes as a zero-copy view of the decoded column instead of a row-by-row copy (Raincloud full scans up to 51% faster: IMDB `title` 14.9 → 22.5 scans/s, Appian `order` 15.7 → 18.5) ([#502](https://github.com/dfa1/vortex-java/pull/502)).
- Frame-of-reference columns over bit-packed data decode into one buffer instead of two: the reference is added in place to the freshly unpacked values, as Rust does, halving their decode memory (Raincloud full scans 3–9% faster) ([#500](https://github.com/dfa1/vortex-java/pull/500)).
- Bool columns materialize 8 rows per step: a scan-window slice copies its bitmap with byte shifts instead of one lookup per row, and lazy run-end, sparse and chunked bools walk sequentially (Raincloud Appian `order` full scan 11.2 → 13.0 scans/s) ([#499](https://github.com/dfa1/vortex-java/pull/499)).
- Dictionary decode validates its codes 2.3–3.6× faster. ([#484](https://github.com/dfa1/vortex-java/issues/484))
- Bit-packing is about 2.3× faster. ([#484](https://github.com/dfa1/vortex-java/issues/484))
- Delta encode and decode are up to 2× faster. ([#484](https://github.com/dfa1/vortex-java/issues/484))
- `PrimitiveArrays.fromLongs` narrows about 13× faster. ([#484](https://github.com/dfa1/vortex-java/issues/484))

### Fixed
- Pco columns follow Rust: 2^18-value chunks of 8192-value pages, Rust's IntMult filter, delta sample and histogram; integer columns are byte-identical to pco 1.0.1. ([#513](https://github.com/dfa1/vortex-java/pull/513))
- The cascade draws the same compression sample as Rust (its ChaCha12 generator and fixed seed, ported bit for bit), so it picks the encodings Rust picks on borderline columns. ([#507](https://github.com/dfa1/vortex-java/issues/507))
- Integer columns that are an exact arithmetic sequence (timestamps at a fixed step) are written as `vortex.sequence` instead of bit-packed, as Rust does (a 4.2M-row klines file 155 → 128 MB). ([#507](https://github.com/dfa1/vortex-java/issues/507))
- A string column whose every row is the same value is written as `vortex.constant`, as Rust does, instead of a one-entry dictionary (klines `symbol` chunks 366 → 157 B). ([#507](https://github.com/dfa1/vortex-java/issues/507))
- With the global dictionary on, the writer's cascade no longer dictionary-encodes integer chunks (Rust's file writer excludes `IntDictScheme`), and it compresses a float dictionary's value pool through the cascade, as Rust does, instead of writing it raw (klines price columns −0.1 MB each). ([#507](https://github.com/dfa1/vortex-java/issues/507))
- ALP-RD trains its dictionary on the sample Rust's `alp` uses (64 spread runs of 64 values) and ranks ties as Rust does, so the cascade picks it where Rust does (klines `quote_volume` column −0.5 MB). ([#507](https://github.com/dfa1/vortex-java/issues/507))
- ALP-RD stores its exceptions as Rust does (narrowest unsigned index type, plain values, a constant when they are all equal) instead of bit-packing them, so its cost on a sample is no longer inflated and the cascade picks it where Rust does (klines `quote_volume` column −0.7 MB). ([#507](https://github.com/dfa1/vortex-java/issues/507))
- ALP writes its patches as Rust does: indices narrowed to the smallest unsigned type that holds them, plus the per-1024-value chunk offsets. ([#507](https://github.com/dfa1/vortex-java/issues/507))
- `F16` columns work end to end: vortex-jni reads the files vortex-java writes (min/max statistics were `f32` scalars, which Rust rejects), and the constant, dictionary, run-length, sparse and Pco encodings, zone-map pruning, chunked layouts, boxed `Short[]`, CSV and Parquet (`FLOAT16`) export, Parquet import, `vortex filter`/`view`/`tui` and the Calcite adapter (`REAL`) handle them. ([#515](https://github.com/dfa1/vortex-java/issues/515), [f71932c8](https://github.com/dfa1/vortex-java/commit/f71932c8), [cf4ea08f](https://github.com/dfa1/vortex-java/commit/cf4ea08f), [46784db0](https://github.com/dfa1/vortex-java/commit/46784db0), [c2549d75](https://github.com/dfa1/vortex-java/commit/c2549d75), [034a8115](https://github.com/dfa1/vortex-java/commit/034a8115), [908ebc50](https://github.com/dfa1/vortex-java/commit/908ebc50), [6f60cb08](https://github.com/dfa1/vortex-java/commit/6f60cb08), [112ada1d](https://github.com/dfa1/vortex-java/commit/112ada1d), [c9eb9bc2](https://github.com/dfa1/vortex-java/commit/c9eb9bc2), [cd5f039d](https://github.com/dfa1/vortex-java/commit/cd5f039d), [496353ae](https://github.com/dfa1/vortex-java/commit/496353ae))
- A SQL query that reads an `F32` column through the Calcite adapter works; it failed with a `ClassCastException` (`Double` cannot be cast to `Float`). ([2fd785a7](https://github.com/dfa1/vortex-java/commit/2fd785a7))
- A zone-map metadata varint whose 10th byte exceeds 1 is rejected instead of silently truncated. ([#504](https://github.com/dfa1/vortex-java/pull/504))

## [0.16.0] — 2026-10-09

### Changed
- Bit-packing encodes about 45% faster. ([#475](https://github.com/dfa1/vortex-java/issues/475))
- The writer repartitions columns into ~1 MB chunks of 8192-row blocks, as Rust does. ([#470](https://github.com/dfa1/vortex-java/issues/470))
- ALP picks its exponents as Rust's `alp` does. ([#469](https://github.com/dfa1/vortex-java/pull/469))
- Nullable low-cardinality global-dictionary columns store null as a dictionary entry, as Rust does. ([#467](https://github.com/dfa1/vortex-java/pull/467), [#468](https://github.com/dfa1/vortex-java/pull/468))
- Cascading writes are about 35% faster and allocate half as much. ([#465](https://github.com/dfa1/vortex-java/pull/465))
- **Breaking:** `EncodingEncoder#expectedRatio` takes `(DType, ArrayAndStats, EncodeContext)`. ([#464](https://github.com/dfa1/vortex-java/pull/464), [#466](https://github.com/dfa1/vortex-java/pull/466))
- Default writes emit Rust's `vortex.zoned` zone map instead of the legacy `vortex.stats`. ([#447](https://github.com/dfa1/vortex-java/issues/447))
- `WriteOptions.defaults()` cascades up to depth 3, as Rust's writer does. ([#458](https://github.com/dfa1/vortex-java/issues/458))
- **Breaking:** the edition catalog mirrors Rust 0.86.1. ([#441](https://github.com/dfa1/vortex-java/issues/441))
- Default writes target the `core2026.08.3` edition. ([#441](https://github.com/dfa1/vortex-java/issues/441))
- `WriteOptions.withoutEditions()` emits `fastlanes.delta` and `vortex.patched`. ([#441](https://github.com/dfa1/vortex-java/issues/441))
- Nullable low-cardinality string columns dict-encoded per chunk are about 20% smaller. ([2091beb](https://github.com/dfa1/vortex-java/commit/2091beb3))

### Added
- Read Rust's `DType::Union` and `vortex.union`. ([#442](https://github.com/dfa1/vortex-java/issues/442))
- `WriteOptions.withColumnEncoding(column, ColumnEncoding.candidates(...))` restricts a column's encodings, writing about 3.5× faster. ([#461](https://github.com/dfa1/vortex-java/issues/461))
- Read `vortex.parquet.variant`. ([#445](https://github.com/dfa1/vortex-java/issues/445))
- Read `vortex.zstd_buffers`. ([#444](https://github.com/dfa1/vortex-java/issues/444))

### Fixed
- Global dictionaries assign codes in first-seen order, as Rust does. ([#471](https://github.com/dfa1/vortex-java/issues/471))
- Global-dict layouts write `all_values_referenced = false`, as Rust does. ([#473](https://github.com/dfa1/vortex-java/issues/473))
- Float arithmetic sequences are no longer written as `vortex.sequence`, which Rust rejects. ([#472](https://github.com/dfa1/vortex-java/issues/472))
- Integer columns with rare negatives are no longer bit-packed at full width (NYC taxi 60 → 42 MB). ([#466](https://github.com/dfa1/vortex-java/pull/466))
- Batches above ~100 000 rows no longer compress worse than smaller ones. ([#458](https://github.com/dfa1/vortex-java/issues/458))
- `VortexReader#columnStats()` reports min/max for string columns of Rust-written files. ([#447](https://github.com/dfa1/vortex-java/issues/447))
- Zone maps of Rust-written dictionary columns are no longer ignored. ([#447](https://github.com/dfa1/vortex-java/issues/447))
- Filtered scans of Rust-written files no longer skip strings beyond the Basic Multilingual Plane. ([#458](https://github.com/dfa1/vortex-java/issues/458))
- A float column whose first value is NaN no longer records NaN as its min and max. ([#458](https://github.com/dfa1/vortex-java/issues/458))
- File-level `U64` min/max no longer merge values at or above 2^63 as negative. ([#458](https://github.com/dfa1/vortex-java/issues/458))
- Filtered scans prune string and binary columns of Rust-written files. ([#446](https://github.com/dfa1/vortex-java/issues/446))
- Null rows of Rust-written `vortex.varbin` columns no longer read as empty values. ([#444](https://github.com/dfa1/vortex-java/issues/444))
- A corrupt `vortex.zstd` frame fails as `VortexException`. ([#444](https://github.com/dfa1/vortex-java/issues/444))
- Dictionary-encoded Binary columns no longer fail with `ClassCastException`. ([#445](https://github.com/dfa1/vortex-java/issues/445))
- Null rows of Rust-written `vortex.list` columns no longer read as empty lists. ([c27b37ac](https://github.com/dfa1/vortex-java/commit/c27b37ac))
- CSV export handles list-view columns. ([c27b37ac](https://github.com/dfa1/vortex-java/commit/c27b37ac))
- `vortex inspect --html` groups chunks correctly when columns chunk differently. ([6077211c](https://github.com/dfa1/vortex-java/commit/6077211c))
- `vortex.patched` columns of F16 values read. ([#449](https://github.com/dfa1/vortex-java/pull/449))

## [0.15.2] — 2026-10-03

### Added
- `VortexWriter` writes decimal columns. ([#434](https://github.com/dfa1/vortex-java/pull/434))
- Read and write `vortex.onpair`. ([#425](https://github.com/dfa1/vortex-java/issues/425))

### Changed
- Low-cardinality `Binary` columns are written as a global dictionary, as Rust does. ([#443](https://github.com/dfa1/vortex-java/pull/443))
- Cascading writes offer `vortex.zigzag` and `fastlanes.rle`, with Rust's exclusions. ([#436](https://github.com/dfa1/vortex-java/pull/436), [#437](https://github.com/dfa1/vortex-java/pull/437))
- Cascading writes can pick `fastlanes.delta` under an unstable edition. ([#439](https://github.com/dfa1/vortex-java/pull/439))
- The writer run-length encodes float columns. ([#438](https://github.com/dfa1/vortex-java/pull/438))
- Cascading writes compress run-end children further. ([#435](https://github.com/dfa1/vortex-java/pull/435))

### Fixed
- Reading Rust-written decimal columns accepts precision 1–76 and negative scales. ([#433](https://github.com/dfa1/vortex-java/pull/433))
- CSV export handles decimal columns. ([#430](https://github.com/dfa1/vortex-java/pull/430))
- Nullable `vortex.decimal_byte_parts` columns keep their nulls. ([#431](https://github.com/dfa1/vortex-java/pull/431))
- Bool arrays whose bits start mid-byte read correctly. ([#429](https://github.com/dfa1/vortex-java/pull/429))
- The published BOM manages only vortex-java modules and the zstd bindings. ([#427](https://github.com/dfa1/vortex-java/pull/427))
- vortex-jni no longer aborts the JVM on FSST chunks that trained no symbols. ([#425](https://github.com/dfa1/vortex-java/issues/425))
- Full scans of the TPC-H compat fixtures no longer fail slicing decimal, list-view or map columns. ([#424](https://github.com/dfa1/vortex-java/pull/424))
- `vortex inspect --html` lines schema and chunk rows up on a shared grid. ([#423](https://github.com/dfa1/vortex-java/pull/423))

## [0.15.1] — 2026-10-01

### Fixed
- `vortex inspect` shows min/max for Rust-written files. ([#416](https://github.com/dfa1/vortex-java/issues/416))
- `vortex inspect --html` shows value ranges, not code ranges, for dictionary columns. ([#416](https://github.com/dfa1/vortex-java/issues/416))
- vortex-jni no longer aborts the JVM on filtered or row-range reads of vortex-java files. ([#418](https://github.com/dfa1/vortex-java/issues/418))
- Filtered vortex-jni reads of zone-mapped vortex-java files no longer return too few rows. ([#418](https://github.com/dfa1/vortex-java/issues/418))

### Changed
- **Breaking:** removed `WriteOptions#chunkSize`. ([#418](https://github.com/dfa1/vortex-java/issues/418))
- **Breaking (custom encoders):** `EncodeResult` buffers are `EncodedBuffer`s carrying their alignment. ([#418](https://github.com/dfa1/vortex-java/issues/418))

### Added
- `ScanIterator#columnZones(String)` returns each zone-map row with the column rows it covers. ([#416](https://github.com/dfa1/vortex-java/issues/416))

## [0.15.0] — 2026-09-30

### Added
- `inspect --html` names each column's encoding and shows its compression ratio. ([2ee03bc](https://github.com/dfa1/vortex-java/commit/2ee03bc6))
- `inspect --html` writes a self-contained HTML report of a file. ([d62af4f](https://github.com/dfa1/vortex-java/commit/d62af4f9))
- `MIN`/`MAX` over a `VARCHAR` column push down to zone-map stats. ([#406](https://github.com/dfa1/vortex-java/issues/406))

### Changed
- A `vortex.timestamp` column competes as `vortex.datetimeparts`, shrinking timestamp columns. ([#417](https://github.com/dfa1/vortex-java/issues/417))
- **Breaking (custom encodings only):** `ChildSlot` declares its own exclusions. ([#410](https://github.com/dfa1/vortex-java/issues/410))
- The cascade samples ~1% of a chunk with a 1024-row floor, as Rust does, writing about a third faster. ([#410](https://github.com/dfa1/vortex-java/issues/410))
- The write path counts distinct values without boxing. ([#407](https://github.com/dfa1/vortex-java/issues/407), [#408](https://github.com/dfa1/vortex-java/issues/408), [#410](https://github.com/dfa1/vortex-java/issues/410))
- `RunEndEncodingEncoder` cuts write garbage by 26%. ([#407](https://github.com/dfa1/vortex-java/issues/407))
- Scanning a run-end column walks runs instead of binary-searching per row. ([#408](https://github.com/dfa1/vortex-java/issues/408))

### Fixed
- `inspect --html` lists all columns of a struct stored under a single flat layout node. ([0b3f84f](https://github.com/dfa1/vortex-java/commit/0b3f84fa))
- `vortex.varbinview`, `vortex.zstd`, `fastlanes.rle`, `vortex.pco`, `vortex.sparse` and `vortex.patched` write MIN/MAX zone-map stats. ([#417](https://github.com/dfa1/vortex-java/issues/417))
- `vortex.datetimeparts` writes MIN/MAX zone-map stats. ([#417](https://github.com/dfa1/vortex-java/issues/417))
- `vortex.ext` writes MIN/MAX zone-map stats. ([#417](https://github.com/dfa1/vortex-java/issues/417))
- `inspect --html` renders timestamp and date bounds as instants and dates. ([c949ec7](https://github.com/dfa1/vortex-java/commit/c949ec7f))
- `inspect --html` reports an unencoded size and ratio for extension columns. ([efe4f22](https://github.com/dfa1/vortex-java/commit/efe4f22c))
- `vortex.fsst` writes MIN/MAX zone-map stats. ([#417](https://github.com/dfa1/vortex-java/issues/417))
- `vortex.dict` on a primitive column writes the metadata and child order Rust expects. ([#410](https://github.com/dfa1/vortex-java/issues/410))
- `VortexReader#columnStats()` reports MIN/MAX/null count for global-dictionary columns. ([#409](https://github.com/dfa1/vortex-java/issues/409))
- Zone-map chunk pruning works for global-dictionary columns. ([#409](https://github.com/dfa1/vortex-java/issues/409))
- Zone-map chunk pruning no longer prunes chunks whose rows are non-null under a wider zone. ([#409](https://github.com/dfa1/vortex-java/issues/409))
- Floating-point `WHERE` filters no longer let `NaN` satisfy an ordering comparison. ([#406](https://github.com/dfa1/vortex-java/issues/406))

## [0.14.4] — 2026-09-25

### Fixed
- `vortex.listview` accepts a validity child under a non-nullable dtype. ([390fbb9](https://github.com/dfa1/vortex-java/commit/390fbb99))

## [0.14.3] — 2026-09-19

### Changed
- FSST trains and compresses from contiguous row bytes, cutting the live set during a write. ([997ecfe](https://github.com/dfa1/vortex-java/commit/997ecfef))
- FSST's matcher skips symbol probes where no multi-byte symbol can start. ([60c3a5a](https://github.com/dfa1/vortex-java/commit/60c3a5a2))
- `DictEncodingEncoder` abandons its `Utf8` dictionary scan as soon as dict cannot win. ([fa28198](https://github.com/dfa1/vortex-java/commit/fa281986))
- `ArrayStats` counts distinct values without boxing. ([75506bb](https://github.com/dfa1/vortex-java/commit/75506bb9))

## [0.14.2] — 2026-09-13

### Fixed
- Zone-map `MIN`/`MAX` stats are per-zone nullable, so one stats-less chunk no longer disables pruning. ([#378](https://github.com/dfa1/vortex-java/issues/378))
- Encoders write MIN/MAX zone-map stats for the remaining encodings. ([#379](https://github.com/dfa1/vortex-java/issues/379), [#382](https://github.com/dfa1/vortex-java/issues/382), [#384](https://github.com/dfa1/vortex-java/issues/384), [#385](https://github.com/dfa1/vortex-java/issues/385), [#386](https://github.com/dfa1/vortex-java/issues/386), [#387](https://github.com/dfa1/vortex-java/pull/387))
- `ScanIterator`'s zone-map pruning reads the compact stats table instead of each chunk's data. ([#380](https://github.com/dfa1/vortex-java/issues/380))
- `MaskedEncodingEncoder` computes `MIN`/`MAX` from valid rows only. ([#381](https://github.com/dfa1/vortex-java/pull/381))

## [0.14.1] — 2026-09-06

### Fixed
- `WriteOptions.withZstd(true)` throws `IllegalArgumentException` when cascading is `0`. ([#366](https://github.com/dfa1/vortex-java/pull/366))

## [0.14.0] — 2026-09-03

### Added
- `ParquetExporter` writes a Vortex file to Parquet. ([#362](https://github.com/dfa1/vortex-java/pull/362))
- `CsvImporter.importCsv(URI, Path)` imports a CSV file over HTTP(S). ([#363](https://github.com/dfa1/vortex-java/pull/363))
- Parquet import and export work against remote sources over HTTP(S). ([#362](https://github.com/dfa1/vortex-java/pull/362))

### Changed
- `hardwood-core` 1.0.0.Final → 1.1.0.Beta1 speeds up `ParquetImporter`. ([e66fb6eb](https://github.com/dfa1/vortex-java/commit/e66fb6eb))

## [0.13.4] — 2026-09-01

### Fixed
- `FsstEncodingEncoder`, `VarBinViewEncodingEncoder` and `ZstdEncodingEncoder` handle `DType.Binary`. ([#352](https://github.com/dfa1/vortex-java/issues/352))

### Changed
- `vortex-jni` 0.84.0 → 0.85.0; Rust-written files no longer get a pushed-down zone `SUM`. ([#360](https://github.com/dfa1/vortex-java/pull/360))

## [0.13.3] — 2026-08-15

### Added
- `ParquetImporter` imports nested `LIST`/`STRUCT` schemas. ([f0e7d3ba](https://github.com/dfa1/vortex-java/commit/f0e7d3ba))
- `DType.Map` and the `vortex.map` encoding, read and write. ([#351](https://github.com/dfa1/vortex-java/issues/351))

### Changed
- `fastlanes.rle` reads its run values and indices in place. ([#342](https://github.com/dfa1/vortex-java/issues/342))
- `WriteOptions` defaults to the `core2026.08.0` edition. ([#351](https://github.com/dfa1/vortex-java/issues/351))

### Fixed
- `ParquetImporter` fails with a clear `IllegalArgumentException` on data that violates its schema. ([071328a2](https://github.com/dfa1/vortex-java/commit/071328a2))
- `vortex.alp` no longer turns `-0.0` into `0.0`. ([ca33e8a8](https://github.com/dfa1/vortex-java/commit/ca33e8a8))
- `ParquetImporter` no longer turns null rows of nullable numeric and boolean columns into zeros. ([b4638373](https://github.com/dfa1/vortex-java/commit/b4638373))
- `vortex.list` columns with a nullable element type no longer throw `ClassCastException`. ([ddfd2737](https://github.com/dfa1/vortex-java/commit/ddfd2737), [8c8f4ea3](https://github.com/dfa1/vortex-java/commit/8c8f4ea3))
- `VortexWriter` writes `DType.Binary` columns. ([1cf5499d](https://github.com/dfa1/vortex-java/commit/1cf5499d))
- Scanning a file whose only projected column is a `Struct` keeps the column's name. ([d4f71c5a](https://github.com/dfa1/vortex-java/commit/d4f71c5a))
- `vortex.listview` keeps its validity bitmap on decode. ([#351](https://github.com/dfa1/vortex-java/issues/351))
- The JMH benchmarks compile against vortex-jni 0.84.0. ([#351](https://github.com/dfa1/vortex-java/issues/351))
- A malformed `fastlanes.rle` column fails as `VortexException`. ([#342](https://github.com/dfa1/vortex-java/issues/342))
- `vortex.dict` layouts over StringView or `vortex.constant` pools no longer expand every row or drop validity. ([#341](https://github.com/dfa1/vortex-java/issues/341))
- `vortex.dict` layouts no longer allocate against a values pool's claimed length. ([#341](https://github.com/dfa1/vortex-java/issues/341))
- `vortex.dict` layouts over unsupported pools fail as `VortexException`. ([#341](https://github.com/dfa1/vortex-java/issues/341))

## [0.13.2] — 2026-08-07

### Fixed
- `vortex.bytebool` is read in place from the mmapped buffer. ([#339](https://github.com/dfa1/vortex-java/issues/339))
- A short `vortex.bytebool` buffer fails as `VortexException`. ([#339](https://github.com/dfa1/vortex-java/issues/339))
- A short `vortex.bool` bitmap fails as `VortexException`. ([#339](https://github.com/dfa1/vortex-java/issues/339))
- A malformed `fastlanes.delta` column fails as `VortexException`. ([#338](https://github.com/dfa1/vortex-java/issues/338))
- `fastlanes.delta` decodes at the column's own width and only the requested chunks. ([#338](https://github.com/dfa1/vortex-java/issues/338))
- `vortex.runend` Utf8/Binary columns decode lazily. ([#334](https://github.com/dfa1/vortex-java/issues/334))
- `vortex.sequence` columns decode lazily. ([#335](https://github.com/dfa1/vortex-java/issues/335))
- Primitive `vortex.dict` columns decode lazily through the encoding path. ([#336](https://github.com/dfa1/vortex-java/issues/336))
- `vortex.patched` columns with no patches no longer copy their inner child. ([#337](https://github.com/dfa1/vortex-java/issues/337))
- `vortex.sparse` Utf8/Binary columns keep their non-null fill value. ([#340](https://github.com/dfa1/vortex-java/issues/340))
- `vortex.sparse` Utf8/Binary columns decode lazily. ([#340](https://github.com/dfa1/vortex-java/issues/340))

## [0.13.1] — 2026-08-06

### Fixed
- Malformed VarBin, Dict, Bitpacked, ALP, Sparse, Chunked and Struct columns fail as `VortexException`. ([ef982992](https://github.com/dfa1/vortex-java/commit/ef982992))
- Malformed RunEnd, Constant, zone-map stats and Pco columns fail as `VortexException`. ([12d7466c](https://github.com/dfa1/vortex-java/commit/12d7466c))
- `vortex.constant` Utf8/Binary columns broadcast lazily. ([987fe412](https://github.com/dfa1/vortex-java/commit/987fe412))

### Changed
- **Breaking:** `VarBinArray`'s representations are top-level classes. ([7e0d6e75](https://github.com/dfa1/vortex-java/commit/7e0d6e75))

### Added
- `MemorySize` domain primitive in `core.model`. ([#321](https://github.com/dfa1/vortex-java/issues/321))
- Opt-in Jazzer fuzz target for `VortexReader`. ([ce7ee357](https://github.com/dfa1/vortex-java/commit/ce7ee357))

## [0.13.0] — 2026-08-04

### Added
- Vortex editions: `WriteOptions` gates which encodings a write may emit. ([#301](https://github.com/dfa1/vortex-java/issues/301))

## [0.12.5] — 2026-07-26

### Added
- ALP-RD (`vortex.alprd`) competes in the cascade for high-precision floats. ([#307](https://github.com/dfa1/vortex-java/pull/307), [#308](https://github.com/dfa1/vortex-java/pull/308))

### Changed
- Default Parquet-import chunk size is 65536 rows. ([fbedbf03](https://github.com/dfa1/vortex-java/commit/fbedbf03))
- Default global-dictionary retained-memory budget is 2 GB. ([#306](https://github.com/dfa1/vortex-java/pull/306))

### Fixed
- `inspect` lists encodings nested inside another encoding. ([#298](https://github.com/dfa1/vortex-java/issues/298))
- `AlpEncodingEncoder` no longer divides by zero on an empty array. ([872b0554](https://github.com/dfa1/vortex-java/commit/872b0554))

### Performance
- `vortex.fsst` length and code-offset children are bitpacked or constant-folded. ([#302](https://github.com/dfa1/vortex-java/pull/302))
- `vortex.dict` Utf8 codes are bitpacked. ([#305](https://github.com/dfa1/vortex-java/pull/305))
- Utf8 columns up to 32768 distinct values share one global dictionary. ([d83d1b93](https://github.com/dfa1/vortex-java/commit/d83d1b93), [3f0efa66](https://github.com/dfa1/vortex-java/commit/3f0efa66), [6b9d1013](https://github.com/dfa1/vortex-java/commit/6b9d1013))

## [0.12.4] — 2026-07-24

### Performance
- `vortex.fsst` rewritten as a standalone `vortex-fsst` module: encode ~21.7× and decode ~5.2× faster. ([1b9714c7](https://github.com/dfa1/vortex-java/commit/1b9714c7))
- `vortex.fsst` hot paths reach `vortex-jni` parity on encode and decode. ([#300](https://github.com/dfa1/vortex-java/pull/300))

### Fixed
- `ParquetImporter` reports duplicate column names clearly. ([c148393a](https://github.com/dfa1/vortex-java/commit/c148393a))

## [0.12.3] — 2026-07-19

### Added
- `WriteOptions.withGlobalDictMaxRetainedBytes(long)` configures the global-dictionary budget. ([4cbc12dd](https://github.com/dfa1/vortex-java/commit/4cbc12dd))

### Fixed
- `VortexWriter` no longer exhausts the heap buffering global-dictionary candidates. ([fb4b6be0](https://github.com/dfa1/vortex-java/commit/fb4b6be0))
- Chunked `List` columns spanning several flat chunks decode. ([#268](https://github.com/dfa1/vortex-java/issues/268))
- Chunked `Utf8`/`Binary` columns with an all-null chunk decode. ([#269](https://github.com/dfa1/vortex-java/issues/269))
- Chunked `List` columns with an all-null chunk decode. ([#269](https://github.com/dfa1/vortex-java/issues/269))
- Nullable low-cardinality columns share one global dictionary across chunks. ([5fe8b544](https://github.com/dfa1/vortex-java/commit/5fe8b544))
- `MaskedEncodingEncoder` encodes uniform validity as `vortex.constant`. ([ecd47ead](https://github.com/dfa1/vortex-java/commit/ecd47ead))
- `MaskedEncodingEncoder` tries `vortex.sparse` for mixed validity. ([506d036f](https://github.com/dfa1/vortex-java/commit/506d036f))
- `SequenceEncodingEncoder.encodeCascade` no longer throws on data that is not arithmetic. ([506d036f](https://github.com/dfa1/vortex-java/commit/506d036f))
- `ConstantEncodingEncoder` accepts `DType.Bool`. ([5379af66](https://github.com/dfa1/vortex-java/commit/5379af66))
- `RunEndEncodingEncoder` accepts `DType.Bool`. ([5379af66](https://github.com/dfa1/vortex-java/commit/5379af66))
- `fastlanes.rle` accepts `DType.Bool`. ([fe6f132b](https://github.com/dfa1/vortex-java/commit/fe6f132b))
- `Utf8`/`Binary` columns use cost-based encoding selection. ([1bbc3549](https://github.com/dfa1/vortex-java/commit/1bbc3549))
- `FsstEncodingDecoder` accepts empty `vortex.fsst` metadata. ([1bbc3549](https://github.com/dfa1/vortex-java/commit/1bbc3549))
- `FsstEncodingEncoder` writes symbol tables in the order Rust requires. ([95e0dfb4](https://github.com/dfa1/vortex-java/commit/95e0dfb4))

### Performance
- `FsstEncodingEncoder` trains variable-length 1–8 byte symbols. ([95e0dfb4](https://github.com/dfa1/vortex-java/commit/95e0dfb4), [1bbc3549](https://github.com/dfa1/vortex-java/commit/1bbc3549))
- `FsstEncodingEncoder` matches symbols without boxing and trains on a stratified sample. ([4a3fa0a9](https://github.com/dfa1/vortex-java/commit/4a3fa0a9))
- `VortexWriter` buffers global-dictionary candidates by capped cardinality. ([62bb851e](https://github.com/dfa1/vortex-java/commit/62bb851e))

## [0.12.2] — 2026-07-12

### Added
- `CsvExporter` renders `FixedSizeList` and `List` columns as JSON arrays. ([#257](https://github.com/dfa1/vortex-java/issues/257))
- `VortexWriter` encodes `vortex.list` columns by default. ([#257](https://github.com/dfa1/vortex-java/issues/257))

### Changed
- `fbs-gen` strips trailing `_` from generated class names. ([84c912fe](https://github.com/dfa1/vortex-java/commit/84c912fe))
- **Breaking:** `ReadRegistry` and `WriteRegistry` are builder-only. ([#255](https://github.com/dfa1/vortex-java/issues/255))

### Fixed
- `EncodingId.Custom` and `LayoutId.Custom` reject control characters. ([db47dcd1](https://github.com/dfa1/vortex-java/commit/db47dcd1))
- Blank column names are accepted on read and write. ([#255](https://github.com/dfa1/vortex-java/issues/255))
- `VarBinArray.DictMode` reads dict-value offsets in a vectorizable loop. ([#243](https://github.com/dfa1/vortex-java/issues/243))
- `ConstantEncodingDecoder` returns `NullArray` for null-scalar constants. ([#246](https://github.com/dfa1/vortex-java/issues/246))
- `ScanIterator.sliceArray` handles `NullArray`. ([#247](https://github.com/dfa1/vortex-java/issues/247))
- `AlpRdEncodingDecoder` rejects a `left_parts_ptype` other than U16. ([#249](https://github.com/dfa1/vortex-java/issues/249))
- `SparseEncodingDecoder` rejects a child count other than two. ([#250](https://github.com/dfa1/vortex-java/issues/250))
- `DateTimePartsArrays.readLong` zero-extends unsigned children. ([246122a9](https://github.com/dfa1/vortex-java/commit/246122a9))
- `BoolEncodingDecoder` handles nullable `vortex.bool` columns. ([39c1d084](https://github.com/dfa1/vortex-java/commit/39c1d084))
- Nullable Utf8/Binary columns go through the full cascade. ([#258](https://github.com/dfa1/vortex-java/issues/258))
- `ScanIterator` slices shared `ListArray`/`FixedSizeListArray` chunks spanning several windows. ([#265](https://github.com/dfa1/vortex-java/issues/265))
- `CsvExporter` reads `vortex.list` offsets of any integer width. ([#263](https://github.com/dfa1/vortex-java/issues/263))

## [0.12.1] — 2026-07-08

### Fixed
- Per-zone stats from current Rust `vortex.zoned` writers decode again. ([#197](https://github.com/dfa1/vortex-java/pull/197))
- Scans of files whose columns use different chunk grids no longer fail. ([#221](https://github.com/dfa1/vortex-java/issues/221))
- The `vortex.zoned` metadata decoder rejects malformed input as `VortexException`. ([#197](https://github.com/dfa1/vortex-java/pull/197))
- CSV export renders nested struct columns as JSON objects. ([#217](https://github.com/dfa1/vortex-java/issues/217))
- Scanning a struct with a nested struct column no longer fails chunk planning. ([#207](https://github.com/dfa1/vortex-java/issues/207))
- CSV export renders unsigned integer columns unsigned. ([#208](https://github.com/dfa1/vortex-java/issues/208))
- Unsigned integer columns are handled unsigned in the CLI `filter` and remaining consumers. ([#216](https://github.com/dfa1/vortex-java/issues/216))
- `fastlanes.rle` decodes F64/F32 value pools. ([#209](https://github.com/dfa1/vortex-java/issues/209))
- Lazy dict decode covers I8/U8/I16/U16 value columns. ([#206](https://github.com/dfa1/vortex-java/issues/206))
- CSV export handles all-null columns. ([#211](https://github.com/dfa1/vortex-java/issues/211))
- FSST-compressed string dictionaries no longer fail to scan. ([#215](https://github.com/dfa1/vortex-java/issues/215))
- Null rows no longer silently decode as values in wrapper decoders. ([#210](https://github.com/dfa1/vortex-java/issues/210))
- `vortex.runend` propagates nullable run-values' validity. ([#225](https://github.com/dfa1/vortex-java/issues/225))
- `vortex.sparse` propagates nullability. ([#226](https://github.com/dfa1/vortex-java/issues/226))
- `vortex.sparse` over utf8/binary propagates row validity. ([#232](https://github.com/dfa1/vortex-java/issues/232))
- `vortex.datetimeparts` propagates null component rows. ([#235](https://github.com/dfa1/vortex-java/issues/235))
- `fastlanes.alprd` propagates left_parts validity. ([#234](https://github.com/dfa1/vortex-java/issues/234))

### Added
- Real-world conformance suite against the Raincloud corpus. ([#205](https://github.com/dfa1/vortex-java/issues/205))

## [0.12.0] — 2026-07-04

### Added
- `Compute.filteredSum` fuses a filter and a sum into a single scan. ([57d2225b](https://github.com/dfa1/vortex-java/commit/57d2225b))
- `Compute.filteredAggregate` fuses a multi-column `RowFilter` and an aggregate into a single scan. ([2ba54888](https://github.com/dfa1/vortex-java/commit/2ba54888))
- `core.model.ColumnName` validated column-name domain primitive. ([c993a355](https://github.com/dfa1/vortex-java/commit/c993a355), [dca815b9](https://github.com/dfa1/vortex-java/commit/dca815b9), [d3b5b251](https://github.com/dfa1/vortex-java/commit/d3b5b251))
- `core.model.LayoutId` typed layout identity. ([7df3a0db](https://github.com/dfa1/vortex-java/commit/7df3a0db))
- Pluggable layout decode through `LayoutDecoder` and `LayoutRegistry`. ([fc488d04](https://github.com/dfa1/vortex-java/commit/fc488d04), [dd196f17](https://github.com/dfa1/vortex-java/commit/dd196f17))

### Changed
- **Breaking:** column names are typed as `ColumnName`. ([84769863](https://github.com/dfa1/vortex-java/commit/84769863))
- **Breaking:** `ScanOptions.columns()` returns `List<ColumnName>`. ([e478a3a7](https://github.com/dfa1/vortex-java/commit/e478a3a7))
- **Breaking:** `Footer.arraySpecs()` and `layoutSpecs()` return typed ids. ([0dd677ef](https://github.com/dfa1/vortex-java/commit/0dd677ef))
- The CLI uber-jar bundles the zstd native library for all six platforms. ([1983656b](https://github.com/dfa1/vortex-java/commit/1983656b))
- The zstd binding stays an optional two-artifact opt-in. ([ae9f95cc](https://github.com/dfa1/vortex-java/commit/ae9f95cc))
- **Breaking:** the little-endian `ValueLayout` constants moved from `PTypeIO.LE_*` to `VortexFormat.LE_*`. ([c060d34f](https://github.com/dfa1/vortex-java/commit/c060d34f))
- **Breaking:** `Chunk.columns()` returns an order-preserving `SequencedMap<ColumnName, Chunk.Column>`. ([f8ad15d1](https://github.com/dfa1/vortex-java/commit/f8ad15d1))
- `Compute.filteredSum` over a dictionary-encoded filter column is ~20× faster. ([85e251cc](https://github.com/dfa1/vortex-java/commit/85e251cc))
- `Compute.filteredAggregate` over a dictionary-encoded filter column is ~22× faster. ([145791c7](https://github.com/dfa1/vortex-java/commit/145791c7), [6e6d7dd0](https://github.com/dfa1/vortex-java/commit/6e6d7dd0))
- Multi-column `AND` filters keep the dictionary code-scan lane. ([12e13501](https://github.com/dfa1/vortex-java/commit/12e13501))
- **Breaking:** `EncodingId` is a sealed interface. ([ea88a91b](https://github.com/dfa1/vortex-java/commit/ea88a91b))
- **Breaking:** `ArrayNode` is a single record carrying the typed `EncodingId`. ([21810d7e](https://github.com/dfa1/vortex-java/commit/21810d7e))
- **Breaking:** `Layout` and `ZonedStatsSchema` moved to `reader.layout`, and `Layout` carries a `LayoutId`. ([7df3a0db](https://github.com/dfa1/vortex-java/commit/7df3a0db), [b08ace79](https://github.com/dfa1/vortex-java/commit/b08ace79))
- **Breaking:** `UnknownArray.encodingId` is a typed `EncodingId`. ([7588aa31](https://github.com/dfa1/vortex-java/commit/7588aa31))

## [0.11.0] — 2026-06-28

### Added
- `VortexCalcite.connect(schemaName, tables)` opens a Calcite connection with the schema registered. ([24b64b32](https://github.com/dfa1/vortex-java/commit/24b64b32))
- The Calcite aggregate push-down rule auto-registers over a bare `jdbc:calcite:` connection. ([24b64b32](https://github.com/dfa1/vortex-java/commit/24b64b32))
- Calcite answers a whole-table `SUM(col)` from the zone map. ([24b64b32](https://github.com/dfa1/vortex-java/commit/24b64b32))
- Calcite answers a `WHERE`-filtered `SUM`/`COUNT`/`MIN`/`MAX` from zone-map statistics. ([32cc4a29](https://github.com/dfa1/vortex-java/commit/32cc4a29))
- Calcite answers range-filtered aggregates from zone maps even when the range cuts through a chunk. ([f89b5b69](https://github.com/dfa1/vortex-java/commit/f89b5b69))
- `VortexReader.decodeChunk(chunkIndex, columns)` and `chunkCount()` decode a single chunk. ([084a0133](https://github.com/dfa1/vortex-java/commit/084a0133))
- `ScanIterator.columnZoneStats(column)` surfaces per-zone statistics without decoding data. ([05dd9204](https://github.com/dfa1/vortex-java/commit/05dd9204))

### Changed
- `io.github.dfa1.zstd` 0.3 → 0.6. ([677c2cf7](https://github.com/dfa1/vortex-java/commit/677c2cf7), [6dcdbe94](https://github.com/dfa1/vortex-java/commit/6dcdbe94), [fec0a0d3](https://github.com/dfa1/vortex-java/commit/fec0a0d3))
- Apache Calcite 1.40 → 1.42. ([2f9f02c6](https://github.com/dfa1/vortex-java/commit/2f9f02c6))

### Security
- `DType`-tree and array-node decoding are depth-capped at 64. ([93f8d5f4](https://github.com/dfa1/vortex-java/commit/93f8d5f4), [428026d3](https://github.com/dfa1/vortex-java/commit/428026d3))
- The HTTP reader validates footer `segmentSpecs` against the file size. ([1d8ddebc](https://github.com/dfa1/vortex-java/commit/1d8ddebc))
- `vortex.zstd` decode bounds-checks declared frame sizes. ([2df4e3a7](https://github.com/dfa1/vortex-java/commit/2df4e3a7), [adc445e8](https://github.com/dfa1/vortex-java/commit/adc445e8))
- The HTTP reader parses `Content-Range` defensively. ([feac99b7](https://github.com/dfa1/vortex-java/commit/feac99b7))

## [0.10.0] — 2026-06-26

### Added
- `DType.isUnsigned()`. ([#159](https://github.com/dfa1/vortex-java/issues/159))
- The `vortex.zstd` encoder writes nullable columns. ([e0da32ff](https://github.com/dfa1/vortex-java/commit/e0da32ff), [1b3713b9](https://github.com/dfa1/vortex-java/commit/1b3713b9))
- `new ZstdEncodingEncoder(valuesPerFrame)` writes independently compressed frames. ([#170](https://github.com/dfa1/vortex-java/pull/170))

### Changed
- `vortex.zstd` compresses through `io.github.dfa1.zstd` instead of `aircompressor-v3`. ([689a30a9](https://github.com/dfa1/vortex-java/commit/689a30a9))

### Fixed
- CSV export renders unsigned integer columns unsigned. ([#208](https://github.com/dfa1/vortex-java/issues/208))
- `vortex.zstd` segments compressed with a trained dictionary decode. ([#104](https://github.com/dfa1/vortex-java/issues/104))
- Writing a nullable `Utf8`/`Binary` column no longer throws `NullPointerException`. ([#168](https://github.com/dfa1/vortex-java/pull/168))
- CSV export handles nullable columns. ([#168](https://github.com/dfa1/vortex-java/pull/168))
- Zone-map pruning compares filter values in the column's type domain. ([#159](https://github.com/dfa1/vortex-java/issues/159))

## [0.9.0] — 2026-06-24

### Added
- Canonical non-nullable `DType` constants. ([f4b22e42](https://github.com/dfa1/vortex-java/commit/f4b22e42))

### Changed
- **Breaking:** every `vortex-core` type moved under `io.github.dfa1.vortex.core.*`. ([52f30c16](https://github.com/dfa1/vortex-java/commit/52f30c16))
- Dropped the `flatbuffers-java` runtime dependency. ([5907302e](https://github.com/dfa1/vortex-java/commit/5907302e))

### Removed
- **Breaking:** removed the no-arg `DType` factories. ([f4b22e42](https://github.com/dfa1/vortex-java/commit/f4b22e42))

## [0.8.3] — 2026-06-23

### Performance
- `FastLanes.transposeIndex` and `iterateIndex` use permutation tables instead of per-element `%` and `/`. ([089b6e36](https://github.com/dfa1/vortex-java/commit/089b6e36), [e683a634](https://github.com/dfa1/vortex-java/commit/e683a634))

### Removed
- **Breaking:** removed `EncodingDecoder.accepts(DType)`. ([7516a544](https://github.com/dfa1/vortex-java/commit/7516a544))

### Fixed
- Cleared two SonarCloud-reported bugs in the writer's SUM zone-map stat plumbing. ([33798ab9](https://github.com/dfa1/vortex-java/commit/33798ab9))

## [0.8.2] — 2026-06-22

### Added
- The writer emits the `vortex.stats` zone-map layout, toggled by `WriteOptions.enableZoneMaps`. ([838dba82](https://github.com/dfa1/vortex-java/commit/838dba82), [f2d74351](https://github.com/dfa1/vortex-java/commit/f2d74351))
- The writer records per-zone MIN/MAX for primitive, extension, Utf8 and dictionary columns. ([838dba82](https://github.com/dfa1/vortex-java/commit/838dba82), [fb5d096a](https://github.com/dfa1/vortex-java/commit/fb5d096a), [38ab5c51](https://github.com/dfa1/vortex-java/commit/38ab5c51), [c1198253](https://github.com/dfa1/vortex-java/commit/c1198253), [e51da936](https://github.com/dfa1/vortex-java/commit/e51da936))
- The writer records per-zone NULL_COUNT for every column type. ([135c9b37](https://github.com/dfa1/vortex-java/commit/135c9b37), [c52d4b83](https://github.com/dfa1/vortex-java/commit/c52d4b83), [ab233b86](https://github.com/dfa1/vortex-java/commit/ab233b86))
- The writer records per-zone SUM for numeric primitive columns. ([9661f554](https://github.com/dfa1/vortex-java/commit/9661f554))
- `RowFilter.isNull` and `isNotNull` prune chunks by zone-map null counts. ([2749b6ca](https://github.com/dfa1/vortex-java/commit/2749b6ca))
- `columnStats()` aggregates `null_count` across a column's chunks. ([cb844f23](https://github.com/dfa1/vortex-java/commit/cb844f23))

## [0.8.1] — 2026-06-20

### Added
- The map-based `writeChunk` path accepts boxed nullable arrays. ([4d18939a](https://github.com/dfa1/vortex-java/commit/4d18939a))

### Changed
- **Breaking:** `ExtensionEncoder.encodeAll` is abstract. ([2dcd69ce](https://github.com/dfa1/vortex-java/commit/2dcd69ce))
- **Breaking:** `Estimate` is an enum. ([c355a4bf](https://github.com/dfa1/vortex-java/commit/c355a4bf))

### Fixed
- I8/I16 columns are excluded from the global dictionary, which the reader cannot decode. ([473256b1](https://github.com/dfa1/vortex-java/commit/473256b1))
- `WriteRegistry` iterates encoders in a deterministic order. ([9c4ebb18](https://github.com/dfa1/vortex-java/commit/9c4ebb18))
- Pco decode guards `preDeltaN` against int overflow. ([b7346e7c](https://github.com/dfa1/vortex-java/commit/b7346e7c))

## [0.8.0] — 2026-06-20

### Added
- The writer encodes `vortex.variant` columns. ([35da529d](https://github.com/dfa1/vortex-java/commit/35da529d), [e4e44980](https://github.com/dfa1/vortex-java/commit/e4e44980), [4566dca0](https://github.com/dfa1/vortex-java/commit/4566dca0))
- The reader decodes variant columns. ([76e4c741](https://github.com/dfa1/vortex-java/commit/76e4c741), [4566dca0](https://github.com/dfa1/vortex-java/commit/4566dca0))

### Security
- Reader bounds hardening: untrusted offsets and lengths fail as `VortexException`. ([e9af80d6](https://github.com/dfa1/vortex-java/commit/e9af80d6), [3bcd9881](https://github.com/dfa1/vortex-java/commit/3bcd9881), [a5ce8380](https://github.com/dfa1/vortex-java/commit/a5ce8380))

### Fixed
- CSV import streams rows instead of running out of memory on large files. ([d5280ae2](https://github.com/dfa1/vortex-java/commit/d5280ae2), [0b6784b5](https://github.com/dfa1/vortex-java/commit/0b6784b5), [62863616](https://github.com/dfa1/vortex-java/commit/62863616))
- CLI: `IoWorker.runAndAwait` no longer reports a finished task as pending. ([95c06b1a](https://github.com/dfa1/vortex-java/commit/95c06b1a), [27446d81](https://github.com/dfa1/vortex-java/commit/27446d81))
- `BoolArray.materialize` no longer sign-promotes the accumulator byte. ([bc8e9d4e](https://github.com/dfa1/vortex-java/commit/bc8e9d4e))

### Changed
- Transform encodings decode lazily only. ([cd59fefa](https://github.com/dfa1/vortex-java/commit/cd59fefa))
- **Breaking:** `DecimalArray` is a `non-sealed` family interface. ([a6a9611e](https://github.com/dfa1/vortex-java/commit/a6a9611e))
- **Breaking:** `Array.truncate(rows)` is renamed `Array.limited(rows)`. ([87ab65e2](https://github.com/dfa1/vortex-java/commit/87ab65e2), [4d9ac1f8](https://github.com/dfa1/vortex-java/commit/4d9ac1f8), [332b067e](https://github.com/dfa1/vortex-java/commit/332b067e), [32a35e03](https://github.com/dfa1/vortex-java/commit/32a35e03))
- CSV import reports progress every 10K rows. ([07a056e7](https://github.com/dfa1/vortex-java/commit/07a056e7))

### Removed
- **Breaking:** removed `EmptyArray`. ([3a4dcdfa](https://github.com/dfa1/vortex-java/commit/3a4dcdfa))

## [0.7.3] — 2026-06-17

### Added
- ZSTD-compressed Parquet import works. ([bea15f2d](https://github.com/dfa1/vortex-java/commit/bea15f2d))
- The writer encodes `vortex.patched` columns. ([d63ab7c3](https://github.com/dfa1/vortex-java/commit/d63ab7c3))

### Fixed
- CLI: the Windows TUI reads raw keys through `ReadFile`. ([31b77acc](https://github.com/dfa1/vortex-java/commit/31b77acc))
- Single-distinct-value columns are encoded as constants. ([0e8b945e](https://github.com/dfa1/vortex-java/commit/0e8b945e))

## [0.7.2] — 2026-06-16

### Added
- CLI `view <file>` opens a scrollable grid TUI. ([1c0311fb](https://github.com/dfa1/vortex-java/commit/1c0311fb), [b7f6b6c1](https://github.com/dfa1/vortex-java/commit/b7f6b6c1), [94e5bff8](https://github.com/dfa1/vortex-java/commit/94e5bff8), [6a8ddd3a](https://github.com/dfa1/vortex-java/commit/6a8ddd3a))
- CLI `export` writes a derived `<name>.csv` by default, with a progress bar. ([2b26da9a](https://github.com/dfa1/vortex-java/commit/2b26da9a))
- `ScanIterator.chunkRowCounts()` returns per-chunk row counts without decoding. ([b7f6b6c1](https://github.com/dfa1/vortex-java/commit/b7f6b6c1))
- `vortex.decimal` decodes lazily. ([6bc955d2](https://github.com/dfa1/vortex-java/commit/6bc955d2))
- `Offset*Array` records and `VarBinArray.SlicedMode` slice shared arrays by offset. ([5df3d9a9](https://github.com/dfa1/vortex-java/commit/5df3d9a9))

### Fixed
- Reader: columns with different chunking align. ([5df3d9a9](https://github.com/dfa1/vortex-java/commit/5df3d9a9))
- `FrameOfReferenceEncodingDecoder` materializes lazy children instead of throwing. ([5df3d9a9](https://github.com/dfa1/vortex-java/commit/5df3d9a9))

## [0.7.1] — 2026-06-16

### Added
- `vortex.constant` decodes lazily. ([3edf6e8c](https://github.com/dfa1/vortex-java/commit/3edf6e8c))
- Top-N read benchmarks (N=10, 100). ([c00fdf7f](https://github.com/dfa1/vortex-java/commit/c00fdf7f), [33714d7b](https://github.com/dfa1/vortex-java/commit/33714d7b), [a6fd92fc](https://github.com/dfa1/vortex-java/commit/a6fd92fc))

### Changed
- CLI `schema` prints a per-row column listing. ([9b3fe4b5](https://github.com/dfa1/vortex-java/commit/9b3fe4b5))
- CLI: `Terminal.readKey` takes a `Duration`. ([2942a4da](https://github.com/dfa1/vortex-java/commit/2942a4da))

### Fixed
- CLI: a clear error on Git Bash / MinTTY. ([6ec42288](https://github.com/dfa1/vortex-java/commit/6ec42288))
- `ArraySegments.of(arr)` falls back to typed accessors for lazy arrays. ([74ec207b](https://github.com/dfa1/vortex-java/commit/74ec207b))

## [0.7.0] — 2026-06-16

### Added
- The writer encodes `vortex.pco` columns. ([1bb14ab](https://github.com/dfa1/vortex-java/commit/1bb14ab), [086aa52](https://github.com/dfa1/vortex-java/commit/086aa52), [30579ed](https://github.com/dfa1/vortex-java/commit/30579ed), [7219974](https://github.com/dfa1/vortex-java/commit/7219974), [f856559](https://github.com/dfa1/vortex-java/commit/f856559))
- `LeBitWriter`, an LSB-first bit writer symmetric to `LeBitReader`. ([1bb14ab](https://github.com/dfa1/vortex-java/commit/1bb14ab))
- `DType` static factories, `asNullable()` and `DType.structBuilder()` for write-API ergonomics. ([6367eb37](https://github.com/dfa1/vortex-java/commit/6367eb37))
- Lazy `ALP`, `FoR` and `ZigZag` arrays defer the transform until first element access. ([cff3acb5](https://github.com/dfa1/vortex-java/commit/cff3acb5), [c47c055c](https://github.com/dfa1/vortex-java/commit/c47c055c), [c3ca6951](https://github.com/dfa1/vortex-java/commit/c3ca6951), [68186f8f](https://github.com/dfa1/vortex-java/commit/68186f8f))
- `ChunkedXxxArray` wraps child arrays instead of concatenating them. ([f6a19c47](https://github.com/dfa1/vortex-java/commit/f6a19c47), [2578f892](https://github.com/dfa1/vortex-java/commit/2578f892), [1c7f5950](https://github.com/dfa1/vortex-java/commit/1c7f5950))
- `forEach*` and `fold` default methods on Short, Byte and Bool array interfaces. ([7dc6567e](https://github.com/dfa1/vortex-java/commit/7dc6567e), [f500afe3](https://github.com/dfa1/vortex-java/commit/f500afe3))
- `truncateArray` preserves zero-copy on `ChunkedXxxArray`. ([6f4eaa96](https://github.com/dfa1/vortex-java/commit/6f4eaa96))
- ALP size-based exponent search, ported from Rust. ([f9bb7373](https://github.com/dfa1/vortex-java/commit/f9bb7373))
- Writer compression closes ~93% of the file-size gap to vortex-jni on NYC Yellow Taxi 2024-01 (47.0 → 43.4 MB). ([2ad275c](https://github.com/dfa1/vortex-java/commit/2ad275c))
- `BitpackedEncodingEncoder` picks the best `bit_width` and stores overflow as sparse patches. ([007e6c47](https://github.com/dfa1/vortex-java/commit/007e6c47))
- Per-chunk zone-map stats shown in the TUI inspector. ([5e24fb62](https://github.com/dfa1/vortex-java/commit/5e24fb62))
- The writer validates per-chunk column row counts. ([c54c8dab](https://github.com/dfa1/vortex-java/commit/c54c8dab))

### Changed
- Primitive `Array` types are non-sealed interfaces with default `fold` and `forEach`. ([aec4d813](https://github.com/dfa1/vortex-java/commit/aec4d813), [f500afe3](https://github.com/dfa1/vortex-java/commit/f500afe3))
- `FoR` decode writes in place when the source segment is writable. ([b1906a08](https://github.com/dfa1/vortex-java/commit/b1906a08), [9955a39f](https://github.com/dfa1/vortex-java/commit/9955a39f))
- ALP eager fallback is a single allocate-and-transform pass. ([e3a6c21a](https://github.com/dfa1/vortex-java/commit/e3a6c21a))
- OHLC read benchmarks re-run at 80M rows. ([9b7fd61f](https://github.com/dfa1/vortex-java/commit/9b7fd61f))
- `vortex-jni` 0.74.0 → 0.75.0. ([ff5fe4b3](https://github.com/dfa1/vortex-java/commit/ff5fe4b3), [2c885d3b](https://github.com/dfa1/vortex-java/commit/2c885d3b))

### Fixed
- CLI: terminal mode is restored on TUI exit. ([60cda920](https://github.com/dfa1/vortex-java/commit/60cda920))
- CLI: `aircompressor` is bundled in the uber-jar so the zstd decoder loads. ([e96c5968](https://github.com/dfa1/vortex-java/commit/e96c5968))
- CLI: scan-based filter parser; `VortexException` caught at the boundary. ([d9cff370](https://github.com/dfa1/vortex-java/commit/d9cff370), [6165c497](https://github.com/dfa1/vortex-java/commit/6165c497))
- CLI: CSV import `--delimiter` flag. ([976934b3](https://github.com/dfa1/vortex-java/commit/976934b3))
- CLI: `IoWorker` no longer drops submission failures silently. ([a624d3da](https://github.com/dfa1/vortex-java/commit/a624d3da))
- `LazySparseXxxArray` guards null `patchValues` when `numPatches == 0`. ([d83ec1b5](https://github.com/dfa1/vortex-java/commit/d83ec1b5))

## [0.6.0] — 2026-06-13

### Added
- `proto-gen` module generates Java records from `.proto` files at build time. ([ae6c46a](https://github.com/dfa1/vortex-java/commit/ae6c46a), [743278d](https://github.com/dfa1/vortex-java/commit/743278d), [b527f84](https://github.com/dfa1/vortex-java/commit/b527f84))
- `ProtoReader` and `ProtoWriter`, MemorySegment-native proto3 wire primitives. ([ae6c46a](https://github.com/dfa1/vortex-java/commit/ae6c46a), [b527f84](https://github.com/dfa1/vortex-java/commit/b527f84))
- Oneof factories on generated records, e.g. `ScalarValue.ofInt64Value(v)`. ([b527f84](https://github.com/dfa1/vortex-java/commit/b527f84))
- `PatchedMetadata` and `VariantMetadata` in `encodings.proto`. ([743278d](https://github.com/dfa1/vortex-java/commit/743278d), [b527f84](https://github.com/dfa1/vortex-java/commit/b527f84))
- Nullable extension columns (`vortex.date/time/timestamp/uuid`). ([1015f9b](https://github.com/dfa1/vortex-java/commit/1015f9b))
- Extension decoders return `null` at invalid positions. ([24c64a9](https://github.com/dfa1/vortex-java/commit/24c64a9))
- `ExtensionDecoder` and `ExtensionEncoder` SPIs. ([a560563](https://github.com/dfa1/vortex-java/commit/a560563))
- Date, Time, Timestamp and Uuid extension decoders in `reader.extension`. ([a560563](https://github.com/dfa1/vortex-java/commit/a560563))
- Date, Time, Timestamp and Uuid extension encoders in `writer.encode`. ([a560563](https://github.com/dfa1/vortex-java/commit/a560563))
- The writer routes `List<LocalDate>`, `List<Instant>` and `List<UUID>` to extension storage. ([1d54b57](https://github.com/dfa1/vortex-java/commit/1d54b57), [75d7b4b](https://github.com/dfa1/vortex-java/commit/75d7b4b))
- `vortex.uuid` extension. ([89a0a69](https://github.com/dfa1/vortex-java/commit/89a0a69), [cce2d2d](https://github.com/dfa1/vortex-java/commit/cce2d2d))
- JDBC import for `DATE`, `TIME`, `TIMESTAMP` and UUID columns. ([9f31d9e](https://github.com/dfa1/vortex-java/commit/9f31d9e), [cce2d2d](https://github.com/dfa1/vortex-java/commit/cce2d2d))
- `Chunk.as(name, Class)` typed extension column access. ([e5cefb0](https://github.com/dfa1/vortex-java/commit/e5cefb0))
- `ExtEncoding` storage children are cascade-compressed. ([33cf42e](https://github.com/dfa1/vortex-java/commit/33cf42e))

### Breaking
- **Breaking:** `EncodingRegistry` is renamed `ReadRegistry`. ([834d2f1](https://github.com/dfa1/vortex-java/commit/834d2f1), [a560563](https://github.com/dfa1/vortex-java/commit/a560563))
- **Breaking:** `core.Extension` and `core.ExtensionEncoder` moved to `reader.ExtensionDecoder` and `writer.ExtensionEncoder`. ([2a0ed93](https://github.com/dfa1/vortex-java/commit/2a0ed93), [a560563](https://github.com/dfa1/vortex-java/commit/a560563))
- **Breaking:** `VortexHttpReader.open` gains an `HttpClient` overload. ([235826f](https://github.com/dfa1/vortex-java/commit/235826f))
- **Breaking:** `core.array.*` moved to `reader.array.*`. ([286715c](https://github.com/dfa1/vortex-java/commit/286715c))
- **Breaking:** `core.array.NullableData` moved to `writer.encode.NullableData`. ([286715c](https://github.com/dfa1/vortex-java/commit/286715c))
- **Breaking:** decode utilities moved to `reader.decode`. ([d514435](https://github.com/dfa1/vortex-java/commit/d514435))
- **Breaking:** encode data holders moved to `writer.encode`. ([d514435](https://github.com/dfa1/vortex-java/commit/d514435))
- **Breaking:** removed the `ExtEncoding` unwrap shortcut from the registry. ([4d4ab34](https://github.com/dfa1/vortex-java/commit/4d4ab34), [75d7b4b](https://github.com/dfa1/vortex-java/commit/75d7b4b))
- **Breaking:** removed `ArrayNode.stats()`. ([dc3aa00](https://github.com/dfa1/vortex-java/commit/dc3aa00f))

### Fixed
- `VortexHttpReader` throws `VortexException` on an HTTP body length mismatch. ([235826f](https://github.com/dfa1/vortex-java/commit/235826f))
- `vortex.date` and `vortex.uuid` metadata fixes Java → Rust compatibility. ([bb7fcb0](https://github.com/dfa1/vortex-java/commit/bb7fcb0))
- Extension dtype `nullable` derives from the storage dtype. ([1015f9b](https://github.com/dfa1/vortex-java/commit/1015f9b))
- `DType.Extension.metadata` is capped at 64 KiB on parse. ([22a5f59](https://github.com/dfa1/vortex-java/commit/22a5f59))
- CLI startup silences the `dev.hardwood` INFO log. ([57a5a38](https://github.com/dfa1/vortex-java/commit/57a5a38))

### Removed
- `vortex-parquet` no longer depends on `vortex-reader`. ([eca40f4](https://github.com/dfa1/vortex-java/commit/eca40f4))
- Dropped `protobuf-java`: the CLI jar shrinks from 14 MB to 12 MB. ([743278d](https://github.com/dfa1/vortex-java/commit/743278d))
- Dropped the `protoc` build dependency. ([743278d](https://github.com/dfa1/vortex-java/commit/743278d))

### Performance
- `ProtoWriter` backpatches length-delimited writes, avoiding per-message temp allocation. ([c79611e](https://github.com/dfa1/vortex-java/commit/c79611e))

## [0.5.0] — 2026-06-09

### Added
- Interactive TUI inspector. ([aa7561f](https://github.com/dfa1/vortex-java/commit/aa7561f), [397b64a](https://github.com/dfa1/vortex-java/commit/397b64a), [d4cd0bc](https://github.com/dfa1/vortex-java/commit/d4cd0bc), [8dae240](https://github.com/dfa1/vortex-java/commit/8dae240), [00452e4](https://github.com/dfa1/vortex-java/commit/00452e4), [7a51165](https://github.com/dfa1/vortex-java/commit/7a51165), [e8db30a](https://github.com/dfa1/vortex-java/commit/e8db30a), [a43f340](https://github.com/dfa1/vortex-java/commit/a43f340))
- Extension type decode for `vortex.date`, `vortex.time`, `vortex.timestamp` and `vortex.uuid`. ([4963aa9](https://github.com/dfa1/vortex-java/commit/4963aa9), [ca8d687](https://github.com/dfa1/vortex-java/commit/ca8d687), [99417ad](https://github.com/dfa1/vortex-java/commit/99417ad), [9da2a78](https://github.com/dfa1/vortex-java/commit/9da2a78), [175ad07](https://github.com/dfa1/vortex-java/commit/175ad07))
- Decimal decode, including i128. ([23d5019](https://github.com/dfa1/vortex-java/commit/23d5019), [4735324](https://github.com/dfa1/vortex-java/commit/4735324), [ff20a24](https://github.com/dfa1/vortex-java/commit/ff20a24), [f4ae8c0](https://github.com/dfa1/vortex-java/commit/f4ae8c0))
- The CLI uber-jar is deployed to Maven Central under classifier `all`. ([3e2c552](https://github.com/dfa1/vortex-java/commit/3e2c552), [cfc5cc8](https://github.com/dfa1/vortex-java/commit/cfc5cc8))
- The writer emits a global dictionary for low-cardinality `Utf8` columns. ([b4d1b43](https://github.com/dfa1/vortex-java/commit/b4d1b43))

### Changed
- **Breaking:** `ScanIterator` implements `Iterator<Chunk>`, with closeable chunks. ([b45fd98](https://github.com/dfa1/vortex-java/commit/b45fd98))
- **Breaking:** `EncodingRegistry` is immutable. ([64ffbaa](https://github.com/dfa1/vortex-java/commit/64ffbaa))
- **Breaking:** `inspect` is split into `inspect` (text) and `tui` (interactive). ([e8db30a](https://github.com/dfa1/vortex-java/commit/e8db30a))
- `Extension` sealed hierarchy replaces the `Extensions` utility class. ([175ad07](https://github.com/dfa1/vortex-java/commit/175ad07))
- CLI errors always print the exception class and cause chain. ([6a4464b](https://github.com/dfa1/vortex-java/commit/6a4464b), [f2f85bd](https://github.com/dfa1/vortex-java/commit/f2f85bd))

### Performance
- Bitpacked unpack is faster. ([ab3ca3f](https://github.com/dfa1/vortex-java/commit/ab3ca3f), [ad8a64d](https://github.com/dfa1/vortex-java/commit/ad8a64d))
- ALP and Dict hot paths are 5–10× faster after restoring C2 vectorization. ([442021f](https://github.com/dfa1/vortex-java/commit/442021f))
- Bitpacked scans are about 25% faster on non-broadcast reads. ([051a794](https://github.com/dfa1/vortex-java/commit/051a794))
- `GenericArray.getDecimal` is allocation-free for widths 1/2/4/8. ([f4ae8c0](https://github.com/dfa1/vortex-java/commit/f4ae8c0))

### Fixed
- Decimal element width derives from the buffer size. ([c798e95](https://github.com/dfa1/vortex-java/commit/c798e95))
- `Extensions.localDate` rejects out-of-range storage values. ([a7eab37](https://github.com/dfa1/vortex-java/commit/a7eab37))
- `GenericArray.getDecimal` rejects null cells. ([5198115](https://github.com/dfa1/vortex-java/commit/5198115))
- The TUI reads layout metadata on the I/O worker thread. ([6c732de](https://github.com/dfa1/vortex-java/commit/6c732de), [0cc1137](https://github.com/dfa1/vortex-java/commit/0cc1137), [a47b6fd](https://github.com/dfa1/vortex-java/commit/a47b6fd))
- `InspectorTree` formats `vortex.date` columns by the declared dtype. ([0e749df](https://github.com/dfa1/vortex-java/commit/0e749df), [b5ce1d6](https://github.com/dfa1/vortex-java/commit/b5ce1d6))
- `ScanIterator.truncateArray` supports `GenericArray`. ([f09f564](https://github.com/dfa1/vortex-java/commit/f09f564))
- CLI prints the exception class and full cause chain on `inspect` errors. ([f2f85bd](https://github.com/dfa1/vortex-java/commit/f2f85bd))

### Removed
- **Breaking:** `ScanResult` is renamed `Chunk`. ([b45fd98](https://github.com/dfa1/vortex-java/commit/b45fd98))
- **Breaking:** removed the `Extensions` utility class. ([175ad07](https://github.com/dfa1/vortex-java/commit/175ad07))
- Removed the unused `Extension.Time#unit` and `Extension.Timestamp#unit` accessors. ([2fcb311](https://github.com/dfa1/vortex-java/commit/2fcb311))
- Removed the `VORTEX_DEBUG` environment variable. ([6a4464b](https://github.com/dfa1/vortex-java/commit/6a4464b))
- Dropped the Lanterna dependency for an FFM-based ANSI terminal. ([397b64a](https://github.com/dfa1/vortex-java/commit/397b64a))

## [0.4.0] — 2026-06-07

### Security
- Zip-bomb protection in `ConstantEncoding` and dict-layout decode. ([10a7776](https://github.com/dfa1/vortex-java/commit/10a7776))
- Trailer and postscript validation. ([f8f89fe](https://github.com/dfa1/vortex-java/commit/f8f89fe))
- Footer `segmentSpecs` are bounds-checked against the file size. ([03845ac](https://github.com/dfa1/vortex-java/commit/03845ac))
- `PType.fromOrdinal(int)` bounds-checks PType ordinals. ([b4988c3](https://github.com/dfa1/vortex-java/commit/b4988c3))
- Layout-tree depth is capped at 64. ([29adbe0](https://github.com/dfa1/vortex-java/commit/29adbe0))
- Layout metadata is capped at 4 MiB. ([ebbe644](https://github.com/dfa1/vortex-java/commit/ebbe644))
- `DType.Decimal` precision and scale are validated. ([ebbe644](https://github.com/dfa1/vortex-java/commit/ebbe644))
- `readFlatStats` bounds-checks zone-map stats reads. ([ebbe644](https://github.com/dfa1/vortex-java/commit/ebbe644))

### Added
- `vortex.sequence` F16 encode and decode. ([7b3d7a9](https://github.com/dfa1/vortex-java/commit/7b3d7a9))
- The writer emits a global dictionary layout for low-cardinality columns in the cascade. ([53b2a19](https://github.com/dfa1/vortex-java/commit/53b2a19), [d383765](https://github.com/dfa1/vortex-java/commit/d383765))
- Opt-in Zstd compression through `WriteOptions.withZstd(boolean)`. ([ea10d37](https://github.com/dfa1/vortex-java/commit/ea10d37))
- `DecodeContext.decodeChild(int, DType, long)` typed child-decode helper. ([d07faf0](https://github.com/dfa1/vortex-java/commit/d07faf0), [a1512da](https://github.com/dfa1/vortex-java/commit/a1512da))
- Typed accessors on concrete array types. ([84a34f4](https://github.com/dfa1/vortex-java/commit/84a34f4))

### Changed
- **Breaking:** `Array` drops `buffer(int)`, `child(int)` and `segment()`. ([bdb4e7d](https://github.com/dfa1/vortex-java/commit/bdb4e7d), [1283168](https://github.com/dfa1/vortex-java/commit/1283168), [ba5957c](https://github.com/dfa1/vortex-java/commit/ba5957c), [df6ab3f](https://github.com/dfa1/vortex-java/commit/df6ab3f), [bb7b656](https://github.com/dfa1/vortex-java/commit/bb7b656))
- `ArrayStats` is read on demand from the FlatBuffer node. ([9237e28](https://github.com/dfa1/vortex-java/commit/9237e28))

### Fixed
- `MaskedArray.segment()` delegates to its inner array. ([8a16119](https://github.com/dfa1/vortex-java/commit/8a16119))
- Constant-encoded array indexing broadcasts the index correctly. ([ed658b7](https://github.com/dfa1/vortex-java/commit/ed658b7))

[0.12.3]: https://github.com/dfa1/vortex-java/compare/v0.12.2...v0.12.3
[0.8.3]: https://github.com/dfa1/vortex-java/compare/v0.8.2...v0.8.3
[0.8.2]: https://github.com/dfa1/vortex-java/compare/v0.8.1...v0.8.2
[0.8.1]: https://github.com/dfa1/vortex-java/compare/v0.8.0...v0.8.1
[0.8.0]: https://github.com/dfa1/vortex-java/compare/v0.7.3...v0.8.0
[0.7.3]: https://github.com/dfa1/vortex-java/compare/v0.7.2...v0.7.3
[0.7.2]: https://github.com/dfa1/vortex-java/compare/v0.7.1...v0.7.2
[0.7.1]: https://github.com/dfa1/vortex-java/compare/v0.7.0...v0.7.1
[0.7.0]: https://github.com/dfa1/vortex-java/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/dfa1/vortex-java/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/dfa1/vortex-java/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/dfa1/vortex-java/compare/v0.3.2...v0.4.0

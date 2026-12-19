# AGENTS.md

Guidance for AI coding agents (Claude Code, Codex, Cursor, …) and humans working in this repository.
Reference material (module map, every command, test tags, fuzzing, code generators, file-format
internals, adding an encoding or extension type) is in [docs/development.md](docs/development.md).

## What it is

Java 25 native implementation of the [Vortex](https://github.com/vortex-data/vortex) columnar
file format. Uses FFM (`MemorySegment`/`Arena`) — never JNI or `sun.misc.Unsafe`.

The project's goal is behavioral parity with the Rust reference: what we write, what we accept on
read, how the compressor picks and cascades encodings (schemes, children, exclusions), defaults and
error cases all mirror Rust (look it up per [Reference implementation](#reference-implementation)).
A size or speed win is never a reason to diverge; report it as information. A deliberate divergence
needs an explicit decision, recorded where it applies (e.g. the stricter field-name rule in
`docs/compatibility.md`).

### Naming convention (benchmarks & comparisons)

One vocabulary across all artifacts (tables, identifiers, prose):
- `vortex-java` / `java*` — this project.
- `vortex-jni` / `jni*` — the perf competitor: the Vortex Rust reference's JNI bindings.
  Numbers include JNI-boundary cost, so never label it `vortex-rust` (inaccurate + flame-bait).
- `Rust` — reserved for the *correctness* ground-truth only (oracle/interop tests like
  `RustWritesJavaReadsIntegrationTest`, "Rust-written file"). Not a perf label.

Benchmark classes follow this: `JavaVsJni{Read,Write,Filter}Benchmark`,
`JniWritesJavaReadsBigFileBenchmark`, methods `javaXxx`/`jniXxx`.

## Modules

`fsst`, `core`, `reader`, `writer`; the bridges `csv`, `parquet`, `jdbc` (import), `arrow`,
`calcite`, `jdbc-driver` (`jdbc:vortex:`); `cli`, `inspector`, `bom`; unpublished: `fbs-gen`,
`proto-gen`, `integration`, `fuzz`, `performance`, `demo/*`. Package-level map:
[docs/development.md](docs/development.md#module-structure).

Dependency rule: `writer → core`, `reader → core`; writer never depends on reader, so code shared
by both lives in `core`. `Array` and subtypes are decode outputs — they live in `reader.array`, not
`core`.

## Branching

Trunk-based, `main` always green. The repo allows rebase merges only (squash and merge commits are
disabled), so every commit of a PR lands on `main` as is: each commit is one logical change that
builds and passes on its own. A PR may hold several (e.g. a fix, then the test-harness fix it
exposed); fold fixups and review rounds into the commit they belong to, force-push, then
`gh pr merge --rebase`.

Work one ticket at a time, start to end, straight to `main`. No stacked PRs and no branches built
on an unmerged branch: finish the ticket, get CI green, merge, then start the next from the updated
`main`. If the next piece depends on an open PR, wait for it to merge instead of stacking. Split
work into PRs that each stand alone on `main`.

History stays linear: rebase on the latest `origin/main` before merging, and never create a merge
commit (redo it with a rebase if one slips in).

## When a change is done

- It builds and its tests pass: `./mvnw verify` on the modules it touches (with `-am`). `test` is
  not enough for public API, cross-module or Javadoc changes, since failsafe integration tests and
  the Javadoc check run only in `verify`. Check the summary says `BUILD SUCCESS` and that the
  expected tests ran: `-q` hides a failure, and surefire reports from an earlier run go stale.
- A change to what is written to, or read from, a `.vortex` file has a vortex-jni cross-check
  (see [Testing](#testing)).
- The living docs and the CHANGELOG entry it needs are in the same commit
  (see [Documentation](#documentation-is-part-of-every-change)).

## Commands

Don't `mvn install` / `./mvnw install`: an installed snapshot in `~/.m2` can stand in for a sibling
module's current sources, so builds use `-am` instead. Normal builds need no external tools;
generated `fbs`/`proto` sources are committed under `core/src/main/java`.

```bash
./mvnw verify                              # build all
./mvnw test -pl reader -am                 # one module (-am: sibling jars are never installed)
./mvnw test -pl reader -am -Dtest=MyTest#m -Dsurefire.failIfNoSpecifiedTests=false  # one test
./mvnw verify -pl integration -am -Dit.test="RustWritesJavaReadsIntegrationTest#method"  # failsafe
./bench JavaVsJniReadBenchmark.javaReadVolume   # benchmark — always a ClassName.methodName filter
```

Slow, Raincloud, large and integration-fuzz tests are tag-excluded locally; clear the exclusion
with `-Dvortex.it.excludedGroups=`. The full command list, the tags, fuzzing and how to regenerate
the `fbs`/`proto` codecs are in [docs/development.md](docs/development.md#commands); mutation
testing is in [docs/testing.md](docs/testing.md#mutation-testing-pit--p-pitest).

### Releasing

```bash
scripts/release.sh <version> [<next>-SNAPSHOT]   # next defaults to the next patch
```

The script refuses unless you are on a clean `main` equal to `origin/main`, CI is green for that
commit, the tag is new and `CHANGELOG.md` has the `## [<version>] — <date>` section. It then runs
the two steps below, which are what to run by hand if it is unavailable:

```bash
./mvnw --batch-mode release:clean release:prepare \
    -DreleaseVersion=<version> -DdevelopmentVersion=<next>-SNAPSHOT
git push && git push --tags          # GitHub Actions deploys the tag to Maven Central
```

The tag push also creates the GitHub release, from the version's CHANGELOG section
(`.github/workflows/publish.yml`), with the signed `vortex-cli-<v>-all.jar` and
`vortex-jdbc-driver-<v>-all.jar` attached: those shaded jars are not published to Central (#946),
so the release is made even when the Central deploy fails, and a rerun of the job replaces its
jars. The section ends with a `### Contributors` bullet thanking every outside commit author since
the last tag by `@login`, cleanups and tests included; the script refuses to release while one is
missing.

## Memory and hot loops

`VortexReader` memory-maps the file; every `Array` a scan returns is a zero-copy slice whose
lifetime is the reader's (or the caller's arena, see
[docs/development.md](docs/development.md#caller-owned-arenas)).

Decode output is allocated off-heap from the context, never `new byte[]` +
`MemorySegment.ofArray()`: that adds GC pressure and an extra copy. If a private helper lacks the
`DecodeContext`, pass an `Arena arena` from the `decode()` call site.

```java
MemorySegment out = MemorySegment.ofArray(new byte[(int) (n * elemBytes)]); // wrong: heap + copy
MemorySegment out = ctx.arena().allocate(n * elemBytes);                     // right
```

Every encoded buffer is an `EncodedBuffer` declaring its element alignment
(`EncodedBuffer.of(seg, ptype)`, `EncodedBuffer.bytes(seg)` for bitmaps/strings/opaque bytes).
Rust holds a buffer to exactly that: less fails array construction, more aborts the JVM on the
first row-range slice.

In a per-element loop, no modulo, division or variable-target branch. C2 does not vectorize a loop
containing `Op_ModL`/`Op_DivL` (there is no SIMD integer divide), a loop-invariant divisor does not
help (strength reduction needs a compile-time constant), and scalar modulo costs 20–40 cycles; one
modulo in a 1M-row body has caused 5–10× regressions here. The same goes for bounds or validity-bit
checks and sign-extension switches — anything making the body non-uniform. Branch-split instead:
hoist the check once and gate two specialized loop bodies.

```java
long cap = SegmentBroadcast.capacity(src, 8);
if (cap == n) {                                  // fast path: zero modulos, vectorizes
    for (long i = 0; i < n; i++) { out.setAtIndex(LE_LONG, i, src.getAtIndex(LE_LONG, i)); }
} else {                                          // slow path: only ConstantEncoding broadcast
    for (long i = 0; i < n; i++) { out.setAtIndex(LE_LONG, i, src.getAtIndex(LE_LONG, i % cap)); }
}
```

Profile with JFR (`-prof stack:lines=10`); `idiv`/`sdiv`/arithmetic helpers as the hot frame is
almost always this.

## Security contract

The reader memory-maps and parses untrusted binary input. Every malformed input must throw
`VortexException`, never `ArrayIndexOutOfBoundsException`, `NegativeArraySizeException`,
`OutOfMemoryError`, `StackOverflowError`, a raw FlatBuffer runtime exception, or a Protobuf parser
exception. Reject input where it enters, as Rust does: FlatBuffers are verified whole when parsed,
dtype and layout tree shape at open, and only segment contents at decode. See the [`security` issues](https://github.com/dfa1/vortex-java/labels/security) for the current gap list (per-encoding adversarial
tests, resource caps, fuzz infra) and [ADR 0003](adr/0003-vortex-exception-sanitization.md) /
[ADR 0004](adr/0004-resource-caps-read-options.md) for the design.

## Reference implementation

Parity means Rust at the tag the root `pom.xml` pins (`vortex-jni.version`), not Rust's `main`:
read every Rust file at that ref, e.g. `gh api "repos/vortex-data/vortex/contents/<path>?ref=<tag>"`.

1. **Specs** — `docs/specs/` in `vortex-data/vortex` at the tag: `file-format.md`, `dtype-format.md`,
   `scalar-format.md`, `editions.md`, `versioning/array-wire-ids.md`. They cover the file, dtypes,
   scalars and editions; no spec covers each encoding's buffers or validity.
2. **Rust source** — `vortex-data/vortex` at the tag, the authority for encodings:
   `encodings/fastlanes/src/{bitpacking,for_,delta,rle}/`, `encodings/sparse/src/`,
   `encodings/alp/src/alp/`, layouts under `vortex-layout/src/layouts/`; FastLanes kernels in
   `spiraldb/fastlanes` (`src/bitpacking.rs`, `src/macros.rs`).

Don't reverse-engineer wire formats by probing bytes: a file shows what one writer emitted, not
what the format allows. Read the spec first, then the Rust `serialize`/`deserialize` vtable if the
spec is ambiguous.

## Design decisions

- **DType is pluggable only via `Extension`.** `DType` is a sealed interface; downstream code must
  not add variants. Use `new DType.Extension(ExtensionId.parse("ip.address"), new DType.Primitive(PType.I32, false),
  OpaqueMetadata.EMPTY, false)` and register an `ExtensionDecoder`/`ExtensionEncoder` on
  `ReadRegistry`/`WriteRegistry`. Mirrors Rust's `ExtVTable` (`vortex.date`, `vortex.uuid`, …): an
  unregistered id fails the read unless `allowUnknown()`, then reads as storage. No SPI for DType
  variants planned.
- **Extension metadata is typed, bytes exist only at the wire.** `DType.Extension#metadata()` is an
  `ExtensionMetadata`, an open interface whose implementations must be records (checked by
  `DType.Extension`), so dtypes compare by value. As Rust's `ExtVTable::{de,}serialize_metadata`,
  the reader parses (`ExtensionMetadataParser` for the well-known ids, `ExtensionDecoder#parseMetadata`
  for the rest, at open) and the writer serializes (`DTypeFbsSerializer`, `ExtensionEncoder#serializeMetadata`);
  `core` holds only the types. Bytes nothing parses stay `OpaqueMetadata` (Rust's `ForeignExtMetadata`).
- **Encoding and layout decode are both pluggable via builder-only registries** — no
  `ServiceLoader`. Encodings register on `ReadRegistry`/`WriteRegistry`
  (`ReadRegistry.builder().registerDefaults().register(custom).build()`); layouts register on
  `LayoutRegistry` (`LayoutRegistry.builder().registerDefaults().register(custom).build()`, pass to
  `VortexReader.open(path, readRegistry, layoutRegistry)`). Builder-registered only, by decision:
  the Rust reference registers encodings and layouts explicitly on the session (no auto-discovery
  exists there), and a classpath jar must not silently change decode/scan behavior — registration
  stays visible at the `open()`/`create()` call site. Unknown encodings can be opted into an
  allow-unknown passthrough (`ReadRegistry.Builder#allowUnknown()`); unknown layouts always fail
  loudly (`VortexException`, Rust default; no allowUnknown for layouts). Scope: the layout SPI covers
  full-column subtree decode; zone-map pruning, filtered scans, and chunk planning recognize the
  built-in layouts only.
- **Options types are plain final classes with a private constructor** (`WriteOptions`, `ScanOptions`,
  and the CSV/Parquet/JDBC import and export options): a `defaults()` or named factory returns the
  starting point and `withXxx` methods return copies. Never a record and never a public
  constructor — they hold callbacks or executors with no meaningful `equals`, and a constructor
  freezes the field list as API.
- **The Vector API implementation is Rust-parity too** (#535): float sums are sequential and the `I64` sum
  vectorizes only when no prefix can overflow, else runs the checked sequential loop. It is opt-in
  (`--add-modules jdk.incubator.vector`) because the module is still incubating, not because it differs.
- **Editions are a client-side write/read policy, not part of the wire format** (ADR 0023).
  `WriteOptions#editions()` gates which encodings and extension dtypes a write may emit and is checked/enforced entirely
  at write time; nothing about a targeted edition is ever persisted into a `.vortex` file — the
  compatibility guarantee is always re-derivable from the encoding ids already in the footer plus
  the shared `Editions` catalog. `EditionFamily` is a closed enum (`CORE`/`PREVIEW`/`ZSTD`/`UNSTABLE`, Rust's families), unlike
  `EncodingId`/`LayoutId`'s sealed-interface-plus-`Custom` shape: a private edition family would
  carry no real cross-implementation guarantee, so there is no legitimate use case for one.
- **Never build ADBC on the JDBC driver** (#729).
- **Small public APIs.** Don't expose internals — when in doubt, leave it out or make it private.
- **POM deps** grouped with comments: `<!-- production -->` then `<!-- testing -->`, each with
  project-internal (`io.github.dfa1.vortex:*`) deps first, then external. Omit empty sections.

## Documentation is part of every change

Living docs ship in the same commit as the change they describe, never as a follow-up sweep. A
change touching public API, module structure, wire behavior, or policy updates whichever apply:
`docs/reference.md`, `docs/compatibility.md`, `docs/development.md`, this file, and the
`## [Unreleased]` CHANGELOG entry (per the `changelog` skill's style). Historical records (`adr/`)
are exempt — they describe the past. `DocsConsistencyTest` fails the build on class, method and
link claims in the living docs that no longer resolve; prose it cannot check is on you.

### Changelog entries

One sentence + a link to the PR/issue/commit, nothing else (the `changelog` skill has the full
procedure):

```
- Bit-packing encodes about 45% faster. ([#475](https://github.com/dfa1/vortex-java/issues/475))
```

- As few entries as possible: one per user-visible story, not one per PR or per bug. Before
  adding an entry, look for one in the unreleased section telling the same story (a parity bump,
  "SQL orders floats as DuckDB does") and widen it, appending the new link, instead of adding a line.
  Name what a user sees, not the mechanism.
- A headline figure ("by 10%") is fine. Rationale, benchmark tables and before/after numbers belong
  in the commit message and code, never the changelog.
- No `Highlights` prose, and no tests/CI/build/docs-only entries.
- Release notes are the version's CHANGELOG section verbatim; after rewriting a released section,
  regenerate its GitHub release with `gh release edit vX.Y.Z --notes-file`.

## Code style

Match the surrounding code; these are the conventions it follows. Checkstyle (`checkstyle.xml`)
and Sonar enforce part of them, and the quality gate expects zero Sonar bugs and smells.

- 4-space indent; no `sun.misc.Unsafe` or internal JDK APIs.
- American English everywhere (javadoc, comments, identifiers):
  `recognize`/`optimize`/`finalize`/`serialize`/`normalize`/`behavior`/`color`, never
  `-ise`/`-isation`/`-our`, as the JDK does (`Object.finalize`, `Serializable`).
- Prefer explicit over clever; fail fast on unhandled cases.
- Reuse the JDK rather than inventing parallel APIs (override `Iterator.forEachRemaining`, don't add
  `forEachChunk`); use `Optional`, records, sealed types, pattern switches, virtual threads, FFM.
  New APIs should feel like JDK APIs.
- Braces on every `if`/`else`/`for`/`while`, even one-liners (`if (c) { return a; }`). Checkstyle
  does not enforce this one.
- No closing parenthesis alone on its line (checkstyle): a declaration stays on one line, or wraps
  its parameters and ends the last one with `) {`.
- No ternary that wraps or binds. A `?:` that spans lines, or whose condition binds a pattern
  (`x instanceof Foo f && … ? f.a() : x`), is an `if`: assign the default, then override it.
  A short one-line ternary (`n == 0 ? 1 : n`) is fine.
- Enums: no `values()` on a call path. It allocates a fresh array on every call (64 B for `PType`),
  which the JIT does not remove. Look a constant up by wire tag, ordinal or number with a `switch`
  expression: no allocation, and about 4x faster than `values()[i]` when the ordinals repeat, as in
  real files. Pin it to the declaration order with an `@EnumSource` round-trip test (the generated
  proto enums already do this). To iterate all constants, take the array once:
  `private static final List<X> ALL = List.of(values());`. `values()` in a static initializer is
  fine; tests are exempt.
- Time quantities are `java.time.Duration`, not `long` (no `long timeoutMs`/`delayNanos`), except
  low-level JDK interop taking `long ns` (`Thread.sleep`, `LockSupport.parkNanos`,
  `System.nanoTime` math): convert at the call site via `duration.toNanos()`/`toMillis()`.
- File paths stay `Path`, not `String`. Build with `Path.of(first, more...)`/`resolve`, take parts
  with `getFileName()`/`getParent()`/the name elements, pick files with a `PathMatcher` glob
  (`glob:**.md`); `toString()` only at the edge (a message, a URI). A path's string form has the
  platform separator, so string surgery on it breaks on Windows (#782).

### Javadoc

`./mvnw verify` runs Javadoc with errors and warnings both failing the build: a broken `[Type#member]`
link, a missing `@param`/`@return`, an undocumented public member or record component.
Unpublished modules (`performance`, `demo/*`, `fbs-gen`, `proto-gen`) allow undocumented members
but still fail on broken links. What the build doesn't tell you:

- Write `///` Markdown, not HTML (checkstyle rejects `<p>`, `<ul>`, `<pre>`, …): blank `///` for
  paragraphs, `- ` lists, fenced code, `**bold**`.
- A link target the module cannot see is an error: writer must not link reader types, and `fbs-gen`
  must not link the `core.fbs` classes it generates — name those in backticks.
- `@see` alone counts as no description.
- The plugin skips a module whose sources are unchanged, so check after `clean` when hunting
  warnings. Ad-hoc check: `./mvnw package -DskipTests javadoc:javadoc -fae`; the bare
  `./mvnw javadoc:javadoc` fails on dependency resolution, since it runs no lifecycle phase and the
  reactor jars do not exist.

## Testing

- Cover happy path, negative cases (invalid input / errors), and corners (empty, zero, max,
  boundaries). Unit tests must be fast — no file I/O, network, or sleep; mock or use in-memory data.
- **Integration tests are ground truth** (no formal spec): interop with the Rust reference. Write
  one for every encoding round-trip and file-format boundary. Include **filtered and row-range**
  vortex-jni reads, not just full scans: a full scan never prunes or slices, which hid a JVM abort
  (buffer alignment) and silently empty filtered results (zone stride) until 0.15.x.
- **Every fix and feature that changes what is written to, or read from, a `.vortex` file gets a
  cross-check test against vortex-jni**, not only Java unit tests: vortex-jni writes and Java reads,
  and/or Java writes and vortex-jni reads, asserting both agree. Write it first, so it fails without
  the change. Java-only tests share Java's assumptions; cross-checks are what caught unknown
  extension ids that Rust refuses, absent extension metadata that made files unreadable, and
  `vortex.date` milliseconds read as days (#547). A change above the file (CLI, SQL layer, import
  mapping) is checked against its own oracle instead: the SQL logic tests, the Parquet sibling.
- **Rust's SQL logic tests run verbatim** (`RustSqlLogicTestIntegrationTest`, #893): the `.slt`
  files of `vortex-sqllogictest/slt` at the pinned tag, copied byte for byte to
  `integration/src/test/resources/slt/rust/`, run through the Calcite adapter with every `COPY` written
  by vortex-java and again by vortex-jni. A record the SQL layer cannot run goes in `slt/rust/SKIPS`
  with the reason; a wrong answer is a bug, its record the regression test. On every pin bump, re-copy
  the files and re-triage `SKIPS`.
- **Comparing two reads of the same file goes through `ArrowOracle`** (`integration`, #824): it
  scans the file through the Arrow export (#729) and through vortex-jni and asserts the two Arrow
  streams agree, schema and rows alike, so a test states the scan once as a `ScanOptions` instead of
  keeping its own `readJava`/`readJni` pair with its own normalization of `Text`, nulls and ordering.
  vortex-jni stays the oracle; Arrow is only the format both sides meet in. It covers the dtypes the
  export maps, which is every dtype but `DType.Union` (Rust exports none either); such a column keeps
  reading through the per-row array API.
- **Comparing two writes of the same data goes through `WriteParityOracle`** (`integration`, #840): one
  set of Arrow batches is written by vortex-jni and by vortex-java through `ArrowImport`, then the two
  files must hold the same data (`ArrowOracle`) and the same `EncodingTrees`, so a test builds its input
  once instead of as Java arrays and Arrow vectors that drift apart. `assertSameData` checks only the
  data, for input whose trees are known to diverge. Checks on file sizes, zone and file statistics
  still compare the files directly.
- JUnit 5 + Mockito (BDDMockito) + AssertJ. Class under test named `sut`. Every test has
  `// Given` / `// When` / `// Then`. BDDMockito only: `given(mock.m()).willReturn(v)` /
  `then(...)` (static-import only `given`/`then`, never `willReturn`/`willThrow`).
- Prefer `@ParameterizedTest` over copy-paste (`@ValueSource`, else `@ArgumentsSource`/named cases).
  For large input spaces use seeded-random `@MethodSource` generators — they find corners examples
  miss. Put generators in `RandomArrays` (integration) or a similar util; keep counts low (10–30)
  when the test does file I/O or JNI.
- **Large arrays: `isEqualTo`, never `containsExactly`.** AssertJ's `containsExactly` is O(n²) even when
  it passes: on 500k elements it costs ~20 s locally and ~80 s on CI (`RepartitionerTest` 19 s → 0.1 s,
  `DictLayoutInteropIntegrationTest` 82 s on CI, 43 s → 3 s locally). `isEqualTo` on arrays is a linear `Arrays.equals`.
- **Test classes run concurrently**, unit (the parent pom's surefire parameters) and integration
  (`integration/src/test/resources/junit-platform.properties`) alike, so no mutable static state and no
  global JVM settings (system properties, default locale); a class that needs the JVM to itself takes
  `@Isolated`, as every JFR events test does through `JfrRecorderBase`. `cli` (its tests swap
  `System.out`/`System.err`) and `fuzz` (Jazzer) run one class at a time. vortex-jni scans are **unordered by default**
  (`ScanOptions#ordered()` is `false`) and do reorder under that load: wrap the options with the integration
  module's `JniScans` helper, or set `ordered(true)`, whenever the result is compared row by row.
- `@Nested` groups related scenarios (`@BeforeEach` in a nested class applies only to it). Private
  helpers go after all `@Test` methods.

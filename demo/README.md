# Vortex HTTP range demo

Shows that a filtered, projected `VortexHttpReader` scan over HTTP fetches only the bytes it
actually touches — not the whole file — using nothing but plain HTTP `Range` requests. No cloud
account, no query service: just a `.vortex` file sitting behind a minimal object-storage server.

Three standalone tools:

| Module | Artifact | What it does |
|---|---|---|
| `fakedata-generator` | `vortex-fakedata-generator.jar` | Generates a synthetic `.vortex` file from a compact column-description grammar |
| `server` | `vortex-server.jar` | Minimal object-storage HTTP server — `GET`/`HEAD` with byte-range support, `PUT`, listing |
| `client` | `vortex-demo.jar` | Uploads a file, runs a time-range-filtered/projected scan, reports bytes fetched vs. the file's full size |

## Build once

```bash
./mvnw package -pl demo/server,demo/fakedata-generator,demo/client -am -DskipTests
```

Produces:

```
demo/server/target/vortex-server.jar
demo/fakedata-generator/target/vortex-fakedata-generator.jar
demo/client/target/vortex-demo.jar
```

## Run the live demo (two terminals)

**Terminal 1 — start the server** (serves whatever directory you point it at, on whatever port):

```bash
java -jar demo/server/target/vortex-server.jar 8080 /tmp/vortex-demo-data
```

Leave it running — it logs every request it serves, which is the point: you'll watch it print a
handful of small `Range` fetches instead of one big download.

**Terminal 2 — generate the dataset:**

```bash
java -jar demo/fakedata-generator/target/vortex-fakedata-generator.jar \
    --rows 2000000 --out /tmp/trades.vortex \
    "timestamp:i64:series(1700000000000,1000)" \
    "symbol:utf8:enum(SYM,30)" \
    "price:f64:range(50,150)" \
    "volume:i64:range(100,10000)"
```

Prints a live progress bar with ETA to stderr while writing (throttled, so it won't flood the
terminal — only really visible on larger row counts). 2,000,000 rows, real compression
(`cascading(3)`, the generator's default) — no clustering trick needed. The `timestamp` column is
a `series(...)`, so it's naturally in row order simply because that's the order it was generated
in, exactly like a real append-only ingestion stream.

**Terminal 2 — upload it, then query it:**

```bash
java -jar demo/client/target/vortex-demo.jar --upload /tmp/trades.vortex http://127.0.0.1:8080/
java -jar demo/client/target/vortex-demo.jar http://127.0.0.1:8080/trades.vortex
```

The first command just copies the file to the server and exits — no query. The second queries the
object directly by URL: no local file, no upload, it's already there. Run the second command again
with different `--range`/`--project` values to try other queries against the same uploaded object
without re-uploading it.

By default this filters `timestamp` to a narrow window (50,000 of the 2,000,000 rows) and
projects `price` — a realistic "give me this time range" query, not an equality match on some
other column. While the scan runs, a live "bytes downloaded so far" counter updates in place on
stderr — the audience watches it climb a little, then stop well short of the file's full size,
rather than just seeing a single number appear at the end. It's mostly visible on larger row
counts, since a small scan can finish before the first redraw.

Expected output (numbers will vary slightly with row count):

```
Scanning for 1701000000000 <= timestamp <= 1701049999000, projecting 'price' over HTTP...

  Downloaded so far: 401,644 / 24,552,440 bytes (1.6%)
Matched rows: 131072
Bytes fetched over HTTP during the scan: 1,363,118 / 24,552,440 (5.55% of the object)
```

Switch back to **Terminal 1** — you'll see the `PUT` (the upload) followed by a small number of
`GET ... range=bytes=...` lines, each a few hundred KB, not one 24 MB download.

## One-terminal version (no server to manage)

Pass a local file path instead of a URL and the client embeds its own server, uploads to it, and
queries it in one shot:

```bash
java -jar demo/client/target/vortex-demo.jar /tmp/trades.vortex
```

Good for a quick local check; the two-terminal version is more compelling live, since the
audience can watch the server's request log update in real time.

## Customizing the story

- **Different filter/projection** — `vortex-demo` accepts `--range COLUMN:MIN:MAX` and `--project`
  (numeric-range filter, not equality — see below for why). Match these to whatever schema you
  generate, e.g. `--range price:100:105 --project timestamp`.
- **Different dataset shape** — `vortex-fakedata-generator`'s column grammar is
  `name:type:generator(args)`. Run it with no arguments for the full grammar reference
  (types, generators, an example). The `series(start,step)` generator is a direct nod to SQL's
  `generate_series`.
- **Why a range filter on `timestamp`, not equality on `symbol`** — there is deliberately no
  "sort the rows before writing" option anywhere in this demo: real data never arrives pre-sorted
  by whatever column a later query happens to filter on, so faking that clustering would
  misrepresent the workload this is meant to demonstrate. A `series(...)` column is naturally
  ordered by row position without any sorting, which zone-map pruning can exploit for a
  range query; an `enum(...)` column's values are scattered uniformly across every chunk by
  design, so an equality filter on it (e.g. `symbol == "SYM015"`) has nothing to prune — every
  chunk could contain a match.
- **Why filtering `price` outside its range now prunes fully, but overlapping it still doesn't** —
  a `range()`-generated `f64` column has no natural clustering by row position (unlike `series(...)`
  `timestamp`), so any filter that *overlaps* its data range still touches most chunks — that part
  is expected, not a bug. A filter *entirely outside* the range (e.g. `[5, 6]` when every value is
  in `[50, 150)`) is different: with #382 fixed, ALP-RD now computes zone-map `min`/`max`, so that
  case prunes down to a couple of stray range fetches (well under 1% of the file) instead of the
  ~54% it used to fetch when ALP-RD reported no stats at all.

## Bugs this demo surfaced

Building this surfaced four real gaps in zone-map pruning in vortex-java's `reader`/`writer`
modules — all four are now fixed:

- [#378](https://github.com/dfa1/vortex-java/issues/378) — `WriteOptions`'s default
  `globalDict=true` silently defeated zone-map pruning for `Utf8` columns.
- [#379](https://github.com/dfa1/vortex-java/issues/379) — a cascade-selected encoder
  (`cascading(depth) > 0`) dropped zone-map min/max stats, keeping only `sum`.
- [#380](https://github.com/dfa1/vortex-java/issues/380) — checking whether an HTTP-backed chunk
  could be pruned fetched that chunk's *entire* segment first, costing as much bandwidth as just
  reading it.
- [#382](https://github.com/dfa1/vortex-java/issues/382) — `AlpRdEncodingEncoder` never emitted
  zone-map min/max stats at all, so any column the cascade routed through ALP-RD (typically `f64`)
  never pruned, independent of the filter (see above).

This demo's numbers reflect the fixed behavior for #378-#380 and #382. If you're running against
an older vortex-java build, pruning may not work at all and the byte percentage will be much higher
than shown above.

# Telemetry service demo

`telemetry` (`vortex-telemetry.jar`, [#462](https://github.com/dfa1/vortex-java/issues/462)) is a
log/metrics service whose only storage is a directory of `.vortex` files. It ingests logs over
**OTLP/HTTP** (`POST /v1/logs`, protobuf, parsed with the protocol's own generated classes from
`opentelemetry-proto`), so any OpenTelemetry SDK or Collector can ship to it, and plain
[logfmt](https://brandur.org/logfmt) lines (`POST /logs`). It buffers them, and every 250,000 rows
or 10 seconds seals them (sorted by `ts`) into a numbered `000008.vortex`. A query skips whole
files by the time range the manifest records, then 8192-row zones by Vortex's zone maps, then
filters rows.

## Vortex APIs used here

Most of the module is the storage engine around Vortex (WAL, manifest, compaction) and the OTLP
plumbing. The vortex-java calls are in a handful of methods of
[`LogStore`](telemetry/src/main/java/io/github/dfa1/vortex/demo/telemetry/LogStore.java):

- **Schema** (`SCHEMA`): `DType.structBuilder().field(name, DTypes.I64)…build()`, one field per
  column, `ColumnName` constants shared by writer and reader.
- **Write a file** (`seal`): `VortexWriter.create(channel, SCHEMA, WriteOptions.defaults().withExecutor(pool))`,
  then one `writeChunk(c -> c.put(TS, longs).put(MSG, strings)…)` with plain Java arrays. The
  executor compresses columns in parallel; the writer splits the chunk and writes zone maps itself.
- **Filtered scan** (`search`): `ScanOptions.all().withFilter(ScanFilter.gte(TS, from).and(ScanFilter.lte(TS, to)).and(ScanFilter.eq(LEVEL, level)))`.
  Zones whose min/max cannot match are never decoded; matching chunks arrive already row-filtered.
- **Projection** (`metrics`): `ScanOptions.columns(TS, STATUS, LATENCY_MS)` reads three columns and
  never touches the text columns, most of each file's bytes.
- **Reading values** (`read`, `toEvents`): `VortexReader.open(path)`, `reader.scan(options)` as an
  iterator of `Chunk`s, each closed after use, and typed columns via `chunk.column(TS)` as
  `LongArray`, `IntArray` or `VarBinArray` (`getLong(r)`, `getString(r)`).
- **Metadata without decoding** (`stats`): `scan(...).chunkRowCounts()` counts rows from the layout.

Two library limits shape the design: a `.vortex` file is written once, so a stream needs a buffer
and a log in front of it, and a `VortexReader` maps its file into a confined arena, so it cannot be
shared across threads and each query opens its files again
([#814](https://github.com/dfa1/vortex-java/issues/814)).

An OTLP record maps onto columns following the log data model: `service.name` → `service`,
severity → `level`, `trace_id` as hex, `http.response.status_code` → `status`, `latency_ms` →
`latency_ms`, body → `msg`. Every other record and resource attribute is kept in an `attributes`
column as logfmt (`http.route=/api/cart telemetry.sdk.language=java`); unknown logfmt keys land
there too.

Its storage engine borrows from RocksDB, with `.vortex` files as the SSTs:

- **Write-ahead log** — `POST /logs` answers only once its events are fsynced to `000007.log`;
  a seal deletes the segments it covered, and a restart replays the rest (try `kill -9`).
- **MANIFEST** — one counter numbers every file. `MANIFEST-<n>` logs each change to the live
  files as one fsynced line (`log=7 next=10 add=8:<minTs>:<maxTs> delete=3`), so a flush's file
  and its WAL floor, or a compaction's output and its deleted inputs, commit together; `CURRENT`
  names the live manifest. A restart replays it, rolls over to a new one, and deletes whatever it
  does not list: sealed WAL segments, an orphaned file, a crashed compaction's leftover inputs.
- **Compaction** — the 10-second roll seals tiny files under light traffic; the same background
  thread merges runs of 4+ time-adjacent files under 1 MiB into one (`POST /compact` forces it).
- **TTL** — files whose newest event is older than the retention (third `serve` argument, an
  ISO-8601 duration, default `P7D`) are deleted whole.

```bash
./mvnw package -pl demo/telemetry -am -DskipTests
java -jar demo/telemetry/target/vortex-telemetry.jar serve 8080 /tmp/telemetry PT24H    # terminal 1
java -jar demo/telemetry/target/vortex-telemetry.jar generate http://localhost:8080 2000000   # terminal 2
```

`generate` posts an hour of traffic from five services, with a `payments` incident (5xx errors and
20× latency) in minutes 40 to 45, and prints that incident's `from`/`to`. Then:

```bash
curl "localhost:8080/metrics?step=600000"                                         # 10-minute buckets: the spike
curl "localhost:8080/metrics?from=$FROM&to=$TO&step=60000&service=payments"       # per minute, one service
curl "localhost:8080/logs?from=$FROM&to=$TO&level=ERROR&service=payments&limit=20"   # the error lines
```

Or ask in SQL: `POST /sql` runs a query through vortex-java's Calcite adapter over the sealed
files, exposed together as one table `logs`, and answers in CSV (at most 10,000 rows):

```bash
curl localhost:8080/sql -d "select service, count(*) as errors, max(latency_ms) as worst_ms
                            from logs where status >= 500 group by service order by errors desc"
```

```
service,errors,worst_ms
payments,5932,3360
api-gateway,416,120
...
```

The adapter maps one file to one table, so each query registers the live files and a `logs` view
over their `UNION ALL`; filters, projections and aggregates still push down into each file's scan.
Like the other queries, SQL sees sealed events only, not the buffer.

Mixed load: two writers emit live log records at 10,000/s each through the real OpenTelemetry Java
SDK (one SDK per service, batching processor, OTLP/HTTP exporter on the JDK `HttpClient`), while
readers join one at a time, each firing random 10 second to 2 minute searches and metrics queries
back to back, a few thousand rows each; one line a second shows events/s, export latency, queries/s
and query latency:

```bash
java -jar demo/telemetry/target/vortex-telemetry.jar load http://localhost:8080 PT60S 32
```

On a 10-core laptop over 1M generated events, 16 readers run about 3,600 queries/s (query p50
2 ms, p99 12 ms) while the writers keep their 20,000 events/s with no failed export. Each query
opens the files it reads, and that is not where the time goes: a prototype keeping one reader
per file open, shared across threads, measured no faster. A JFR profile puts it in row-at-a-time work,
per-row memory access checks and predicate tests, with decompression itself near 4%.

Two optional arguments raise the write side, writer count and events/s per writer; `0` readers
measures ingest alone:

```bash
java -jar demo/telemetry/target/vortex-telemetry.jar load http://localhost:8080 PT20S 0 8 100000
```

Durable ingest (every acknowledged event fsynced) reaches about 800,000 events/s on that laptop,
client and server sharing it, with no record dropped; with 16 readers on top it holds 400,000/s.
Three more RocksDB ideas got it there from 500,000/s and multi-second stalls:

- **Group commit** — one fsync covers every WAL write before it, so concurrent exports share it
  instead of queueing for their own under the append lock (the cap at 500,000/s, CPUs 60% idle).
- **Background flush** — a full buffer is sealed on a flusher thread, never on the request that
  filled it, and columns compress in parallel (`WriteOptions.withExecutor`).
- **Write stall** — at 1,000,000 buffered events `/v1/logs` answers `503` with `Retry-After`,
  which OTLP clients retry, rather than letting the heap fill. Past what seals can drain (here a
  1,200,000/s target) throughput swings between bursts and the exporter's retry backoff.

The run ends with the server's `GET /stats`, the database's size (here after a 60 s, 32-reader run
on top of the 2M generated events):

```
1,200,000 events written by this run; database at the end:
files 14
rows 3,111,405
bytes 53,928,119
bytes/event 17.3
wal bytes 21,673,533
buffered events 88,595
```

Sealed, a `generate` event takes about 15 bytes and an OTLP one about 22: its trace id is 128 bits,
not 64, and it carries attributes. Still in the WAL as logfmt, an event takes 115 to 245 bytes.

`/metrics` reads only `ts`, `status` and `latency_ms`, never the text columns. The server prints
how many files each query opened and skipped. 2,000,000 events, roughly 250 MB as logfmt, take
29 MB in eight files; each query above answers in about 130 ms.

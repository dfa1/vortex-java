# ADR 0001: LSM storage for the telemetry demo, after RocksDB

The telemetry demo's own decision record, not the library's (those are in the top-level `adr/`).

- **Status:** Accepted
- **Date:** 2026-12-05
- **Deciders:** project maintainer
- **Supersedes:** —
- **Superseded by:** —
- **Related:** [#462](https://github.com/dfa1/vortex-java/issues/462),
  [PR #813](https://github.com/dfa1/vortex-java/pull/813)

## Context

#462 asks for a demo of a service that uses Vortex as the backend for logs and timeseries. The
`demo/telemetry` module is that service. It ingests OTLP/HTTP and logfmt logs, and answers log searches and
request metrics over time ranges. Vortex files suit the read side: columnar, compressed to about
15–22 bytes an event, with zone maps that skip 8192-row zones. They do not suit the write side on
their own: a `.vortex` file is written once and immutable, while telemetry arrives as a continuous
stream of small batches that must be durable when acknowledged.

That is the problem a log-structured merge tree solves, and RocksDB is the reference design most
readers know. The demo takes RocksDB's design and changes only what Vortex makes different: the
sorted files are `.vortex` files, ordered by time instead of by key.

The design was reached in steps, and two intermediate versions were dropped:

1. The live files were the directory listing, each named `logs-<minTs>-<maxTs>.vortex`. A crash
   between sealing a file and deleting its WAL segments replayed those rows twice, two flushes
   with the same time range overwrote each other, and a crash mid-compaction left the merged file
   and some of its inputs both live.
2. The WAL position was added to the file name (`logs-<minTs>-<maxTs>-<walSeq>.vortex`), making
   the rename the commit. That fixed the replay but not the compaction case, which changes several
   files in one step.

## Decision

The storage engine (`LogStore`, `Manifest`) reuses RocksDB's design:

- **Memtable.** Appends buffer in memory. The buffer is sealed into one `.vortex` file every
  250,000 rows or 10 seconds, sorted by `ts`, so each zone covers a narrow time slice. Sealing
  runs on a background flusher thread, and the writer compresses columns in parallel
  (`WriteOptions.withExecutor`).
- **Write-ahead log.** Each append is one logfmt line per event in the current segment, fsynced
  before the append returns. `LogEvent.format()` escapes line breaks and quotes every value that
  needs it, so every event round-trips through one line. **Group commit**: one fsync covers every
  write before it, so concurrent appends share it. A flush switches to a new segment before it
  takes the buffer, so a failure leaves both as they were.
- **One file-number counter.** WAL segments (`000007.log`), sealed files (`000008.vortex`) and
  manifests (`MANIFEST-000009`) take their numbers from one increasing counter, never reused.
- **MANIFEST.** An append-only log of edits to the set of live files, one fsynced line each:
  `log=7 next=10 add=8:<minTs>:<maxTs> delete=3`. A flush's new file and its WAL log number, or a
  compaction's output and its deleted inputs, commit in one edit. Queries skip files by the time
  ranges the manifest records. `CURRENT` names the live manifest and is switched by an atomic
  rename. After a failed edit, the manifest refuses every later one until the store is reopened,
  RocksDB's background-error mode.
- **Recovery.** Replay the manifest (a torn last edit is dropped), move the counter past every
  numbered file on disk, write a new manifest holding a snapshot, switch `CURRENT`, then delete
  every file the manifest does not account for: unlisted sealed files, WAL segments below the log
  number, old manifests. Replay the remaining WAL segments into the buffer. A directory holding
  sealed files but no `CURRENT` is refused, not taken for a new store.
- **Durability order.** A sealed file is fsynced before its edit, and the directory is fsynced
  after a WAL segment is created (before any append to it is acknowledged), after a sealed file
  is written, and around the `CURRENT` switch.
- **Compaction.** Size-tiered: runs of at least four time-adjacent files under 1 MiB merge into
  one, up to 4 MiB, never across a bigger file (the merged range would overlap it).
- **TTL.** Files whose newest event is older than the retention are deleted whole, through a
  manifest edit.
- **Write stall.** At 1,000,000 buffered events, `/v1/logs` answers `503` with `Retry-After`,
  which OTLP clients retry, instead of letting the heap fill.
- **Concurrency.** A read-write lock over the live set: queries hold the read lock, a commit and
  its deletes the write lock. Flushes are serialized, and compaction and expiry share one
  scheduled thread.

## Consequences

### Positive

- Every acknowledged event survives `kill -9` and power loss exactly once.
- Measured on a 10-core laptop, client and server on the same machine, 8 writers × 100,000
  events/s: about 800,000 durable events/s with no event dropped, and 400,000/s with 16 concurrent
  readers. With 16 readers querying 10 s to 2 min windows, about 3,600 queries/s (p50 2 ms).
- Storage is 15–22 bytes per sealed event, against 115–245 bytes in the WAL as logfmt.
- Each mechanism maps to a RocksDB concept readers can look up, which is the demo's point.

### Negative

- The buffer is not queryable: an event is invisible for up to 10 seconds, until its seal.
- Every query opens and maps the files it reads again, where RocksDB's table cache keeps SSTs
  open. A cache of shared readers (`VortexReader.openShared`,
  [#814](https://github.com/dfa1/vortex-java/issues/814)) was tried and measured no faster: a
  query's time goes to per-row decoding and filtering, not to opening files, so the demo keeps
  the simpler path.
- Seals run one at a time. Past what they can drain (about a 1,200,000/s target here),
  throughput swings between bursts and the client's retry backoff.
- The manifest rolls over to a fresh snapshot only at recovery, not past a size limit as
  RocksDB's `max_manifest_file_size` does.
- Attributes are one logfmt string column, searchable only by scanning; there is no index on
  `trace_id`.

### Risks to manage

- Compaction and expiry are safe only because they run on the same thread; running them
  concurrently would let expired rows return inside a merged file.
- Single node: the directory is the database. Remote storage would go through
  `VortexHttpReader` and an object store's conditional writes, not this design.

## Alternatives considered

- **Directory listing as the live set, metadata in file names.** Simpler, and the first two
  versions above. Rejected: it cannot commit a change to several files atomically.
- **RocksDB itself (via JNI), with Vortex only as an export format.** Rejected: the demo exists
  to show Vortex files as the storage, and the project avoids JNI.
- **A queryable memtable** (immutable memtable plus a skip list). Deferred: the demo's queries
  look at minutes to hours of history, where 10 seconds of lag does not matter.
- **A binary WAL** (protobuf or length-prefixed records). Deferred: escaped logfmt round-trips
  every event and keeps the WAL readable with `cat`.

## References

- RocksDB wiki: MANIFEST, Write Ahead Log, Compaction, Universal Compaction
- [`demo/README.md`](../../README.md), "Telemetry service demo"
- [`LogStore.java`](../src/main/java/io/github/dfa1/vortex/demo/telemetry/LogStore.java),
  [`Manifest.java`](../src/main/java/io/github/dfa1/vortex/demo/telemetry/Manifest.java)

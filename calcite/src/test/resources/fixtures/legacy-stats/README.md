# Legacy `vortex.stats` fixtures

Files in the legacy zone-map shape vortex-java up to 0.22 wrote for an edition before
`core2026.08.0`: one zone per `writeChunk` batch, with a per-zone sum, which the zone-sum aggregate
push-down reads. Today's writer, as Rust 0.96, writes no zone sum, so these keep that path tested for
the older files.

Each is written by the lambda passed to `LegacyFiles.file` where it is used. To regenerate them,
copy `calcite/src/test` into a worktree of `ed7715ff0` (vortex-java 0.22's writer) and run the tests
that use them with `VORTEX_LEGACY_FIXTURES=<dir>` set; the files land in `<dir>`.

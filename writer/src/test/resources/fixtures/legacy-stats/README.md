# Legacy `vortex.stats` fixtures

Files in the legacy zone-map shape that vortex-java up to 0.22 (and Rust before 0.96) wrote for an
edition before `core2026.08.0`: one zone per `writeChunk` batch, its length the shared batch length
(0 when batches differ), with a per-zone sum. The writer now writes Rust 0.96's legacy table instead
(8192-row zones, no sum), so these keep the reader's support for the older files tested.

Written with the vortex-java writer at `ed7715ff0`, `WriteOptions.defaults().withEdition(Editions.CORE_2025_10_0)`:

| File | Batches |
|------|---------|
| `i64-three-batches.vortex` | `id` I64: 1..50, 51..100, 101..150 |
| `i64-near-max.vortex` | `id` I64: MAX-2, MAX-1, MAX |
| `i64-sum-overflow.vortex` | `id` I64: 1..50, then MAX, MAX (that zone's sum overflows) |
| `u64-two-batches.vortex` | `id` U64: 10..20, then 2^63+10 .. 2^63+20 |
| `f64-one-batch.vortex` | `v` F64: 1.5, 2.5, 3.0 |
| `f64-nan.vortex` | `v` F64: 1, NaN, 2, NaN, 3, then NaN, NaN |
| `f32-two-fills.vortex` | `v` F32: 2^18 × 1.0, then 2^18 × 2.0 |
| `nullable-i64-null-patterns.vortex` | `v` I64?: [1,2,3], [4,null], [null×4]; cascading 0, no global dict |
| `dict-four-symbols-{global-dict,no-dict}.vortex` | `s` UTF8 + `n` I64: four batches of 1000 rows, `s` = "sym0".."sym3", `n` = 0..3999 |
| `dict-null-batch-{global-dict,no-dict}.vortex` | as above, `s` nullable and its third batch all null |

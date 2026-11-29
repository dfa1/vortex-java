//! Writes `elias_fano.vortex`: four sorted, non-nullable unsigned columns, each compressed by Rust
//! 0.95's own `EliasFanoScheme` alone, so every one is `fastlanes.for` over `vortex.elias_fano`,
//! whose upper child (the bucket counts) is `vortex.unary` and whose lower child is bit-packed. No
//! edition admits Elias-Fano, so the file is written with editions disabled, as Rust documents for
//! experimental output.
//!
//! Row `i` of `ROWS`: `u64_squares = 1_000_000 + i^2`, `u32_pairs = (i / 2) * 5 + 3` (each value
//! twice), `u16_gaps = i^2 / 400` (a run of zeros, then empty buckets), `u8_dense = i * 250 / ROWS`
//! (about twenty rows per value). Usage: `cargo run --release -- <out>`.

use std::sync::Arc;

use vortex::VortexSessionDefault;
use vortex::array::ArrayRef;
use vortex::array::IntoArray;
use vortex::array::VortexSessionExecute;
use vortex::array::arrays::PrimitiveArray;
use vortex::array::arrays::StructArray;
use vortex::array::validity::Validity;
use vortex::compressor::BtrBlocksCompressorBuilder;
use vortex::file::WriteOptionsSessionExt;
use vortex::layout::layouts::flat::writer::FlatLayoutStrategy;
use vortex::session::VortexSession;
use vortex_btrblocks::schemes::integer::EliasFanoScheme;

const ROWS: u64 = 5_000;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let out = std::env::args().nth(1).ok_or("usage: elias-fano-fixture <out.vortex>")?;
    let session = VortexSession::default();
    let mut ctx = session.create_execution_ctx();
    let compressor = BtrBlocksCompressorBuilder::empty().with_new_scheme(&EliasFanoScheme).build();

    let columns: Vec<ArrayRef> = vec![
        PrimitiveArray::from_iter((0..ROWS).map(|i| 1_000_000 + i * i)).into_array(),
        PrimitiveArray::from_iter((0..ROWS).map(|i| ((i / 2) * 5 + 3) as u32)).into_array(),
        PrimitiveArray::from_iter((0..ROWS).map(|i| (i * i / 400) as u16)).into_array(),
        PrimitiveArray::from_iter((0..ROWS).map(|i| (i * 250 / ROWS) as u8)).into_array(),
    ];
    let mut compressed = Vec::with_capacity(columns.len());
    for column in &columns {
        let encoded = compressor.compress(column, &mut ctx)?;
        // Only EliasFanoScheme wraps a column in FoR, so this proves the scheme took it. In memory
        // it is `fastlanes.for.v2`; its single global reference serializes as `fastlanes.for`.
        assert!(encoded.encoding_id().to_string().starts_with("fastlanes.for"));
        compressed.push(encoded);
    }

    let table = StructArray::try_new(
        ["u64_squares", "u32_pairs", "u16_gaps", "u8_dense"].into(),
        compressed,
        ROWS as usize,
        Validity::NonNullable,
    )?;

    let mut file = tokio::fs::File::create(&out).await?;
    session
        .write_options()
        .disable_editions()
        .with_strategy(Arc::new(FlatLayoutStrategy::default()))
        .write(&mut file, table.into_array().to_array_stream())
        .await?;
    Ok(())
}

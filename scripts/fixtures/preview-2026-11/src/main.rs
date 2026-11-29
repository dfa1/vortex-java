//! Writes `preview_2026_11.vortex`: three columns in the encodings Rust 0.95's `preview2026.11.0`
//! adds, built with Rust's own encoders and written as they are (a flat layout, no compressor),
//! under that edition (edition enforcement stays on).
//!
//! - `narrow`: nullable i64, values 0..=200, every 7th row null: `vortex.widen` over an i16
//!   child (`WidenArray::encode`).
//! - `wide`: nullable decimal(38, 2), every 5th row null, values past i64: one 64-bit lower part,
//!   `vortex.decimal_byte_parts.v2` (`DecimalByteParts::encode`).
//! - `huge`: decimal(76, 0), values past i128: three lower parts, `vortex.decimal_byte_parts.v2`.
//! - `widened`: nullable decimal(38, 2), every 3rd row null: `vortex.widen` over a decimal(18, 2)
//!   `vortex.decimal_byte_parts` child (a widen over a plain `vortex.decimal` is written as that
//!   decimal, so the child is byte parts).
//!
//! Row `i`: `narrow = i % 201`, `wide = ((i - 500) * 10^20 + i * 7) / 100`,
//! `huge = (i - 500) * 2^200 + i`, `widened = (i * 1_000_003 - 7_000) / 100`. Usage: `cargo run --release -- <out>`.

use std::sync::Arc;

use vortex::VortexSessionDefault;
use vortex::array::IntoArray;
use vortex::array::VortexSessionExecute;
use vortex::array::arrays::DecimalArray;
use vortex::array::arrays::PrimitiveArray;
use vortex::array::arrays::StructArray;
use vortex::array::arrays::WidenArray;
use vortex::array::validity::Validity;
use vortex::buffer::Buffer;
use vortex::dtype::DType;
use vortex::dtype::DecimalDType;
use vortex::dtype::Nullability;
use vortex::dtype::i256;
use vortex::editions::EditionSessionExt;
use vortex::editions::PREVIEW_2026_11_0;
use vortex::encodings::decimal_byte_parts::DecimalByteParts;
use vortex::file::WriteOptionsSessionExt;
use vortex::layout::layouts::flat::writer::FlatLayoutStrategy;
use vortex::session::VortexSession;

const ROWS: usize = 1_000;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let out = std::env::args().nth(1).ok_or("usage: preview-2026-11-fixture <out.vortex>")?;
    let session = VortexSession::default();
    session.enable_edition(PREVIEW_2026_11_0)?;
    let mut ctx = session.create_execution_ctx();

    let narrow = PrimitiveArray::from_option_iter((0..ROWS).map(|i| (i % 7 != 0).then_some((i % 201) as i64)));
    let narrow = WidenArray::encode(narrow, &mut ctx)?;

    let wide_values: Vec<i128> = (0..ROWS).map(|i| (i as i128 - 500) * 10i128.pow(20) + i as i128 * 7).collect();
    let wide_valid: Vec<bool> = (0..ROWS).map(|i| i % 5 != 0).collect();
    let wide = DecimalArray::new(Buffer::from(wide_values), DecimalDType::new(38, 2),
        Validity::from_iter(wide_valid), &mut ctx);
    let wide = DecimalByteParts::encode(&wide, &mut ctx)?;

    let huge_values: Vec<i256> = (0..ROWS)
        .map(|i| i256::from_parts(i as u128, 0) + i256::from_parts(0, (i as i128 - 500) << 72))
        .collect();
    let huge = DecimalArray::new(Buffer::from(huge_values), DecimalDType::new(76, 0), Validity::NonNullable, &mut ctx);
    let huge = DecimalByteParts::encode(&huge, &mut ctx)?;

    let widened_values: Vec<i64> = (0..ROWS).map(|i| i as i64 * 1_000_003 - 7_000).collect();
    let widened_valid: Vec<bool> = (0..ROWS).map(|i| i % 3 != 0).collect();
    let widened = DecimalArray::new(Buffer::from(widened_values), DecimalDType::new(18, 2),
        Validity::from_iter(widened_valid), &mut ctx);
    let widened = DecimalByteParts::encode(&widened, &mut ctx)?;
    let widened = WidenArray::try_new(widened.into_array(),
        DType::Decimal(DecimalDType::new(38, 2), Nullability::Nullable))?;

    let table = StructArray::try_new(
        ["narrow", "wide", "huge", "widened"].into(),
        vec![narrow, wide.into_array(), huge.into_array(), widened.into_array()],
        ROWS,
        Validity::NonNullable,
    )?;

    let mut file = tokio::fs::File::create(&out).await?;
    session
        .write_options()
        .with_strategy(Arc::new(FlatLayoutStrategy::default()))
        .write(&mut file, table.into_array().to_array_stream())
        .await?;
    Ok(())
}

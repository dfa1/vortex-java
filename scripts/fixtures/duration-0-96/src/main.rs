//! Writes `duration_0_96.vortex`: an `id` column and one nullable `vortex.duration` column per time
//! unit, under Rust 0.96's `unstable2026.10.0` edition (the only one admitting the dtype; edition
//! enforcement stays on), through the session's default write strategy, so the file is chunked,
//! zoned and compressed as Rust writes it.
//!
//! Row `i` of 20,000: `id = i`; every duration column holds the same count `c(i)` of its own unit:
//! null when `i % 9 == 0`, `i64::MIN` at row 1, `i64::MAX` at row 2, else `i * 7_919 - 50_000_000`.
//! Columns: `d_seconds`, `d_milliseconds`, `d_microseconds`, `d_nanoseconds`.
//! Usage: `cargo run --release -- <out>`.

use vortex::VortexSessionDefault;
use vortex::array::IntoArray;
use vortex::array::arrays::ExtensionArray;
use vortex::array::arrays::PrimitiveArray;
use vortex::array::arrays::StructArray;
use vortex::array::dtype::Nullability;
use vortex::array::extension::datetime::Duration;
use vortex::array::extension::datetime::TimeUnit;
use vortex::array::validity::Validity;
use vortex::editions::EditionSessionExt;
use vortex::editions::UNSTABLE;
use vortex::file::WriteOptionsSessionExt;
use vortex::session::VortexSession;

const ROWS: i64 = 20_000;

fn count(i: i64) -> Option<i64> {
    match i {
        _ if i % 9 == 0 => None,
        1 => Some(i64::MIN),
        2 => Some(i64::MAX),
        _ => Some(i * 7_919 - 50_000_000),
    }
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let out = std::env::args().nth(1).ok_or("usage: duration-0-96-fixture <out.vortex>")?;
    let session = VortexSession::default();
    session.enable_edition(UNSTABLE)?;

    let mut names = vec!["id"];
    let mut columns = vec![PrimitiveArray::from_iter(0..ROWS).into_array()];
    for (name, unit) in [
        ("d_seconds", TimeUnit::Seconds),
        ("d_milliseconds", TimeUnit::Milliseconds),
        ("d_microseconds", TimeUnit::Microseconds),
        ("d_nanoseconds", TimeUnit::Nanoseconds),
    ] {
        let storage = PrimitiveArray::from_option_iter((0..ROWS).map(count));
        let dtype = Duration::new(unit, Nullability::Nullable).erased();
        names.push(name);
        columns.push(ExtensionArray::try_new(dtype, storage.into_array())?.into_array());
    }
    let table = StructArray::try_new(names.into(), columns, ROWS as usize, Validity::NonNullable)?;

    let mut file = tokio::fs::File::create(&out).await?;
    session
        .write_options()
        .write(&mut file, table.into_array().to_array_stream())
        .await?;
    Ok(())
}

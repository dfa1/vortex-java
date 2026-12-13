"""Writes `dict_nullable_pool_0_86.vortex`: dictionary columns whose values pool holds a null (#901).

Rust before 0.96 kept a null row of a dictionary as a null entry of the values pool, so a row is
null wherever a code selects that entry, on top of the codes' own nulls. Rust 0.96 moved the nulls
onto the codes, and neither vortex-jni 0.97 nor vortex-java writes such a pool any more, but files
written before then (the Raincloud corpus among them) are full of them. vortex-data 0.86.1 writes
the low-cardinality columns as a `vortex.dict` layout and the 3000-value string column with a
`vortex.dict` encoding inside its pool, both with the null pool entry.

Row `i` of 20,000, from `random.seed(901)`:
- `i32`, `i64`: null one row in 7, else one of 5 values (`i64` is `i32 * 1_000_003`);
- `s50`, `s3000`: null 15% / 30% of rows, else `value-NNNNN-suffix` out of 50 / 3000 values.

Usage, with Python and pip:
    python -m venv /tmp/vx-0-86 && /tmp/vx-0-86/bin/pip install vortex-data==0.86.1 pyarrow
    /tmp/vx-0-86/bin/python write.py integration/src/test/resources/fixtures/dict_nullable_pool_0_86.vortex
"""
import random
import sys

import pyarrow as pa
import vortex as vx

ROWS = 20_000


def main(out):
    assert vx.__version__ == "0.86.1", vx.__version__
    random.seed(901)
    ints = [None if random.random() < 1 / 7 else random.choice([-3000, -1000, 0, 2000, 4000])
            for _ in range(ROWS)]

    def strings(cardinality, null_rate):
        return pa.array([None if random.random() < null_rate else f"value-{random.randrange(cardinality):05d}-suffix"
                         for _ in range(ROWS)], pa.utf8())

    table = pa.table({
        "i32": pa.array(ints, pa.int32()),
        "i64": pa.array([None if v is None else v * 1_000_003 for v in ints], pa.int64()),
        "s50": strings(50, 0.15),
        "s3000": strings(3000, 0.30),
    })
    vx.io.write(table, out)


if __name__ == "__main__":
    main(sys.argv[1])

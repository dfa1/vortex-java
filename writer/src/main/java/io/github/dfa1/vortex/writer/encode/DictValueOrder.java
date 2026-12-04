package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.PType;

import java.util.Arrays;

/// The order Rust's integer and float dictionary schemes give a dictionary's values: by
/// descending count, a tie broken by ascending value in `NativePType::total_compare` order
/// (Rust 0.96, `vortex-compressor` `builtins/dict/mod.rs`, vortex-data/vortex#11900 and #12044).
/// The most frequent values take the smallest codes, which narrows the codes' bit widths.
final class DictValueOrder {

    private DictValueOrder() {
    }

    /// For each first-seen code, its code in Rust's order.
    ///
    /// @param ptype    the column's primitive type
    /// @param raw      each distinct value's raw bits, by first-seen code (sign-extended for
    ///                 integers narrower than 64 bits, a float's bits zero-extended)
    /// @param dictSize the number of distinct values
    /// @param codes    each row's first-seen code, its length the array's, nulls included
    /// @param validity which rows are valid, or `null` when all are; only valid rows count
    /// @return `rank[firstSeenCode]` = Rust's code
    static int[] ranks(PType ptype, long[] raw, int dictSize, int[] codes, boolean[] validity) {
        long[] counts = new long[dictSize];
        for (int i = 0; i < codes.length; i++) {
            if (validity == null || validity[i]) {
                counts[codes[i]]++;
            }
        }
        long[] keys = new long[dictSize];
        for (int c = 0; c < dictSize; c++) {
            keys[c] = totalOrderKey(ptype, raw[c]);
        }
        Integer[] order = new Integer[dictSize];
        for (int c = 0; c < dictSize; c++) {
            order[c] = c;
        }
        Arrays.sort(order, (a, b) -> {
            int byCount = Long.compare(counts[b], counts[a]);
            return byCount != 0 ? byCount : Long.compare(keys[a], keys[b]);
        });
        int[] rank = new int[dictSize];
        for (int r = 0; r < dictSize; r++) {
            rank[order[r]] = r;
        }
        return rank;
    }

    /// A key whose signed order is Rust's `total_compare`: numeric for integers (an unsigned
    /// value's bits shifted by the sign bit), IEEE 754 `totalOrder` for floats (`f64::total_cmp`
    /// flips the magnitude bits of a negative value).
    private static long totalOrderKey(PType ptype, long raw) {
        return switch (ptype) {
            case U8, U16, U32 -> raw & ((1L << ptype.bits()) - 1);
            case U64 -> raw ^ Long.MIN_VALUE;
            case F16 -> {
                int bits = (short) raw;
                yield bits ^ ((bits >> 15) & 0x7FFF);
            }
            case F32 -> {
                int bits = (int) raw;
                yield bits ^ ((bits >> 31) >>> 1);
            }
            case F64 -> raw ^ ((raw >> 63) >>> 1);
            default -> raw;
        };
    }
}

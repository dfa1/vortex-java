package io.github.dfa1.vortex.reader;

import io.github.dfa1.vortex.reader.array.Mask;

import java.util.Arrays;
import java.util.Optional;

/// The rows a scan includes or excludes by position in the file, as Rust's `Selection::IncludeByIndex`
/// and `Selection::ExcludeByIndex` (`ScanBuilder::with_selection`).
///
/// The selection applies inside the [ScanRowRange], before the filter, then the [ScanLimit]. An
/// include selection also narrows the scan to `[first, last + 1)`, so chunks outside its span are not
/// decoded, and a chunk it selects no row of is skipped. Rows past the file's last row select nothing.
/// The rows must be strictly ascending, as Rust's `StrictSortedBuffer` requires.
public final class ScanSelection {

    private final long[] rows;
    private final boolean include;

    private ScanSelection(long[] rows, boolean include) {
        for (int i = 0; i < rows.length; i++) {
            if (rows[i] < 0) {
                throw new IllegalArgumentException("scan selection row must not be negative: " + rows[i]);
            }
            if (i > 0 && rows[i] <= rows[i - 1]) {
                throw new IllegalArgumentException("scan selection rows must be strictly ascending: "
                        + rows[i - 1] + " then " + rows[i] + " at index " + i);
            }
        }
        this.rows = rows;
        this.include = include;
    }

    /// Reads only `rows`.
    ///
    /// @param rows the rows to read, by position in the file, strictly ascending; copied
    /// @return the selection
    /// @throws IllegalArgumentException if a row is negative or the rows are not strictly ascending
    public static ScanSelection include(long... rows) {
        return new ScanSelection(rows.clone(), true);
    }

    /// Reads every row but `rows`.
    ///
    /// @param rows the rows to skip, by position in the file, strictly ascending; copied
    /// @return the selection
    /// @throws IllegalArgumentException if a row is negative or the rows are not strictly ascending
    public static ScanSelection exclude(long... rows) {
        return new ScanSelection(rows.clone(), false);
    }

    /// The selection's rows.
    ///
    /// @return a copy of the rows, strictly ascending
    public long[] rows() {
        return rows.clone();
    }

    /// Whether the rows are the ones read rather than the ones skipped.
    ///
    /// @return `true` for [#include(long...)], `false` for [#exclude(long...)]
    public boolean isInclude() {
        return include;
    }

    /// The rows an include selection can read, `[first, last + 1)`, as Rust's `split_ranges` narrows
    /// the scan to; empty for an exclude or empty selection, which narrows nothing.
    Optional<ScanRowRange> span() {
        if (!include || rows.length == 0) {
            return Optional.empty();
        }
        // a last row of Long.MAX_VALUE is past any file: saturate rather than overflow to negative
        long last = rows[rows.length - 1];
        return Optional.of(ScanRowRange.of(rows[0], last == Long.MAX_VALUE ? last : last + 1));
    }

    /// Whether the selection lists any row of `[start, end)`.
    boolean lists(long start, long end) {
        return lowerBound(start) != lowerBound(end);
    }

    /// The selected rows of the window `[start, start + length)`, as Rust's `Selection::row_mask`.
    Mask mask(long start, int length) {
        int from = lowerBound(start);
        int to = lowerBound(start + length);
        // no row or every row of the window listed: no bitmap to build
        if (from == to || to - from == length) {
            if (include == (from == to)) {
                return new Mask.AllFalse(length);
            }
            return new Mask.AllTrue(length);
        }
        long[] words = new long[(length + 63) >>> 6];
        for (int k = from; k < to; k++) {
            int row = (int) (rows[k] - start);
            words[row >>> 6] |= 1L << row;
        }
        if (!include) {
            // fromBitmap clears the bits past the last row the inversion sets
            for (int w = 0; w < words.length; w++) {
                words[w] = ~words[w];
            }
        }
        return Mask.fromBitmap(words, length);
    }

    /// The index of the first row at or after `row`.
    private int lowerBound(long row) {
        int i = Arrays.binarySearch(rows, row);
        if (i < 0) {
            return -i - 1;
        }
        return i;
    }
}

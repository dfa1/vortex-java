package io.github.dfa1.vortex.reader;

/// The contiguous rows `[begin, end)` a scan reads, by position in the file, as Rust's
/// `ScanBuilder::with_row_range`.
///
/// The range is applied first, then the filter inside it, then the [ScanLimit] to what the filter
/// keeps. Chunks wholly outside the range are not decoded, and a chunk the range cuts is sliced.
/// As a Rust `Range`, one with `end <= begin` is empty, and the part past the file's last row
/// reads nothing.
///
/// @param begin the first row read, zero or more
/// @param end   the row after the last one read, zero or more
public record ScanRowRange(long begin, long end) {

    /// Validates the bounds.
    ///
    /// @throws IllegalArgumentException if either bound is negative
    public ScanRowRange {
        if (begin < 0 || end < 0) {
            throw new IllegalArgumentException("scan row range must not be negative: [" + begin + ", " + end + ")");
        }
    }

    /// The rows `[begin, end)`.
    ///
    /// @param begin the first row read, zero or more
    /// @param end   the row after the last one read, zero or more
    /// @return the range
    /// @throws IllegalArgumentException if either bound is negative
    public static ScanRowRange of(long begin, long end) {
        return new ScanRowRange(begin, end);
    }
}

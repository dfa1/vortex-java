package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.DecimalArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import org.apache.arrow.vector.BaseFixedWidthVector;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;

/// Exports a decimal column as Arrow `Decimal128` or `Decimal256`: each row's unscaled value as a
/// 16- or 32-byte little-endian two's-complement integer.
///
/// Vortex stores a decimal's unscaled values in whatever integer width holds them (1 to 32 bytes),
/// so they are sign-extended to the Arrow width. As in Rust's `narrow_values`, a valid value that
/// does not fit the Arrow width is an error, and a null row is written as zero.
final class DecimalExporter {

    // a precision of 18 digits or fewer always fits a long
    private static final int MAX_LONG_PRECISION = 18;

    private DecimalExporter() {
    }

    static void export(BaseFixedWidthVector vector, MaskedArray.Unwrapped parts, int n, SegmentAllocator scratch) {
        if (!(parts.inner() instanceof DecimalArray src)) {
            throw new VortexException("cannot export " + parts.inner().getClass().getSimpleName() + " as an Arrow decimal");
        }
        int width = vector.getTypeWidth();
        vector.allocateNew(n);
        BoolArray validity = parts.validity();
        if (n > 0) {
            MemorySegment data = ColumnExporter.segment(vector.getDataBuffer(), (long) n * width);
            data.fill((byte) 0); // null rows stay zero
            if (((DType.Decimal) src.dtype()).precision() <= MAX_LONG_PRECISION) {
                writeLongs(src, validity, n, data, width);
            } else {
                writeBigIntegers(src, validity, n, data, width);
            }
        }
        ColumnExporter.validity(validity, vector.getValidityBuffer(), n, scratch);
        vector.setValueCount(n);
    }

    private static void writeLongs(DecimalArray src, BoolArray validity, int n, MemorySegment data, int width) {
        for (int i = 0; i < n; i++) {
            if (validity != null && !validity.getBoolean(i)) {
                continue;
            }
            long value = src.getUnscaledLong(i);
            long at = (long) i * width;
            data.set(VortexFormat.LE_LONG, at, value);
            if (value < 0) {
                data.asSlice(at + Long.BYTES, width - Long.BYTES).fill((byte) 0xFF);
            }
        }
    }

    private static void writeBigIntegers(DecimalArray src, BoolArray validity, int n, MemorySegment data, int width) {
        for (int i = 0; i < n; i++) {
            if (validity != null && !validity.getBoolean(i)) {
                continue;
            }
            BigInteger value = src.getDecimal(i).unscaledValue();
            byte[] bigEndian = value.toByteArray();
            if (bigEndian.length > width) {
                throw new VortexException("decimal value " + value + " at row " + i + " does not fit an Arrow "
                        + width * 8 + "-bit decimal");
            }
            long at = (long) i * width;
            for (int b = 0; b < bigEndian.length; b++) {
                data.set(ValueLayout.JAVA_BYTE, at + b, bigEndian[bigEndian.length - 1 - b]);
            }
            if (value.signum() < 0) {
                data.asSlice(at + bigEndian.length, width - bigEndian.length).fill((byte) 0xFF);
            }
        }
    }
}

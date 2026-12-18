package io.github.dfa1.vortex.reader.array;

import java.lang.foreign.ValueLayout;

import java.lang.foreign.SegmentAllocator;

import java.lang.foreign.MemorySegment;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;

import java.util.Objects;
import java.util.function.LongBinaryOperator;

/// Metadata-only [ByteArray] for `vortex.constant` columns.
///
/// Holds a single I8 / U8 value broadcast across `length` logical rows. No
/// buffer is allocated — `getByte(i)` / `getInt(i)` return the stored value
/// for any valid index, applying zero-extend widening for U8 columns just
/// like the buffer-backed `MaterializedByteArray`.
///
/// @param dtype  logical primitive type (I8 / U8)
/// @param length total logical row count
/// @param value  broadcast value (raw signed byte bits)
public record LazyConstantByteArray(DType dtype, long length, byte value) implements ByteArray {

    @Override
    public byte getByte(long i) {
        Objects.checkIndex(i, length);
        return value;
    }

    @Override
    public int getInt(long i) {
        Objects.checkIndex(i, length);
        boolean unsigned = dtype instanceof DType.Primitive p && p.ptype() == PType.U8;
        return unsigned ? Byte.toUnsignedInt(value) : (int) value;
    }

    @Override
    public long fold(long identity, LongBinaryOperator op) {
        boolean unsigned = dtype instanceof DType.Primitive p && p.ptype() == PType.U8;
        long widened = unsigned ? Byte.toUnsignedLong(value) : (long) value;
        long n = length;
        long acc = identity;
        for (long i = 0; i < n; i++) {
            acc = op.applyAsLong(acc, widened);
        }
        return acc;
    }

    // a direct loop: the interface default walks forEachByte with a callback per row (#921)
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        long n = length;
        MemorySegment dst = arena.allocate(n);
        for (long i = 0; i < n; i++) {
            dst.set(ValueLayout.JAVA_BYTE, i, getByte(i));
        }
        return dst;
    }
}

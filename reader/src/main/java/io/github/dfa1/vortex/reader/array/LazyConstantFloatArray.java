package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.io.VortexFormat;

import java.lang.foreign.SegmentAllocator;

import java.lang.foreign.MemorySegment;

import io.github.dfa1.vortex.core.model.DType;

import java.util.Objects;
import java.util.function.DoubleBinaryOperator;

/// Metadata-only [FloatArray] for `vortex.constant` columns.
///
/// Holds a single F32 value broadcast across `length` logical rows. No buffer
/// is allocated — `getFloat(i)` returns the stored value for any valid index.
///
/// @param dtype  logical primitive type (F32)
/// @param length total logical row count
/// @param value  broadcast value
public record LazyConstantFloatArray(DType dtype, long length, float value) implements FloatArray {

    @Override
    public float getFloat(long i) {
        Objects.checkIndex(i, length);
        return value;
    }

    @Override
    public double fold(double identity, DoubleBinaryOperator op) {
        long n = length;
        float v = value;
        double acc = identity;
        for (long i = 0; i < n; i++) {
            acc = op.applyAsDouble(acc, v);
        }
        return acc;
    }

    // a direct loop: the interface default walks forEachFloat with a callback per row (#921)
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        long n = length;
        MemorySegment dst = arena.allocate(n * 4L, 4);
        for (long i = 0; i < n; i++) {
            dst.setAtIndex(VortexFormat.LE_FLOAT, i, getFloat(i));
        }
        return dst;
    }
}

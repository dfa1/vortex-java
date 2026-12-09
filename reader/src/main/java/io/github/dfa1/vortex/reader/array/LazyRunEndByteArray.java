package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.util.function.LongBinaryOperator;

/// Lazy RunEnd-encoded [ByteArray]. See [LazyRunEndLongArray] for semantics.
///
/// @param dtype   logical element type
/// @param length  total logical row count
/// @param values  values per run
/// @param runEnds cumulative run-end positions (absolute, before `offset`)
/// @param offset  starting absolute position
public record LazyRunEndByteArray(DType dtype, long length, ByteArray values, Array runEnds, long offset)
        implements ByteArray {

    @Override
    public byte getByte(long i) {
        int k = RunEndArrays.findRun(runEnds, values.length(), i + offset);
        return values.getByte(k);
    }

    @Override
    public int getInt(long i) {
        return RunEndArrays.runInt(runEnds, values.length(), i + offset, values::getInt);
    }

    /// Emits each run's value `count` times instead of binary-searching per element. See
    /// [LazyRunEndShortArray#forEachShort] — same gap, same fix.
    ///
    /// @param c consumer that receives each byte element
    @Override
    public void forEachByte(ByteConsumer c) {
        RunEndArrays.walkRuns(runEnds, values.length(), offset, offset + length, (run, count) -> {
            byte v = values.getByte(run);
            for (long r = 0; r < count; r++) {
                c.accept(v);
            }
        });
    }

    /// Fills each run's rows of the output in one loop over a local index, instead of the
    /// interface default's per-row consumer bumping a shared counter: measured on TPC-DS
    /// `store_sales`, where run-end columns were a fifth of a full scan.
    ///
    /// @param arena allocator for the output segment
    /// @return the materialized values
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        MemorySegment dst = arena.allocate(length);
        long[] at = {0};
        RunEndArrays.walkRuns(runEnds, values.length(), offset, offset + length, (run, count) -> {
            byte v = values.getByte(run);
            long from = at[0];
            for (long r = 0; r < count; r++) {
                dst.set(ValueLayout.JAVA_BYTE, from + r, v);
            }
            at[0] = from + count;
        });
        return dst;
    }

    @Override
    public long fold(long identity, LongBinaryOperator op) {
        return RunEndArrays.foldInt(runEnds, values.length(), offset, length, values::getInt, identity, op);
    }
}

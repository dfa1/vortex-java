package io.github.dfa1.vortex.reader.array;

import java.lang.foreign.SegmentAllocator;

import java.lang.foreign.MemorySegment;

import io.github.dfa1.vortex.core.model.DType;

/// Lazy RunEnd-encoded [BoolArray]. `getBoolean(i) = values.getBoolean(findRun(i + offset))`.
/// `forEachBoolean` walks runs (one binary search at start, then per-run loops)
/// so sequential reads are O(numRuns) work plus length emissions.
///
/// @param dtype   logical Bool type
/// @param length  total logical row count
/// @param values  boolean values per run; length = `numRuns`
/// @param runEnds cumulative run-end positions (absolute, before `offset`);
///                length = `numRuns`; typed as [Array] because ends ptype varies
/// @param offset  starting absolute position; logical row `i` maps to absolute `i + offset`
public record LazyRunEndBoolArray(DType dtype, long length, BoolArray values, Array runEnds, long offset)
        implements BoolArray {

    @Override
    public boolean getBoolean(long i) {
        int k = RunEndArrays.findRun(runEnds, values.length(), i + offset);
        return values.getBoolean(k);
    }

    @Override
    public void forEachBoolean(BooleanConsumer c) {
        long numRuns = values.length();
        RunEndArrays.walkRuns(runEnds, numRuns, offset, offset + length, (run, count) -> {
            boolean v = values.getBoolean(run);
            for (long r = 0; r < count; r++) {
                c.accept(v);
            }
        });
    }

    // a byte fill per run of trues: the interface default walks a callback per row (#921)
    @Override
    public MemorySegment materialize(SegmentAllocator arena) {
        MemorySegment dst = arena.allocate((length + 7) / 8).fill((byte) 0);
        long[] at = {0};
        RunEndArrays.walkRuns(runEnds, values.length(), offset, offset + length, (run, count) -> {
            if (values.getBoolean(run)) {
                BitRanges.set(dst, at[0], count);
            }
            at[0] += count;
        });
        return dst;
    }
}

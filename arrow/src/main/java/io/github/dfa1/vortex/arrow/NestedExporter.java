package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.FixedSizeListArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.ListViewArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BitVectorHelper;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.ValueVector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.types.pojo.Field;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/// Exports list, fixed-size list and struct columns: the column's own buffers (validity, list
/// offsets) are built here, and each child is exported recursively and moved into the vector.
///
/// List offsets come from the file, so they are checked before Arrow, or a native consumer, reads
/// through them: non-decreasing, inside the elements and within Arrow's 32-bit `List` offsets.
final class NestedExporter {

    private static final ValueLayout.OfInt ARROW_INT = ValueLayout.JAVA_INT_UNALIGNED;

    private NestedExporter() {
    }

    static void list(ListVector vector, MaskedArray.Unwrapped parts, int n, BufferAllocator allocator,
                     SegmentAllocator scratch) {
        Array elements;
        long[] offsets = new long[n + 1];
        switch (parts.inner()) {
            case ListArray list -> {
                requireLength("list offsets", list.offsets(), n + 1L);
                for (int i = 0; i <= n; i++) {
                    offsets[i] = integerAt(list.offsets(), i);
                }
                elements = list.elements();
            }
            case ListViewArray view -> {
                // Rust exports a list view as a list once it is zero-copy to one: each row's
                // elements start where the previous row's end
                requireLength("list view offsets", view.offsets(), n);
                requireLength("list view sizes", view.sizes(), n);
                offsets[0] = n == 0 ? 0 : integerAt(view.offsets(), 0);
                for (int i = 0; i < n; i++) {
                    long start = integerAt(view.offsets(), i);
                    if (start != offsets[i]) {
                        throw new IllegalArgumentException("no Arrow export yet for a list view whose rows are"
                                + " not contiguous (row " + i + " starts at " + start + ", not " + offsets[i] + ")");
                    }
                    offsets[i + 1] = start + integerAt(view.sizes(), i);
                }
                elements = view.elements();
            }
            default -> throw new VortexException("cannot export " + parts.inner().getClass().getSimpleName()
                    + " as an Arrow list");
        }
        checkOffsets(offsets, elements.length());
        // ponytail: elements before offsets[0] are exported too; trim them if filtered list columns
        // show up large in a profile
        Array used = Array.limited(elements, offsets[n]);
        Field elementField = vector.getField().getChildren().getFirst();
        List<ArrowBuf> buffers = new ArrayList<>(2);
        try {
            ArrowBuf validity = validity(parts, n, allocator, scratch);
            buffers.add(validity);
            ArrowBuf offsetBuf = allocator.buffer((n + 1L) * Integer.BYTES);
            buffers.add(offsetBuf);
            MemorySegment offsetSeg = ColumnExporter.segment(offsetBuf, (n + 1L) * Integer.BYTES);
            for (int i = 0; i <= n; i++) {
                offsetSeg.setAtIndex(ARROW_INT, i, (int) offsets[i]);
            }
            vector.loadFieldBuffers(new ArrowFieldNode(n, BitVectorHelper.getNullCount(validity, n)), buffers);
        } finally {
            buffers.forEach(ArrowBuf::close);
        }
        moveChild(elementField, used, vector.getDataVector(), allocator, scratch);
    }

    static void fixedSizeList(FixedSizeListVector vector, MaskedArray.Unwrapped parts, int n,
                              BufferAllocator allocator, SegmentAllocator scratch) {
        if (!(parts.inner() instanceof FixedSizeListArray list)) {
            throw new VortexException("cannot export " + parts.inner().getClass().getSimpleName()
                    + " as an Arrow fixed-size list");
        }
        long needed = (long) n * list.fixedSize();
        if (list.elements().length() < needed) {
            throw new VortexException("fixed-size list of " + n + " rows of " + list.fixedSize()
                    + " has only " + list.elements().length() + " elements");
        }
        loadValidity(vector, parts, n, allocator, scratch);
        moveChild(vector.getField().getChildren().getFirst(), Array.limited(list.elements(), needed),
                vector.getDataVector(), allocator, scratch);
    }

    static void struct(StructVector vector, MaskedArray.Unwrapped parts, int n, BufferAllocator allocator,
                       SegmentAllocator scratch) {
        if (!(parts.inner() instanceof StructArray struct)) {
            throw new VortexException("cannot export " + parts.inner().getClass().getSimpleName()
                    + " as an Arrow struct");
        }
        // the struct's own nulls (#825), and an outer mask's when one wraps the struct (a constant
        // or sparse column of structs)
        BoolArray validity = ColumnExporter.and(parts.validity(), struct.validity(), n, scratch);
        loadValidity(vector, new MaskedArray.Unwrapped(struct, validity), n, allocator, scratch);
        List<Field> fields = vector.getField().getChildren();
        for (int i = 0; i < fields.size(); i++) {
            requireLength("struct field " + fields.get(i).getName(), struct.field(i), n);
            moveChild(fields.get(i), Array.limited(struct.field(i), n), vector.getChildByOrdinal(i), allocator,
                    scratch);
        }
        vector.setValueCount(n);
    }

    /// Exports `array` as a fresh vector of `field`'s type and moves its buffers into `target`.
    private static void moveChild(Field field, Array array, ValueVector target, BufferAllocator allocator,
                                  SegmentAllocator scratch) {
        try (FieldVector child = ColumnExporter.export(field, array, allocator, scratch)) {
            child.makeTransferPair(target).transfer();
        }
    }

    private static void loadValidity(FieldVector vector, MaskedArray.Unwrapped parts, int n,
                                     BufferAllocator allocator, SegmentAllocator scratch) {
        try (ArrowBuf validity = validity(parts, n, allocator, scratch)) {
            vector.loadFieldBuffers(new ArrowFieldNode(n, BitVectorHelper.getNullCount(validity, n)),
                    List.of(validity));
        }
    }

    private static ArrowBuf validity(MaskedArray.Unwrapped parts, int n, BufferAllocator allocator,
                                     SegmentAllocator scratch) {
        ArrowBuf validity = allocator.buffer(ColumnExporter.validityBytes(n));
        try {
            ColumnExporter.validity(parts.validity(), validity, n, scratch);
        } catch (RuntimeException e) {
            validity.close();
            throw e;
        }
        return validity;
    }

    private static void requireLength(String what, Array array, long rows) {
        if (array.length() < rows) {
            throw new VortexException(what + " hold " + array.length() + " entries, fewer than the " + rows
                    + " the rows need");
        }
    }

    private static void checkOffsets(long[] offsets, long elements) {
        if (offsets[0] < 0) {
            throw new VortexException("list offset " + offsets[0] + " is negative");
        }
        for (int i = 1; i < offsets.length; i++) {
            if (offsets[i] < offsets[i - 1]) {
                throw new VortexException("list offsets decrease at row " + (i - 1) + ": " + offsets[i - 1]
                        + " then " + offsets[i]);
            }
        }
        long last = offsets[offsets.length - 1];
        if (last > elements) {
            throw new VortexException("list offset " + last + " is past the " + elements + " elements");
        }
        if (last > Integer.MAX_VALUE) {
            throw new VortexException("list offset " + last + " does not fit Arrow's 32-bit List offsets");
        }
    }

    private static long integerAt(Array integers, long i) {
        boolean unsigned = integers.dtype().isUnsigned();
        return switch (integers) {
            case LongArray a -> a.getLong(i);
            case IntArray a when unsigned -> Integer.toUnsignedLong(a.getInt(i));
            case IntArray a -> a.getInt(i);
            case ShortArray a when unsigned -> Short.toUnsignedLong(a.getShort(i));
            case ShortArray a -> a.getShort(i);
            case ByteArray a when unsigned -> Byte.toUnsignedLong(a.getByte(i));
            case ByteArray a -> a.getByte(i);
            default -> throw new VortexException("list offsets of type " + integers.dtype() + " are not integers");
        };
    }
}

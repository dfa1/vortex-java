package io.github.dfa1.vortex.reader.array;

import io.github.dfa1.vortex.core.model.DType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/// Composite arrays whose children line up row for row with them: a masked array's values and
/// validity, a struct's fields, a list view's offsets and sizes, a map's entries, a sparse union's
/// type ids and variants, a variant's storage. Slicing and row selection both rebuild these the
/// same way, applying their operation to each such child, so they share this one recursion.
final class RowAlignedArrays {

    private RowAlignedArrays() {
    }

    /// `array` rebuilt at `length` rows over its row-aligned children mapped through `op`.
    ///
    /// @param array  the array to rebuild
    /// @param length the rows of the result, the rows `op` keeps
    /// @param op     the operation applied to each row-aligned child
    /// @return the rebuilt array, or empty when `array` is not such a composite
    static Optional<Array> map(Array array, long length, UnaryOperator<Array> op) {
        Array result = switch (array) {
            case MaskedArray m -> new MaskedArray(op.apply(m.inner()), validity(m.validity(), op));
            case StructArray s -> {
                List<Array> fields = new ArrayList<>(s.fieldCount());
                for (int i = 0; i < s.fieldCount(); i++) {
                    fields.add(op.apply(s.field(i)));
                }
                yield new StructArray((DType.Struct) s.dtype(), length, fields, validity(s.validity(), op));
            }
            // offsets and sizes address the shared elements absolutely, so the elements stay as they are
            case ListViewArray a -> new ListViewArray((DType.List) a.dtype(), length, a.elements(),
                    op.apply(a.offsets()), op.apply(a.sizes()));
            case MapArray a -> new MapArray((DType.Map) a.dtype(), length, op.apply(a.entries()));
            case UnionArray a -> {
                List<Array> variants = new ArrayList<>(a.variantCount());
                for (int i = 0; i < a.variantCount(); i++) {
                    variants.add(op.apply(a.variant(i)));
                }
                yield new UnionArray((DType.Union) a.dtype(), length, op.apply(a.typeIds()), variants);
            }
            case VariantArray a -> {
                Array shredded = null;
                if (a.shredded() != null) {
                    shredded = op.apply(a.shredded());
                }
                yield new VariantArray(a.dtype(), length, op.apply(a.coreStorage()), shredded);
            }
            default -> null;
        };
        return Optional.ofNullable(result);
    }

    private static BoolArray validity(BoolArray validity, UnaryOperator<Array> op) {
        if (validity == null) {
            return null;
        }
        return (BoolArray) op.apply(validity);
    }
}

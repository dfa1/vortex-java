package io.github.dfa1.vortex.integration;

import org.apache.arrow.vector.UInt1Vector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;

import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;

/// A nullable Arrow fixed-size list of non-null `uint8`, the shape Rust's min/max compares byte by
/// byte (a uuid's storage without the extension).
final class ByteListVectors {

    private ByteListVectors() {
    }

    /// The field of a nullable list of `width` non-null bytes.
    ///
    /// @param name  the field name
    /// @param width the bytes per row
    /// @return the field
    static Field field(String name, int width) {
        Field item = Field.notNullable("item", new ArrowType.Int(8, false));
        return new Field(name, FieldType.nullable(new ArrowType.FixedSizeList(width)), List.of(item));
    }

    /// Fills `list` with `rows` rows of random bytes, null where `isNull` says.
    ///
    /// @param list   the vector, allocated
    /// @param rows   the row count
    /// @param isNull which rows are null
    /// @param random the source of the bytes
    static void fill(FixedSizeListVector list, int rows, IntPredicate isNull, Random random) {
        int width = list.getListSize();
        UInt1Vector bytes = (UInt1Vector) list.getDataVector();
        for (int i = 0; i < rows; i++) {
            if (isNull.test(i)) {
                list.setNull(i);
            } else {
                list.setNotNull(i);
            }
            for (int j = 0; j < width; j++) {
                bytes.setSafe(i * width + j, random.nextInt(256));
            }
        }
        bytes.setValueCount(rows * width);
        list.setValueCount(rows);
    }
}

package io.github.dfa1.vortex.core.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// [DType#withNullable(boolean)] across every sealed variant.
class DTypeWithNullableTest {

    /// One non-nullable instance of each [DType] variant, with non-default payload
    /// fields so field-preservation is actually exercised (not just the flag).
    static Stream<Arguments> nonNullableSamples() {
        DType i32 = DTypes.I32;
        return Stream.of(
                Arguments.of("Null", DTypes.NULL),
                Arguments.of("Bool", DTypes.BOOL),
                Arguments.of("Primitive", DTypes.I64),
                Arguments.of("Decimal", new DType.Decimal((byte) 10, (byte) 2, false)),
                Arguments.of("Utf8", DTypes.UTF8),
                Arguments.of("Binary", DTypes.BINARY),
                Arguments.of("Struct", new DType.Struct(List.of(ColumnName.of("a"), ColumnName.of("b")), List.of(i32, DTypes.UTF8), false)),
                Arguments.of("List", new DType.List(i32, false)),
                Arguments.of("FixedSizeList", new DType.FixedSizeList(i32, 4, false)),
                Arguments.of("Extension", new DType.Extension(ExtensionId.parse("ip.address"), i32, OpaqueMetadata.EMPTY, false)),
                Arguments.of("Variant", DTypes.VARIANT)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonNullableSamples")
    void withNullableTrue_flipsFlag_keepsTypeAndFields(String name, DType sut) {
        // When
        DType result = sut.withNullable(true);

        // Then — same concrete variant, now nullable, source untouched (records are immutable)
        assertThat(result).isInstanceOf(sut.getClass());
        assertThat(result.nullable()).isTrue();
        assertThat(sut.nullable()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonNullableSamples")
    void withNullable_roundTrip_preservesEveryField(String name, DType sut) {
        // When — flip to nullable and back
        DType result = sut.withNullable(true).withNullable(false);

        // Then — record equality proves all non-nullability fields survived unchanged
        // (ptype, precision/scale, field names/types, element type, size, extension id/storage/meta)
        assertThat(result).isEqualTo(sut);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonNullableSamples")
    void withNullableFalse_onAlreadyNonNullable_isIdempotent(String name, DType sut) {
        // When
        DType result = sut.withNullable(false);

        // Then
        assertThat(result).isEqualTo(sut);
    }

    @Test
    void asNullable_isSugarForWithNullableTrue() {
        // Given
        DType sut = DTypes.I64;

        // When
        DType result = sut.asNullable();

        // Then
        assertThat(result).isEqualTo(sut.withNullable(true));
        assertThat(result.nullable()).isTrue();
    }

    @Test
    void withNullable_preservesCompoundPayload_struct() {
        // Given — a struct whose field names/types must ride through the flip verbatim
        DType i32 = DTypes.I32;
        DType.Struct sut = new DType.Struct(List.of(ColumnName.of("id"), ColumnName.of("name")), List.of(i32, new DType.Utf8(true)), false);

        // When
        DType.Struct result = (DType.Struct) sut.withNullable(true);

        // Then
        assertThat(result.nullable()).isTrue();
        assertThat(result.fieldNames()).containsExactly(ColumnName.of("id"), ColumnName.of("name"));
        assertThat(result.fieldTypes()).containsExactly(i32, new DType.Utf8(true));
    }

    @Test
    void withNullable_preservesCompoundPayload_extensionAndFixedSizeList() {
        // Given
        DType storage = DTypes.I32;
        DType.Extension ext = new DType.Extension(ExtensionId.parse("ip.address"), storage, OpaqueMetadata.EMPTY, false);
        DType.FixedSizeList fsl = new DType.FixedSizeList(storage, 16, false);

        // When
        DType.Extension extResult = (DType.Extension) ext.withNullable(true);
        DType.FixedSizeList fslResult = (DType.FixedSizeList) fsl.withNullable(true);

        // Then
        assertThat(extResult.extensionId().id()).isEqualTo("ip.address");
        // Rust's extension is as nullable as its storage
        assertThat(extResult.storageDType()).isEqualTo(storage.withNullable(true));
        assertThat(extResult.metadata()).isEqualTo(OpaqueMetadata.EMPTY);
        assertThat(fslResult.fixedSize()).isEqualTo(16);
        assertThat(fslResult.elementType()).isEqualTo(storage);
    }
}

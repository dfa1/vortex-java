package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.layout.Layout;
import io.github.dfa1.vortex.writer.encode.NullableData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.github.dfa1.vortex.core.io.VortexFormat.LE_INT;
import static io.github.dfa1.vortex.core.io.VortexFormat.LE_SHORT;
import static org.assertj.core.api.Assertions.assertThat;

/// The legacy `vortex.stats` zone map, written for an edition before `core2026.08.0` as Rust 0.96
/// writes it: the 8192-row zones of `vortex.zoned`, independent of batches, each with max, min (and
/// their `_is_truncated` flags), null count and, for floats, NaN count; no sum. vortex-jni parity of
/// the same table is checked by `LegacyZoneMapParityInteropIntegrationTest`.
class WriterZoneMapTest {

    private static final int ZONE = 8192;
    private static final ColumnName V = ColumnName.of("v");
    private static final WriteOptions LEGACY = WriteOptions.defaults().withEdition(Editions.CORE_2025_10_0);

    @Test
    void legacyLayout_metadataIsTheZoneLengthAndTheStatBitset(@TempDir Path tmp) throws IOException {
        // Given — two batches that do not fill a zone each: zones follow the rows, not the batches
        Path file = write(tmp, DTypes.I64, LEGACY, range(0, 5_000), range(5_000, 20_000));

        // When
        Layout result = column(file);

        // Then — Rust's metadata: zone length u32 LE, then MAX(3)+MIN(4)+NULL_COUNT(6) as two bytes
        assertThat(result.isZoned()).isTrue();
        assertThat(result.metadata().byteSize()).isEqualTo(6);
        assertThat(result.metadata().get(LE_INT, 0)).isEqualTo(ZONE);
        assertThat(result.metadata().get(LE_SHORT, 4)).isEqualTo((short) 0x58);
        assertThat(result.children().get(1).rowCount()).isEqualTo(3);
    }

    @Test
    void disableZoneMaps_leavesColumnUnwrapped(@TempDir Path tmp) throws IOException {
        // Given
        Path file = write(tmp, DTypes.I64, LEGACY.withZoneMaps(false), range(0, 100));

        // When
        Layout result = column(file);

        // Then
        assertThat(result.isZoned()).isFalse();
    }

    @Test
    void zoneMaps_dataStillRoundTrips(@TempDir Path tmp) throws IOException {
        // Given
        Path file = write(tmp, DTypes.I64, LEGACY, range(0, 5_000), range(5_000, 20_000));

        // When
        long[] result;
        try (VortexReader reader = VortexReader.open(file)) {
            result = VortexReads.readAllLongs(reader, "v");
        }

        // Then
        assertThat(result).isEqualTo(range(0, 20_000));
    }

    @Test
    void perZoneMinMaxAndNullCount_noSum(@TempDir Path tmp) throws IOException {
        // Given — rows 0..19999 across two batches: zones [0, 8191], [8192, 16383], [16384, 19999]
        Path file = write(tmp, DTypes.I64, LEGACY, range(0, 5_000), range(5_000, 20_000));

        // When
        List<ArrayStats> result = zoneStats(file);

        // Then
        assertThat(result).extracting(ArrayStats::min).containsExactly(0L, 8192L, 16384L);
        assertThat(result).extracting(ArrayStats::max).containsExactly(8191L, 16383L, 19999L);
        assertThat(result).extracting(ArrayStats::nullCount).containsExactly(0L, 0L, 0L);
        assertThat(result).extracting(ArrayStats::sum).containsOnlyNulls();
        assertThat(result).allSatisfy(s -> assertThat(s.minExact() && s.maxExact()).isTrue());
    }

    @Test
    void nullableColumn_recordsPerZoneNullCount_andAnAllNullZoneHasNoBounds(@TempDir Path tmp) throws IOException {
        // Given — zone 0 holds one value (10) among nulls, zone 1 is all null
        long[] values = new long[2 * ZONE];
        boolean[] validity = new boolean[2 * ZONE];
        values[0] = 10;
        validity[0] = true;
        Path file = write(tmp, new DType.Primitive(PType.I64, true), LEGACY, new NullableData(values, validity));

        // When
        List<ArrayStats> result = zoneStats(file);

        // Then
        assertThat(result).extracting(ArrayStats::nullCount).containsExactly((long) ZONE - 1, (long) ZONE);
        assertThat(result).extracting(ArrayStats::min).containsExactly(10L, null);
        assertThat(result).extracting(ArrayStats::max).containsExactly(10L, null);
    }

    @Test
    void floatColumn_recordsNanCount(@TempDir Path tmp) throws IOException {
        // Given — a NaN among the values: max and min skip it, nan_count counts it
        Path file = write(tmp, DTypes.F64, LEGACY, new double[]{1.5, Double.NaN, -2.5});

        // When
        List<ArrayStats> result = zoneStats(file);

        // Then — MAX+MIN+NULL_COUNT and NAN_COUNT(8)
        assertThat(column(file).metadata().get(LE_SHORT, 4)).isEqualTo((short) 0x158);
        assertThat(result.getFirst().min()).isEqualTo(-2.5);
        assertThat(result.getFirst().max()).isEqualTo(1.5);
        assertThat(result.getFirst().nanCount()).isEqualTo(1L);
    }

    @Test
    void longStrings_areCutTo64BytesAndFlaggedTruncated(@TempDir Path tmp) throws IOException {
        // Given — strings past 64 bytes: Rust's TruncatedStatsBuilder cuts the bounds and sets
        // the `_is_truncated` flags, so the reader takes them as inexact
        String low = "a".repeat(100);
        String high = "b".repeat(100);
        Path file = write(tmp, DTypes.UTF8, LEGACY, (Object) new String[]{high, low});

        // When
        ArrayStats result = zoneStats(file).getFirst();

        // Then
        assertThat(result.min()).isEqualTo("a".repeat(64));
        assertThat(result.minExact()).isFalse();
        assertThat(result.max()).isEqualTo("b".repeat(63) + "c");
        assertThat(result.maxExact()).isFalse();
    }

    @Test
    void shortStrings_areExactBounds(@TempDir Path tmp) throws IOException {
        // Given
        Path file = write(tmp, DTypes.UTF8, LEGACY, (Object) new String[]{"cherry", "apple", "date"});

        // When
        ArrayStats result = zoneStats(file).getFirst();

        // Then
        assertThat(result.min()).isEqualTo("apple");
        assertThat(result.max()).isEqualTo("date");
        assertThat(result.minExact() && result.maxExact()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(PType.class)
    void everyPrimitiveType_emitsZonedLayout(PType ptype, @TempDir Path tmp) throws IOException {
        // Given — every fixed-width primitive carries min/max, so each gets a vortex.stats layout
        Path file = write(tmp, new DType.Primitive(ptype, false), LEGACY, sample(ptype));

        // When
        Layout result = column(file);

        // Then
        assertThat(result.isZoned()).as("ptype %s zoned", ptype).isTrue();
    }

    @Test
    void noChunks_emitsNoZoneMap(@TempDir Path tmp) throws IOException {
        // Given — a file closed without any batch: no zone, no zone map
        Path file = write(tmp, DTypes.I64, LEGACY);

        // When
        Layout result = column(file);

        // Then
        assertThat(result.isZoned()).isFalse();
    }

    @Test
    void extensionColumn_recordsItsStorageBounds(@TempDir Path tmp) throws IOException {
        // Given — an extension over I64 storage, written as raw longs
        DType ext = new DType.Extension(ExtensionId.parse("test.ext"), DTypes.I64, OpaqueMetadata.EMPTY, false);
        Path file = write(tmp, ext, LEGACY, new long[]{21, 10, 20, 11});

        // When — test.ext has no decoder, so the file opens only with unknown ids allowed
        List<ArrayStats> result;
        ReadRegistry allowUnknown = ReadRegistry.builder().registerDefaults().allowUnknown().build();
        try (VortexReader reader = VortexReader.open(file, allowUnknown);
             ScanIterator scan = reader.scan(ScanOptions.all())) {
            result = scan.columnZoneStats(V);
        }

        // Then
        assertThat(result.getFirst().min()).isEqualTo(10L);
        assertThat(result.getFirst().max()).isEqualTo(21L);
    }

    @Test
    void dictColumn_recordsTheValuesBounds(@TempDir Path tmp) throws IOException {
        // Given — a low-cardinality column, written as a dictionary: its zone bounds are the values'
        String[] values = new String[2 * ZONE];
        for (int i = 0; i < values.length; i++) {
            values[i] = i < ZONE ? (i % 2 == 0 ? "b" : "a") : (i % 2 == 0 ? "c" : "a");
        }
        Path file = write(tmp, DTypes.UTF8, LEGACY, (Object) values);

        // When
        List<ArrayStats> result = zoneStats(file);

        // Then
        assertThat(column(file).children().getFirst().isDict()).isTrue();
        assertThat(result).extracting(ArrayStats::min).containsExactly("a", "a");
        assertThat(result).extracting(ArrayStats::max).containsExactly("b", "c");
    }

    @Test
    void unsignedZoneStats_zeroExtendHighBitValues(@TempDir Path tmp) throws IOException {
        // Given — a U32 zone whose values have the int32 sign bit set
        int[] values = new int[2 * ZONE];
        Arrays.fill(values, 0, ZONE, 5);
        Arrays.fill(values, ZONE, 2 * ZONE, (int) 3_000_000_001L);
        Path file = write(tmp, new DType.Primitive(PType.U32, false), LEGACY, values);

        // When
        List<ArrayStats> result = zoneStats(file);

        // Then — the unsigned magnitude, not the sign-extended bit pattern
        assertThat(result).extracting(ArrayStats::max).containsExactly(5L, 3_000_000_001L);
    }

    private static Path write(Path tmp, DType dtype, WriteOptions options, Object... batches) throws IOException {
        Path file = tmp.resolve("legacy-" + System.nanoTime() + ".vortex");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, new DType.Struct(List.of(V), List.of(dtype), false), options)) {
            for (Object batch : batches) {
                sut.writeChunk(Map.of(V, batch));
            }
        }
        return file;
    }

    /// The column's layout, its metadata copied out of the reader's memory before it closes.
    private static Layout column(Path file) throws IOException {
        try (VortexReader reader = VortexReader.open(file)) {
            Layout layout = reader.layout().children().getFirst();
            MemorySegment metadata = null;
            if (layout.metadata() != null) {
                metadata = MemorySegment.ofArray(layout.metadata().toArray(ValueLayout.JAVA_BYTE));
            }
            return new Layout(layout.layoutId(), layout.rowCount(), metadata, layout.children(), layout.segments());
        }
    }

    private static List<ArrayStats> zoneStats(Path file) throws IOException {
        try (VortexReader reader = VortexReader.open(file); ScanIterator scan = reader.scan(ScanOptions.all())) {
            return scan.columnZoneStats(V);
        }
    }

    private static long[] range(long from, long to) {
        long[] out = new long[(int) (to - from)];
        for (int i = 0; i < out.length; i++) {
            out[i] = from + i;
        }
        return out;
    }

    /// Two values in the storage shape of `ptype`.
    private static Object sample(PType ptype) {
        return switch (ptype) {
            case I8, U8 -> new byte[]{0, 1};
            case I16, U16 -> new short[]{0, 1};
            case F16 -> new short[]{Float.floatToFloat16(0), Float.floatToFloat16(1)};
            case I32, U32 -> new int[]{0, 1};
            case I64, U64 -> new long[]{0, 1};
            case F32 -> new float[]{0, 1};
            case F64 -> new double[]{0, 1};
        };
    }
}

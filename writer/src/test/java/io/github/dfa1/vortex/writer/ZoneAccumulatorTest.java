package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.writer.encode.FixedSizeListData;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.StructData;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

class ZoneAccumulatorTest {

    @Nested
    class Zones {

        @Test
        void zonesFollowTheRowStrideNotTheBatches() {
            // Given batches that do not divide 8192: zone 0 straddles batches 1-2, zone 1 batches
            // 2-3. Rust zones by row (r / 8192), so a zone must close mid-batch and carry over.
            ZoneAccumulator sut = new ZoneAccumulator(DTypes.I64);
            long next = 0;
            for (int len : new int[]{5000, 5000, 7000}) {
                long[] batch = new long[len];
                for (int i = 0; i < len; i++) {
                    batch[i] = next++;
                }
                sut.add(batch, len);
            }

            // When
            sut.finish();
            StructData result = sut.tableData();

            // Then — values equal row numbers, so each zone's min/max is its first/last row
            assertThat(sut.zoneCount()).isEqualTo(3);
            assertThat(values(result, 0)).isEqualTo(new long[]{8191, 16383, 16999});
            assertThat(values(result, 1)).isEqualTo(new long[]{0, 8192, 16384});
            assertThat(values(result, 2)).isEqualTo(new long[]{0, 0, 0});
        }

        @Test
        void allNullZoneHasNullMinMaxAndCountsItsNulls() {
            // Given one zone of nulls only: Rust stores a null min/max partial and the null count
            ZoneAccumulator sut = new ZoneAccumulator(DTypes.I64.withNullable(true));
            sut.add(new NullableData(new long[3], new boolean[3]), 3);

            // When
            sut.finish();
            StructData result = sut.tableData();

            // Then
            assertThat(((NullableData) result.fieldArrays().getFirst()).validity()).containsExactly(false);
            assertThat(values(result, 2)).isEqualTo(new long[]{3});
        }

        @Test
        void columnsWithoutNullsCarryNoValidity() {
            // Given two zones, each with a value: Rust's builders stay AllValid, so nothing is masked
            ZoneAccumulator sut = new ZoneAccumulator(DTypes.I64.withNullable(true));
            sut.add(new NullableData(new long[]{1, 2, 3}, new boolean[]{true, false, true}), 3);

            // When
            sut.finish();
            StructData result = sut.tableData();

            // Then
            assertThat(result.fieldArrays()).noneMatch(NullableData.class::isInstance);
        }

        @Test
        void floatsSkipNanInMinMaxAndCountIt() {
            // Given a leading NaN — Rust's max/min skip NaN and record them in nan_count
            ZoneAccumulator sut = new ZoneAccumulator(DTypes.F64);
            sut.add(new double[]{Double.NaN, 2.0, -1.0, Double.NaN}, 4);

            // When
            sut.finish();
            StructData result = sut.tableData();

            // Then — fields: max, min, nan_count, null_count
            assertThat((double[]) result.fieldArrays().get(0)).containsExactly(2.0);
            assertThat((double[]) result.fieldArrays().get(1)).containsExactly(-1.0);
            assertThat(values(result, 2)).isEqualTo(new long[]{2});
        }

        @Test
        void listColumnRecordsOnlyNullCount() {
            // Given a dtype with no min/max: Rust records just null_count
            DType list = new DType.List(DTypes.I32, true);
            ZoneAccumulator sut = new ZoneAccumulator(list);
            sut.add(new NullableData(new Object(), new boolean[]{true, false}), 2);

            // When
            sut.finish();

            // Then
            assertThat(sut.aggregateIds()).containsExactly("vortex.null_count");
            assertThat(values(sut.tableData(), 0)).isEqualTo(new long[]{1});
        }
    }

    @Nested
    class LegacyTable {

        /// Rust's `LegacyStatsAccumulator::as_array` drops a stat null in every zone: an all-null
        /// column keeps only its null count, in the table and in the metadata's bitset.
        @Test
        void allNullZones_keepOnlyTheNullCount() {
            // Given
            ZoneAccumulator sut = new ZoneAccumulator(DTypes.I64.withNullable(true));
            sut.add(new NullableData(new long[3], new boolean[3]), 3);

            // When
            sut.finish();
            DType.Struct result = sut.legacyTableDtype();

            // Then — zone length 8192, then NULL_COUNT(6) alone
            assertThat(result.fieldNames()).extracting(ColumnName::value).containsExactly("null_count");
            assertThat(sut.legacyMetadata()).containsExactly(0, 0x20, 0, 0, 0x40, 0);
        }

        /// Rust's legacy table takes each stat's dtype from the column (`Stat::dtype`), and NanCount
        /// has one for a float primitive only: an extension over float storage records no NaN count.
        @Test
        void extensionOverFloats_hasNoNanCount() {
            // Given
            DType ext = new DType.Extension(ExtensionId.parse("test.ext"),
                    DTypes.F64, OpaqueMetadata.EMPTY, false);
            ZoneAccumulator sut = new ZoneAccumulator(ext);
            sut.add(new double[]{1.0, Double.NaN}, 2);

            // When
            sut.finish();
            DType.Struct result = sut.legacyTableDtype();

            // Then
            assertThat(result.fieldNames()).extracting(ColumnName::value)
                    .containsExactly("max", "max_is_truncated", "min", "min_is_truncated", "null_count");
        }

        @Test
        void floatColumn_listsMaxMinTheirFlagsAndBothCounts() {
            // Given
            ZoneAccumulator sut = new ZoneAccumulator(DTypes.F64);
            sut.add(new double[]{1.0, Double.NaN}, 2);

            // When
            sut.finish();
            DType.Struct result = sut.legacyTableDtype();

            // Then — Rust's Stat order: MAX(3), MIN(4), NULL_COUNT(6), NAN_COUNT(8)
            assertThat(result.fieldNames()).extracting(ColumnName::value).containsExactly(
                    "max", "max_is_truncated", "min", "min_is_truncated", "null_count", "nan_count");
            assertThat(sut.legacyMetadata()).containsExactly(0, 0x20, 0, 0, 0x58, 0x01);
        }
    }

    @Nested
    class FixedSizeBytes {

        /// A fixed-size list of non-null bytes (a uuid's storage) records min and max as Rust's min/max
        /// compares it, byte by byte unsigned, so `0x80` sorts above `0x7f`; a null row is skipped.
        @Test
        void listOfBytesRecordsItsUnsignedExtremes() {
            // Given three rows of two bytes, the middle one null
            DType dtype = new DType.FixedSizeList(DTypes.U8, 2, true);
            ZoneAccumulator sut = new ZoneAccumulator(dtype);
            byte[] flat = {(byte) 0x80, 0x00, 0x00, 0x01, 0x7f, (byte) 0xff};
            sut.add(new NullableData(new FixedSizeListData(flat, 3), new boolean[]{true, false, true}), 3);

            // When
            sut.finish();
            StructData result = sut.tableData();

            // Then — fields: max, min, null_count
            assertThat(sut.aggregateIds()).containsExactly("vortex.max", "vortex.min", "vortex.null_count");
            assertThat(((FixedSizeListData) result.fieldArrays().get(0)).elements()).isEqualTo(new byte[]{(byte) 0x80, 0x00});
            assertThat(((FixedSizeListData) result.fieldArrays().get(1)).elements()).isEqualTo(new byte[]{0x7f, (byte) 0xff});
            assertThat(values(result, 2)).isEqualTo(new long[]{1});
        }

        /// A zone that straddles two batches carries its head over as flat bytes; an all-null zone between
        /// valid ones is a null entry over zeroed bytes.
        @Test
        void zonesAcrossBatchesCarryTheirRowsAndNullZonesAreNull() {
            // Given — zone 0: rows of 0x01 then, from the second batch, one 0x02 row; zone 1 all null;
            // zone 2 its last row, 0x03
            int zone = ZoneAccumulator.ZONE_LEN;
            DType dtype = new DType.FixedSizeList(DTypes.U8, 1, true);
            ZoneAccumulator sut = new ZoneAccumulator(dtype);
            byte[] first = new byte[zone - 1];
            Arrays.fill(first, (byte) 1);
            boolean[] firstValid = new boolean[zone - 1];
            Arrays.fill(firstValid, true);
            sut.add(new NullableData(new FixedSizeListData(first, zone - 1), firstValid), zone - 1);
            byte[] second = new byte[zone + 2];
            second[0] = 2;
            second[zone + 1] = 3;
            boolean[] secondValid = new boolean[zone + 2];
            secondValid[0] = true;
            secondValid[zone + 1] = true;
            sut.add(new NullableData(new FixedSizeListData(second, zone + 2), secondValid), zone + 2);

            // When
            sut.finish();
            StructData result = sut.tableData();

            // Then
            NullableData max = (NullableData) result.fieldArrays().get(0);
            NullableData min = (NullableData) result.fieldArrays().get(1);
            assertThat(max.validity()).containsExactly(true, false, true);
            assertThat(((FixedSizeListData) max.values()).elements()).isEqualTo(new byte[]{2, 0, 3});
            assertThat(((FixedSizeListData) min.values()).elements()).isEqualTo(new byte[]{1, 0, 3});
            assertThat(values(result, 2)).isEqualTo(new long[]{0, zone, 0});
        }

        @Test
        void zeroWidthListsHaveEmptyBounds() {
            // Given — lists of no bytes: Rust's min and max are empty lists
            ZoneAccumulator sut = new ZoneAccumulator(new DType.FixedSizeList(DTypes.U8, 0, false));
            sut.add(new FixedSizeListData(new byte[0], 3), 3);

            // When
            sut.finish();
            StructData result = sut.tableData();

            // Then
            assertThat((byte[]) ((FixedSizeListData) result.fieldArrays().get(0)).elements()).isEmpty();
            assertThat(((FixedSizeListData) result.fieldArrays().get(0)).outerLen()).isEqualTo(1);
        }

        @Test
        void listOfNullableBytesRecordsOnlyNullCount() {
            // Given elements that may be null: Rust's min/max does not compare such lists
            ZoneAccumulator sut = new ZoneAccumulator(new DType.FixedSizeList(DTypes.U8.withNullable(true), 2, true));

            // When
            var result = sut.aggregateIds();

            // Then
            assertThat(result).containsExactly("vortex.null_count");
        }
    }

    @Nested
    class Extremes {

        @Test
        void unsignedLongsCompareUnsigned() {
            // Given a U64 slice where -1 is the largest value
            long[] values = {7, 1, -1L, 5};

            // When
            ZoneAccumulator.Extremes result = ZoneAccumulator.extremes(ZoneAccumulator.Kind.INT, PType.U64, values, 0, 4);

            // Then
            assertThat(result.min()).isEqualTo(1L);
            assertThat(result.max()).isEqualTo(-1L);
        }

        @Test
        void narrowUnsignedValuesWidenWithoutSign() {
            // Given a U8 slice starting mid-array, 0xFF in range
            byte[] values = {0, (byte) 0xFF, 3, (byte) 0x80, 9};

            // When
            ZoneAccumulator.Extremes result = ZoneAccumulator.extremes(ZoneAccumulator.Kind.INT, PType.U8, values, 1, 3);

            // Then
            assertThat(result.min()).isEqualTo(3L);
            assertThat(result.max()).isEqualTo(255L);
        }

        @Test
        void signedSliceSkipsNullsAndCountsThem() {
            // Given an I32 slice whose extreme values sit at null rows
            int[] values = {-100, 4, -2, 100, 8};
            boolean[] validity = {false, true, true, false, true};

            // When
            ZoneAccumulator.Extremes result = ZoneAccumulator.extremes(ZoneAccumulator.Kind.INT, PType.I32,
                    new NullableData(values, validity), 0, 5);

            // Then
            assertThat(result.min()).isEqualTo(-2L);
            assertThat(result.max()).isEqualTo(8L);
            assertThat(result.nulls()).isEqualTo(2);
        }

        @Test
        void extremeLongsAreBoundsNotSeeds() {
            // Given only the extremes of the signed order
            long[] values = {Long.MAX_VALUE, Long.MIN_VALUE};

            // When
            ZoneAccumulator.Extremes result = ZoneAccumulator.extremes(ZoneAccumulator.Kind.INT, PType.I64, values, 0, 2);

            // Then
            assertThat(result.min()).isEqualTo(Long.MIN_VALUE);
            assertThat(result.max()).isEqualTo(Long.MAX_VALUE);
        }

        @Test
        void allNullIntsHaveNoBounds() {
            // Given a slice of nulls only
            NullableData data = new NullableData(new long[]{1, 2}, new boolean[]{false, false});

            // When
            ZoneAccumulator.Extremes result = ZoneAccumulator.extremes(ZoneAccumulator.Kind.INT, PType.I64, data, 0, 2);

            // Then
            assertThat(result.min()).isNull();
            assertThat(result.max()).isNull();
            assertThat(result.nulls()).isEqualTo(2);
        }

        @Test
        void equalZerosKeepTheFirstSeen() {
            // Given 0.0 before -0.0, then -0.0 before 0.0: the comparisons are strict
            double[] positiveFirst = {0.0, -0.0};
            double[] negativeFirst = {-0.0, 0.0};

            // When
            ZoneAccumulator.Extremes first = ZoneAccumulator.extremes(ZoneAccumulator.Kind.FLOAT, PType.F64, positiveFirst, 0, 2);
            ZoneAccumulator.Extremes second = ZoneAccumulator.extremes(ZoneAccumulator.Kind.FLOAT, PType.F64, negativeFirst, 0, 2);

            // Then
            assertThat(Double.doubleToRawLongBits((Double) first.min())).isEqualTo(Double.doubleToRawLongBits(0.0));
            assertThat(Double.doubleToRawLongBits((Double) second.max())).isEqualTo(Double.doubleToRawLongBits(-0.0));
        }

        @Test
        void zeroBoundIsTheFirstZeroWhicheverLaneHoldsIt() {
            // Given zeros of both signs at odd and even rows, and an odd length
            double[] negativeOnOddRow = {5.0, -0.0, 3.0, 0.0, 4.0};
            double[] positiveOnOddRow = {-1.0, 0.0, -0.0, -2.0, -3.0};

            // When
            ZoneAccumulator.Extremes min = ZoneAccumulator.extremes(ZoneAccumulator.Kind.FLOAT, PType.F64, negativeOnOddRow, 0, 5);
            ZoneAccumulator.Extremes max = ZoneAccumulator.extremes(ZoneAccumulator.Kind.FLOAT, PType.F64, positiveOnOddRow, 0, 5);

            // Then — the sequential scan keeps the first zero: -0.0 as min, 0.0 as max
            assertThat(Double.doubleToRawLongBits((Double) min.min())).isEqualTo(Double.doubleToRawLongBits(-0.0));
            assertThat(min.max()).isEqualTo(5.0);
            assertThat(Double.doubleToRawLongBits((Double) max.max())).isEqualTo(Double.doubleToRawLongBits(0.0));
            assertThat(max.min()).isEqualTo(-3.0);
        }

        @Test
        void allNanFloatsHaveNoBoundsButCountNans() {
            // Given a float[] slice of NaN and a null
            NullableData data = new NullableData(new float[]{Float.NaN, 1f, Float.NaN},
                    new boolean[]{true, false, true});

            // When
            ZoneAccumulator.Extremes result = ZoneAccumulator.extremes(ZoneAccumulator.Kind.FLOAT, PType.F32, data, 0, 3);

            // Then
            assertThat(result.min()).isNull();
            assertThat(result.max()).isNull();
            assertThat(result.nans()).isEqualTo(2);
            assertThat(result.nulls()).isEqualTo(1);
        }

        @Test
        void infinitiesAreBounds() {
            // Given only positive infinities, as F16 bits (0x7C00)
            short[] values = {0x7C00, 0x7C00};

            // When
            ZoneAccumulator.Extremes result = ZoneAccumulator.extremes(ZoneAccumulator.Kind.F16, PType.F16, values, 0, 2);

            // Then
            assertThat(result.min()).isEqualTo(Double.POSITIVE_INFINITY);
            assertThat(result.max()).isEqualTo(Double.POSITIVE_INFINITY);
        }

        @Test
        void floatSliceUsesOnlyItsRows() {
            // Given a float[] slice inside larger bounds
            float[] values = {-50f, 2.5f, -1.5f, 50f};

            // When
            ZoneAccumulator.Extremes result = ZoneAccumulator.extremes(ZoneAccumulator.Kind.FLOAT, PType.F32, values, 1, 2);

            // Then
            assertThat(result.min()).isEqualTo(-1.5);
            assertThat(result.max()).isEqualTo(2.5);
            assertThat(result.nans()).isZero();
        }
    }

    @Nested
    class Metadata {

        @Test
        void floatMetadataIsByteIdenticalToVortexJni() {
            // Given the zoned metadata vortex-jni 0.95 writes for an F64 column: nan_count and
            // null_count have no options, and still end in the empty options field 12 00
            String jni = "0108804012100a0a766f727465782e6d61781202080112100a0a766f727465782e6d696e1202080112"
                    + "140a10766f727465782e6e616e5f636f756e74120012150a11766f727465782e6e756c6c5f636f756e741200";

            // When
            byte[] result = new ZoneAccumulator(DTypes.F64).metadata();

            // Then
            assertThat(HexFormat.of().formatHex(result)).isEqualTo(jni);
        }

        @Test
        void utf8MetadataIsByteIdenticalToVortexJni() {
            // Given the zoned metadata vortex-jni 0.95 writes for a Utf8 column
            String jni = "01088040121e0a12766f727465782e626f756e6465645f6d617812084000000000000000121e0a12766f"
                    + "727465782e626f756e6465645f6d696e1208400000000000000012150a11766f727465782e6e756c6c"
                    + "5f636f756e741200";

            // When
            byte[] result = new ZoneAccumulator(DTypes.UTF8).metadata();

            // Then
            assertThat(HexFormat.of().formatHex(result)).isEqualTo(jni);
        }
    }

    @Nested
    class Truncation {

        @Test
        void shortValueIsItsOwnBound() {
            // Given a value within 64 bytes: Rust stores it untruncated
            byte[] value = "abc".getBytes(StandardCharsets.UTF_8);

            // When
            byte[] result = ZoneAccumulator.utf8UpperBound(value);

            // Then
            assertThat(result).isEqualTo(value);
        }

        @Test
        void longUtf8UpperBoundIncrementsTheLastCharOfThePrefix() {
            // Given 70 'a's: cut to 64 bytes, then the last char bumped so the bound sorts above
            byte[] value = "a".repeat(70).getBytes(StandardCharsets.UTF_8);

            // When
            byte[] upper = ZoneAccumulator.utf8UpperBound(value);
            byte[] lower = ZoneAccumulator.utf8LowerBound(value);

            // Then
            assertThat(new String(upper, StandardCharsets.UTF_8)).isEqualTo("a".repeat(63) + "b");
            assertThat(new String(lower, StandardCharsets.UTF_8)).isEqualTo("a".repeat(64));
        }

        @Test
        void utf8CutStopsAtACharacterBoundary() {
            // Given 63 ASCII bytes then a 3-byte char straddling byte 64: the cut must not split it
            byte[] value = ("a".repeat(63) + "€" + "zz").getBytes(StandardCharsets.UTF_8);

            // When
            byte[] result = ZoneAccumulator.utf8LowerBound(value);

            // Then
            assertThat(result).hasSize(63);
        }

        @Test
        void binaryUpperBoundCarriesAndIsUnknownWhenEveryByteOverflows() {
            // Given 70 bytes of 0xFF: incrementing overflows every byte of the 64-byte prefix, so
            // no upper bound fits and Rust marks the zone's bounded_max unknown
            byte[] value = new byte[70];
            Arrays.fill(value, (byte) 0xFF);

            // When
            byte[] result = ZoneAccumulator.binaryUpperBound(value);

            // Then
            assertThat(result).isNull();
        }
    }

    private static long[] values(StructData table, int field) {
        Object f = table.fieldArrays().get(field);
        return (long[]) (f instanceof NullableData nd ? nd.values() : f);
    }
}

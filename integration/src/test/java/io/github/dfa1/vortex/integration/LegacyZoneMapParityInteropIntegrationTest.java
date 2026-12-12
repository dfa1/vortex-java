package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.SegmentSpec;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.layout.Layout;
import io.github.dfa1.vortex.core.model.LayoutId;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.Float2Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/// The legacy `vortex.stats` zone map an edition before `core2026.08.0` gets, written as Rust 0.96
/// writes it (`write_legacy_stream`): the same 8192-row zones and repartitioned data as
/// `vortex.zoned`, each zone's max, min (with `_is_truncated` flags), null count and, for floats,
/// NaN count, no sum. vortex-java wrote one zone per batch with a sum, as older Rust did.
@Tag("slow")
class LegacyZoneMapParityInteropIntegrationTest {

    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();

    @Test
    void legacyZoneMapsMatchVortexJni(@TempDir Path tmp) throws IOException {
        // Given — two batches of unequal size, so batch zones and 8192-row zones disagree
        List<VectorSchemaRoot> batches = batches(10_000, 7_000);
        try {
            // When
            WriteParityOracle.WrittenFiles result = WriteParityOracle.write(tmp, batches, Editions.CORE_2025_10_0);

            // Then — the data, the trees, each column's metadata and its zone table byte for byte
            WriteParityOracle.assertSameData(result);
            assertThat(EncodingTrees.of(result.java())).isEqualTo(EncodingTrees.of(result.jni()));
            assertThat(zoneMaps(result.java())).isEqualTo(zoneMaps(result.jni()));
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    /// The reader places a legacy zone on the 8192-row stride the layout declares, as Rust reads it:
    /// placed on the data's chunks instead, vortex-jni's legacy zones read as no zone map at all.
    @Test
    void vortexJavaReadsVortexJniLegacyZonesAndPrunesOnThem(@TempDir Path tmp) throws IOException {
        // Given
        List<VectorSchemaRoot> batches = batches(10_000, 7_000);
        try {
            WriteParityOracle.WrittenFiles files = WriteParityOracle.write(tmp, batches, Editions.CORE_2025_10_0);

            // When
            List<ArrayStats> result = zoneStats(files.jni(), "i");

            // Then — three zones, as vortex-java's own file reads (row 0 is null, row 1 is 3)
            assertThat(result).hasSize(3);
            assertThat(result).isEqualTo(zoneStats(files.java(), "i"));
            assertThat(result.getFirst().min()).isEqualTo(3L);
            ArrowOracle.assertSameRead(files.jni(), ScanOptions.all().withFilter(
                    ScanFilter.gte(ColumnName.of("i"), 40_000L)));
        } finally {
            batches.forEach(VectorSchemaRoot::close);
        }
    }

    /// Columns of each kind the legacy table records: a nullable integer, a float with NaNs, strings
    /// past the 64-byte bound, a bool, a decimal, a low-cardinality string (a dictionary), a half
    /// float, a list of bytes, an all-null column and strings whose max has no 64-byte bound.
    private static List<VectorSchemaRoot> batches(int... sizes) {
        Schema schema = new Schema(List.of(
                Field.nullable("i", new ArrowType.Int(64, true)),
                Field.nullable("f", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
                Field.nullable("s", ArrowType.Utf8.INSTANCE),
                Field.nullable("b", ArrowType.Bool.INSTANCE),
                Field.nullable("d", new ArrowType.Decimal(10, 2, 128)),
                Field.nullable("k", ArrowType.Utf8.INSTANCE),
                Field.nullable("h", new ArrowType.FloatingPoint(FloatingPointPrecision.HALF)),
                ByteListVectors.field("bytes", 8),
                Field.nullable("n", new ArrowType.Int(64, true)),
                Field.nullable("top", ArrowType.Utf8.INSTANCE)));
        List<VectorSchemaRoot> batches = new ArrayList<>();
        int row = 0;
        for (int n : sizes) {
            VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR);
            batches.add(root);
            root.allocateNew();
            int first = row;
            ByteListVectors.fill((FixedSizeListVector) root.getVector("bytes"), n, i -> (first + i) % 13 == 0,
                    new Random(first));
            for (int i = 0; i < n; i++, row++) {
                // an all-null column drops its max and min; a run of the highest code point has no
                // upper bound within 64 bytes, so that zone's max is null, its flag false
                ((BigIntVector) root.getVector("n")).setNull(i);
                Float2Vector hv = (Float2Vector) root.getVector("h");
                VarCharVector tv = (VarCharVector) root.getVector("top");
                boolean nul = row % 13 == 0;
                BigIntVector iv = (BigIntVector) root.getVector("i");
                Float8Vector fv = (Float8Vector) root.getVector("f");
                VarCharVector sv = (VarCharVector) root.getVector("s");
                BitVector bv = (BitVector) root.getVector("b");
                DecimalVector dv = (DecimalVector) root.getVector("d");
                VarCharVector kv = (VarCharVector) root.getVector("k");
                if (nul) {
                    iv.setNull(i);
                    fv.setNull(i);
                    sv.setNull(i);
                    bv.setNull(i);
                    dv.setNull(i);
                    kv.setNull(i);
                    hv.setNull(i);
                    tv.setNull(i);
                    continue;
                }
                iv.setSafe(i, row * 3L);
                fv.setSafe(i, row % 97 == 0 ? Double.NaN : row * 0.5);
                sv.setSafe(i, (row % 7 == 0 ? "x".repeat(80) + row : "v" + row).getBytes(StandardCharsets.UTF_8));
                bv.setSafe(i, row % 3 == 0 ? 1 : 0);
                dv.setSafe(i, BigDecimal.valueOf(row, 2));
                kv.setSafe(i, ("key" + row % 5).getBytes(StandardCharsets.UTF_8));
                hv.setSafeWithPossibleTruncate(i, row % 89 == 0 ? Float.NaN : row % 500 * 0.25f);
                tv.setSafe(i, (row % 11 == 0 ? new String(Character.toChars(0x10FFFF)).repeat(20) : "t" + row)
                        .getBytes(StandardCharsets.UTF_8));
            }
            root.setRowCount(n);
        }
        return batches;
    }

    /// Each column's zone map: its layout metadata and its stats table's bytes, both hex.
    private static List<String> zoneMaps(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        List<String> out = new ArrayList<>();
        try (VortexReader reader = VortexReader.open(file)) {
            for (Layout column : reader.layout().children()) {
                if (column.layoutId() != LayoutId.STATS) {
                    out.add("unzoned");
                    continue;
                }
                SegmentSpec spec = reader.footer().segmentSpecs().get(column.children().get(1).segments().getFirst());
                out.add(HexFormat.of().formatHex(column.metadata().toArray(ValueLayout.JAVA_BYTE)) + " "
                        + HexFormat.of().formatHex(bytes, (int) spec.offset(), (int) (spec.offset() + spec.length())));
            }
        }
        return out;
    }

    private static List<ArrayStats> zoneStats(Path file, String column) throws IOException {
        try (VortexReader reader = VortexReader.open(file); ScanIterator scan = reader.scan(ScanOptions.all())) {
            return scan.columnZoneStats(ColumnName.of(column));
        }
    }
}

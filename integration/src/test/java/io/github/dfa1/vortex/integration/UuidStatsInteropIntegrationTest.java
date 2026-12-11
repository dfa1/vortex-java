package io.github.dfa1.vortex.integration;

import dev.vortex.arrow.ArrowAllocation;
import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.UuidExtensionEncoder;
import org.apache.arrow.vector.UuidVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.extension.UuidType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/// A uuid column's statistics and filters, read as vortex-jni reads them. Rust orders uuids by their
/// 16 bytes unsigned, so `80…` sorts above `7f…`, unlike `UUID#compareTo`'s signed halves.
@Tag("slow")
class UuidStatsInteropIntegrationTest {

    private static final ColumnName U = ColumnName.of("u");
    private static final int ROWS = 30_000;

    /// Ascending uuids, as bytes, whose leading byte crosses 0x80 at row 4096 (where the high half turns
    /// negative as a long), every 11th row null, so each 8192-row zone holds its own range.
    private static List<UUID> values() {
        List<UUID> values = new ArrayList<>(ROWS);
        for (int i = 0; i < ROWS; i++) {
            long msb = 0x7F00_0000_0000_0000L + ((long) i << 44);
            values.add(i % 11 == 0 ? null : new UUID(msb, i));
        }
        return values;
    }

    @ParameterizedTest(name = "{0}, written by {1}")
    @CsvSource({"gt, java", "lt, java", "eq, java", "neq, java", "gt, jni", "lt, jni", "eq, jni", "neq, jni"})
    void filteredReadOfAUuidColumnMatchesVortexJni(String op, String writer, @TempDir Path tmp) throws IOException {
        // Given — the bound sits past the 0x80 leading byte, where signed and unsigned order differ
        Path file = writer.equals("jni") ? writeWithJni(tmp) : write(tmp);
        UUID bound = values().get(25_001);
        ScanFilter filter = switch (op) {
            case "gt" -> ScanFilter.gt(U, bound);
            case "lt" -> ScanFilter.lt(U, bound);
            case "neq" -> ScanFilter.neq(U, bound);
            default -> ScanFilter.eq(U, bound);
        };

        // When
        long result = ArrowOracle.assertSameRead(file, ScanOptions.all().withFilter(filter));

        // Then — a row range too, which slices the zones the filter prunes
        assertThat(result).isPositive();
        ArrowOracle.assertSameRead(file, ScanOptions.all().withFilter(filter)
                .withRowRange(ScanRowRange.of(9_001, 27_003)));
    }

    @Test
    void zoneAndFileStatisticsHoldTheUuidBounds(@TempDir Path tmp) throws IOException {
        // Given
        Path file = write(tmp);
        List<UUID> values = values();

        // When
        List<ArrayStats> result;
        ArrayStats fileStats;
        try (VortexReader reader = VortexReader.open(file); ScanIterator scan = reader.scan(ScanOptions.all())) {
            result = scan.columnZoneStats(U);
            fileStats = reader.columnStats().get(U);
        }

        // Then — the first zone's rows 1..8191, the file's whole range
        assertThat(result.getFirst().min()).isEqualTo(values.get(1));
        assertThat(result.getFirst().max()).isEqualTo(values.get(8191));
        assertThat(fileStats.min()).isEqualTo(values.get(1));
        assertThat(fileStats.max()).isEqualTo(values.get(ROWS - 1));
    }

    private static Path writeWithJni(Path tmp) throws IOException {
        Schema schema = new Schema(List.of(Field.nullable("u", UuidType.INSTANCE)));
        Path file = tmp.resolve("jni.vortex");
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ArrowAllocation.rootAllocator())) {
            root.allocateNew();
            UuidVector u = (UuidVector) root.getVector("u");
            List<UUID> values = values();
            for (int i = 0; i < ROWS; i++) {
                if (values.get(i) == null) {
                    u.setNull(i);
                } else {
                    u.setSafe(i, values.get(i));
                }
            }
            root.setRowCount(ROWS);
            WriteParityOracle.writeWithJni(file, List.of(root));
        }
        return file;
    }

    private static Path write(Path tmp) throws IOException {
        DType.Extension dtype = UuidExtensionEncoder.INSTANCE.dtype(true);
        Path file = tmp.resolve("uuid.vortex");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             VortexWriter writer = VortexWriter.create(channel, new DType.Struct(List.of(U), List.of(dtype), false),
                     WriteOptions.defaults())) {
            writer.writeChunk(Map.of(U, UuidExtensionEncoder.INSTANCE.encodeAll(dtype, values())));
        }
        return file;
    }
}

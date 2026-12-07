package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.extension.UuidExtensionDecoder;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.encode.StructData;
import io.github.dfa1.vortex.writer.encode.UuidExtensionEncoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/// The extension ids the vortex-jni session registers by default beyond the temporal types —
/// `vortex.json`, the `vortex.st.*` geometries and `vortex.uuid` — open in Java without a decoder and
/// read as their storage. Before, a strict Java reader refused files vortex-jni reads. Java writes one
/// column of each storage shape (`Utf8`, `Binary`, a coordinate `Struct`, `FixedSizeList(U8, 16)`);
/// [ArrowOracle] compares the two readers through Arrow, where each column takes the Arrow extension
/// type of vortex-jni's plugin (`arrow.json`, `geoarrow.wkb`, `geoarrow.point`, `arrow.uuid`, #832),
/// and the written values stay the ground truth both must agree on.
class WellKnownExtensionsInteropIntegrationTest {

    private static final OpaqueMetadata NO_METADATA = OpaqueMetadata.EMPTY;
    private static final DType POINT_STORAGE = new DType.Struct(
            List.of(ColumnName.of("x"), ColumnName.of("y")), List.of(DTypes.F64, DTypes.F64), false);
    private static final DType.Struct SCHEMA = new DType.Struct(
            List.of(ColumnName.of("id"), ColumnName.of("j"), ColumnName.of("g"), ColumnName.of("p"),
                    ColumnName.of("u")),
            List.of(DTypes.I64,
                    new DType.Extension(ExtensionId.VORTEX_JSON, DTypes.UTF8, NO_METADATA, false),
                    new DType.Extension(ExtensionId.VORTEX_ST_WKB, DTypes.BINARY, NO_METADATA, false),
                    new DType.Extension(ExtensionId.VORTEX_ST_POINT, POINT_STORAGE, NO_METADATA, false),
                    UuidExtensionEncoder.INSTANCE.dtype(false)),
            false);
    private static final int BATCHES = 2;
    private static final int BATCH_ROWS = 500;

    @Test
    void javaWrites_bothReadersSeeTheStorage(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("well_known.vortex");
        writeWithJava(file);

        // When
        long rows = ArrowOracle.assertSameRead(file, ScanOptions.all());
        List<Row> java = readJava(file);

        // Then
        assertThat(rows).isEqualTo(BATCHES * BATCH_ROWS);
        assertThat(java).hasSize(BATCHES * BATCH_ROWS);
        for (Row row : java) {
            assertThat(row).as("row %d", row.id()).isEqualTo(expected(row.id()));
        }
    }

    /// One row as plain values; `wkb` is compared as a string so record equality works.
    record Row(long id, String json, String wkb, double x, double y, UUID uuid) {
    }

    private static Row expected(long id) {
        // a two-byte WKB-like prefix plus the row id: distinct per row, not valid UTF-8 at byte 0
        String wkb = "\u0001" + id;
        return new Row(id, "{\"id\":" + id + ",\"tags\":[\"a\",\"é\"]}", wkb, id * 0.5, -id * 0.25,
                new UUID(id, ~id));
    }

    private static void writeWithJava(Path file) throws IOException {
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            for (int batch = 0; batch < BATCHES; batch++) {
                long[] ids = new long[BATCH_ROWS];
                String[] json = new String[BATCH_ROWS];
                byte[][] wkb = new byte[BATCH_ROWS][];
                double[] xs = new double[BATCH_ROWS];
                double[] ys = new double[BATCH_ROWS];
                List<UUID> uuids = new ArrayList<>(BATCH_ROWS);
                for (int i = 0; i < BATCH_ROWS; i++) {
                    long id = (long) batch * BATCH_ROWS + i;
                    Row row = expected(id);
                    ids[i] = id;
                    json[i] = row.json();
                    wkb[i] = row.wkb().getBytes(StandardCharsets.ISO_8859_1);
                    xs[i] = row.x();
                    ys[i] = row.y();
                    uuids.add(row.uuid());
                }
                writer.writeChunk(Map.of(ColumnName.of("id"), ids, ColumnName.of("j"), json,
                        ColumnName.of("g"), wkb, ColumnName.of("p"), new StructData(List.of(xs, ys)),
                        ColumnName.of("u"), uuids));
            }
        }
    }

    private static List<Row> readJava(Path file) throws IOException {
        List<Row> rows = new ArrayList<>();
        // the default registry: no decoder for these ids, and no allowUnknown
        try (VortexReader reader = VortexReader.open(file, ReadRegistry.loadAll());
             var iter = reader.scan(ScanOptions.all())) {
            while (iter.hasNext()) {
                try (Chunk chunk = iter.next()) {
                    LongArray ids = (LongArray) chunk.column(ColumnName.of("id"));
                    VarBinArray json = (VarBinArray) chunk.column(ColumnName.of("j"));
                    VarBinArray wkb = (VarBinArray) chunk.column(ColumnName.of("g"));
                    StructArray points = (StructArray) chunk.column(ColumnName.of("p"));
                    DoubleArray xs = (DoubleArray) points.field(0);
                    DoubleArray ys = (DoubleArray) points.field(1);
                    Array uuids = chunk.column(ColumnName.of("u"));
                    for (long i = 0; i < chunk.rowCount(); i++) {
                        rows.add(new Row(ids.getLong(i), json.getString(i),
                                new String(wkb.getBytes(i), StandardCharsets.ISO_8859_1),
                                xs.getDouble(i), ys.getDouble(i), UuidExtensionDecoder.INSTANCE.decode(uuids, i)));
                    }
                }
            }
        }
        return rows;
    }
}

package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// One reader, many threads (#814): a vortex-jni-written file opened with
/// `VortexReader.openShared` and scanned by several threads at once, full and filtered, must
/// give every thread what a single-threaded scan gives. A reader from `open` stays confined to
/// its opening thread, which is what made a server reopen every file on every query.
///
/// The data is random, so every column is read from the file's buffers: a short sequence decodes
/// from metadata alone, which once made a cross-thread scan look like it worked.
class SharedReaderInteropIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();
    private static final ColumnName ID = ColumnName.of("id");
    private static final ColumnName NAME = ColumnName.of("name");
    private static final int CHUNKS = 4;
    private static final int CHUNK_ROWS = 20_000;
    private static final int THREADS = 8;

    static {
        NativeLoader.loadJni();
    }

    @Test
    void rustWrites_javaScansOneSharedReaderFromManyThreads(@TempDir Path tmp) throws Exception {
        // Given
        Path file = tmp.resolve("shared.vortex");
        writeWithJni(file);
        List<ScanOptions> scans = List.of(ScanOptions.all(),
                ScanOptions.all().withFilter(ScanFilter.gte(ID, (long) CHUNK_ROWS * 3 / 2)));
        List<Long> expected = new ArrayList<>();
        try (VortexReader reader = VortexReader.open(file)) {
            for (ScanOptions scan : scans) {
                expected.add(checksum(reader, scan));
            }
        }

        // When
        List<Long> result = new ArrayList<>();
        try (VortexReader sut = VortexReader.openShared(file);
             ExecutorService threads = Executors.newFixedThreadPool(THREADS)) {
            List<Future<List<Long>>> perThread = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                perThread.add(threads.submit(() -> {
                    List<Long> sums = new ArrayList<>();
                    for (ScanOptions scan : scans) {
                        sums.add(checksum(sut, scan));
                    }
                    return sums;
                }));
            }
            for (Future<List<Long>> sums : perThread) {
                result.addAll(sums.get());
            }
        }

        // Then: every thread, full and filtered, agrees with the single-threaded scan
        for (int t = 0; t < THREADS; t++) {
            assertThat(result.subList(t * scans.size(), (t + 1) * scans.size())).as("thread %d", t).isEqualTo(expected);
        }
    }

    @Test
    void confinedReaderRefusesAnotherThread(@TempDir Path tmp) throws Exception {
        // Given: the contract openShared exists for
        Path file = tmp.resolve("confined.vortex");
        writeWithJni(file);

        try (VortexReader sut = VortexReader.open(file);
             ExecutorService other = Executors.newSingleThreadExecutor()) {
            // When
            Future<Long> result = other.submit(() -> checksum(sut, ScanOptions.all()));

            // Then
            assertThatThrownBy(result::get).hasCauseInstanceOf(WrongThreadException.class);
        }
    }

    @Test
    void closedSharedReaderFailsLoudlyOnAnotherThread(@TempDir Path tmp) throws Exception {
        // Given: a shared reader closed by one thread while another still holds it; the late
        // scan must throw, never read unmapped memory
        Path file = tmp.resolve("closed.vortex");
        writeWithJni(file);
        VortexReader sut = VortexReader.openShared(file);
        sut.close();

        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            // When
            Future<Long> result = other.submit(() -> checksum(sut, ScanOptions.all()));

            // Then
            assertThatThrownBy(result::get).hasCauseInstanceOf(IllegalStateException.class);
        }
    }

    // Sum of ids plus the hash of every name, in scan order: equal only when every row decoded right.
    private static long checksum(VortexReader reader, ScanOptions options) {
        long sum = 0;
        try (ScanIterator chunks = reader.scan(options)) {
            while (chunks.hasNext()) {
                try (Chunk chunk = chunks.next()) {
                    LongArray ids = chunk.column(ID);
                    VarBinArray names = chunk.column(NAME);
                    for (long r = 0; r < chunk.rowCount(); r++) {
                        sum = sum * 31 + ids.getLong(r) + names.getString(r).hashCode();
                    }
                }
            }
        }
        return sum;
    }

    // Random-looking but deterministic: ids are row numbers (so the filter prunes by zone), names
    // a scrambled hex string per row.
    private static void writeWithJni(Path file) throws IOException {
        Schema schema = new Schema(List.of(
                Field.notNullable("id", new ArrowType.Int(64, true)),
                Field.notNullable("name", new ArrowType.Utf8())));
        try (VortexWriter writer = VortexWriter.builder(SESSION, file.toAbsolutePath().toUri().toString(), schema,
                ALLOCATOR).build()) {
            for (int chunk = 0; chunk < CHUNKS; chunk++) {
                try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
                    BigIntVector ids = (BigIntVector) root.getVector("id");
                    VarCharVector names = (VarCharVector) root.getVector("name");
                    ids.allocateNew(CHUNK_ROWS);
                    names.allocateNew(CHUNK_ROWS);
                    for (int i = 0; i < CHUNK_ROWS; i++) {
                        long row = (long) chunk * CHUNK_ROWS + i;
                        ids.setSafe(i, row);
                        names.setSafe(i, Long.toHexString(row * 0x9E3779B97F4A7C15L).getBytes(StandardCharsets.UTF_8));
                    }
                    root.setRowCount(CHUNK_ROWS);
                    try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
                         ArrowSchema exported = ArrowSchema.allocateNew(ALLOCATOR)) {
                        Data.exportVectorSchemaRoot(ALLOCATOR, root, null, array, exported);
                        writer.writeBatch(array.memoryAddress(), exported.memoryAddress());
                    }
                }
            }
        }
    }
}

package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.reader.VortexReader;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/// Cross-compatibility for column-name edge cases nobody advertises, measured against the
/// Rust (JNI) reference:
///
/// - Blank names (`""`, whitespace-only) are wire-legal — the Rust writer produces them (e.g.
///   `uci-electricityloaddiagrams20112014` has one at field index 0) — and vortex-java accepts
///   them on both the read and write paths. `ColumnName` enforces non-null + no ISO-control
///   characters; blank is explicitly permitted.
/// - Duplicate field names are legal in Rust's in-memory `StructFields`
///   (`vortex-array/src/dtype/struct_.rs`, first-match name access) but REJECTED by its file
///   writer: "StructLayout must have unique field names" — the wire contract both writers
///   enforce; our reader rejects such files too.
class ColumnNameEdgeCasesIntegrationTest {

    private static final Session SESSION = Session.create();
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();

    static {
        NativeLoader.loadJni();
    }

    @Test
    void jniWritesEmptyColumnName_javaAcceptsIt(@TempDir Path tmp) throws IOException {
        // Given — the Rust (JNI) writer legitimately produces a file whose first column is
        // named "" (blank names are wire-legal and appear in real Raincloud corpus files)
        Path file = tmp.resolve("jni_empty_name.vortex");
        Schema schema = new Schema(List.of(
                Field.notNullable("", new ArrowType.Int(64, true)),
                Field.notNullable("x", new ArrowType.Int(64, true))));
        writeJni(file, schema, new long[][]{{1, 2}, {30, 40}});

        // When / Then — blank names pass through on both paths; ColumnName allows them
        Throwable result = catchThrowable(() -> {
            try (var reader = VortexReader.open(file)) {
                assertThat(reader).isNotNull();
            }
        });
        assertThat(result).isNull();
    }

    @Test
    void jniWriterRejectsDuplicateColumnNames(@TempDir Path tmp) {
        // Given — a schema with two fields named "dup". Rust's in-memory StructFields documents
        // duplicates as legal (first-match name access), but its FILE writer enforces uniqueness:
        // "StructLayout must have unique field names". This test pins that wire contract — Java
        // rejects it earlier, in the DType.Struct constructor (see DTypeStructValidationTest).
        Path file = tmp.resolve("jni_dup_names.vortex");
        Schema schema = new Schema(List.of(
                Field.notNullable("dup", new ArrowType.Int(64, true)),
                Field.notNullable("dup", new ArrowType.Int(64, true))));

        // When
        Throwable result = catchThrowable(() -> writeJni(file, schema, new long[][]{{1, 2}, {30, 40}}));

        // Then — the reference writer refuses to produce a duplicate-name file. Its writer task runs
        // asynchronously: under load writeBatch fails first with "receiver is gone" and the reason
        // only surfaces from close(), as a suppressed exception, so look anywhere in the trace
        assertThat(result)
                .isInstanceOf(IOException.class)
                .hasStackTraceContaining("Vortex Error: StructLayout must have unique field names");
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /// Writes one batch through the Rust (JNI) writer: one `long[]` per schema field, in order.
    private static void writeJni(Path file, Schema schema, long[][] columns) throws IOException {
        String uri = file.toAbsolutePath().toUri().toString();
        try (VortexWriter writer = VortexWriter.builder(SESSION, uri, schema, ALLOCATOR).build();
             VectorSchemaRoot root = VectorSchemaRoot.create(schema, ALLOCATOR)) {
            int n = columns[0].length;
            for (int c = 0; c < columns.length; c++) {
                BigIntVector vec = (BigIntVector) root.getVector(c);
                vec.allocateNew(n);
                for (int i = 0; i < n; i++) {
                    vec.setSafe(i, columns[c][i]);
                }
            }
            root.setRowCount(n);
            try (ArrowArray arr = ArrowArray.allocateNew(ALLOCATOR);
                 ArrowSchema arrowSchema = ArrowSchema.allocateNew(ALLOCATOR)) {
                Data.exportVectorSchemaRoot(ALLOCATOR, root, null, arr, arrowSchema);
                writer.writeBatch(arr.memoryAddress(), arrowSchema.memoryAddress());
            }
        }
    }
}

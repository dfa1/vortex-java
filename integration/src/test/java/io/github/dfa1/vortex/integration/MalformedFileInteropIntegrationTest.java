package io.github.dfa1.vortex.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.vortex.api.DataSource;
import dev.vortex.api.Partition;
import dev.vortex.api.Scan;
import dev.vortex.api.ScanOptions;
import dev.vortex.api.Session;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.VortexReader;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/// Files the Jazzer `scanMalformedFile` target produced (#493) that once escaped vortex-java as a
/// raw JDK exception. Both readers must reject them: Rust is the oracle for what is malformed, and
/// vortex-java must throw only [VortexException] doing so (the reader's security contract).
class MalformedFileInteropIntegrationTest {

    static {
        NativeLoader.loadJni();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // A child-node vector offset in a segment's array FlatBuffer points past its end:
            // escaped as IndexOutOfBoundsException from the FlatBuffer runtime.
            "array-flatbuffer-vector-out-of-bounds",
            // A Struct column whose segment is fastlanes.bitpacked: escaped as ClassCastException.
            "bitpacked-struct-dtype",
            // A struct dtype with no names vector, which Rust refuses at open: vortex-java read it
            // as a 0-field struct and failed the scan with ArrayIndexOutOfBoundsException.
            "struct-dtype-missing-names",
            // A vortex.zstd_buffers whose wrapped encoding id holds a control character: escaped as
            // IllegalArgumentException from EncodingId.parse.
            "zstd-buffers-inner-id-control-char",
            // A file with no dtype blob, which Rust opens only when the caller supplies the dtype:
            // vortex-java opened it with a null dtype and the scan threw NullPointerException.
            "no-dtype",
            // A dict column whose codes child is empty for a non-empty chunk: the broadcast's
            // `i % capacity` divided by zero (ArithmeticException).
            "dict-empty-codes",
            // A vortex.fsst whose symbol-lengths buffer is shorter than its symbol table: escaped as
            // IndexOutOfBoundsException reading the missing lengths.
            "fsst-symbol-lengths-short",
            // A fastlanes.rle claiming more rows than its indices cover: a filtered scan read a
            // chunk offset past the table and escaped as ArrayIndexOutOfBoundsException.
            "rle-rows-past-indices",
            // A flat claiming 2^40 rows under a 1,100-row chunked layout: Rust refuses the layout
            // at open; vortex-java sized its decode from the claim and walked a sparse bool bit by
            // bit for good.
            "flat-rows-past-chunked",
            // A primitive child whose buffer is empty for a non-empty array: the Materialized*
            // arrays broadcast with `i % elementCount` and divided by zero on the first read.
            "materialized-empty-buffer",
            // A dict layout whose codes_ptype is F32, and one whose codes are nullable under a
            // non-nullable column: Rust 0.96 refuses both at open, vortex-java read the first
            // as U8 codes (a Java-written file, its layout metadata patched)
            "dict-layout-float-codes",
            "dict-layout-nullable-codes-non-nullable-dtype",
            // A vortex.alprd whose dict_len exceeds the stored dictionary entries: escaped as
            // IndexOutOfBoundsException building the dictionary.
            "alprd-dict-len-past-entries",
            // A vortex.alprd left-parts code past its dictionary: escaped as
            // ArrayIndexOutOfBoundsException on the row's read.
            "alprd-code-outside-dict",
            // A vortex.decimal_byte_parts with no children: escaped as ArrayIndexOutOfBoundsException
            // reading its mantissa child.
            "decimal-byte-parts-no-child",
            // A vortex.bool under a Utf8 dict pool: decoded as a bool array, then escaped as
            // ClassCastException in the dict decoder.
            "bool-under-utf8-dtype",
            // A vortex.sequence with no base scalar: escaped as NullPointerException.
            "sequence-no-base"})
    void bothReadersReject(String name) throws URISyntaxException {
        // Given
        Path file = Path.of(Objects.requireNonNull(
                getClass().getResource("/fixtures/malformed/" + name + ".vortex")).toURI());

        // When / Then
        assertThatThrownBy(() -> scanJni(file)).as("vortex-jni").isInstanceOf(Exception.class);
        assertThatThrownBy(() -> scanJava(file)).as("vortex-java").isInstanceOf(VortexException.class);
    }

    /// A zone table claiming 721M zones over 1,100 rows: vortex-jni refuses the zoned layout ("zone
    /// count must cover 1100 rows of 8192-row zones"), and vortex-java built one `ArrayStats` per
    /// claimed zone for `columnStats` and ran out of heap. It now reports no zone stats, as for any
    /// zone map that disagrees with its layout.
    @Test
    void zoneCountDisagreeingWithTheRows_jniRefusesIt_javaReportsNoZoneStats() throws Exception {
        // Given
        Path file = Path.of(Objects.requireNonNull(
                getClass().getResource("/fixtures/malformed/zone-table-more-zones-than-rows.vortex")).toURI());

        // When
        Map<ColumnName, ArrayStats> result;
        try (VortexReader reader = VortexReader.open(file)) {
            result = reader.columnStats();
        }

        // Then
        assertThatThrownBy(() -> scanJni(file)).as("vortex-jni").hasMessageContaining("zone count must cover");
        assertThat(result.get(ColumnName.of("v"))).isEqualTo(ArrayStats.empty());
    }

    private static void scanJava(Path file) throws Exception {
        try (VortexReader reader = VortexReader.open(file);
             ScanIterator scan = reader.scan(io.github.dfa1.vortex.reader.ScanOptions.all())) {
            while (scan.hasNext()) {
                try (Chunk chunk = scan.next()) {
                    // decoding the columns is enough: every file here fails before a value is read
                    chunk.columns();
                }
            }
        }
    }

    private static void scanJni(Path file) throws Exception {
        Scan scan = DataSource.open(Session.create(), file.toUri().toString()).scan(ScanOptions.builder().build());
        while (scan.hasNext()) {
            Partition partition = scan.next();
            try (ArrowReader reader = partition.scanArrow(ArrowAllocation.rootAllocator())) {
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    for (FieldVector vector : root.getFieldVectors()) {
                        for (int i = 0; i < root.getRowCount(); i++) {
                            vector.getObject(i);
                        }
                    }
                }
            }
        }
    }
}

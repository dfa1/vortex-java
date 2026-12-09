package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.writer.encode.ListViewData;
import io.github.dfa1.vortex.reader.ScanOptions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VortexWriterTest {

    private static final DType.Struct SCHEMA = new DType.Struct(
            List.of(ColumnName.of("id"), ColumnName.of("value")),
            List.of(DTypes.I64,
                    DTypes.F64),
            false);

    private record ChunkSnapshot(long rowCount, java.util.Set<String> columnNames) {
    }

    /// Materializes every chunk into a value-only snapshot and closes each
    /// chunk before returning, so the result list can outlive the iterator.
    private static List<ChunkSnapshot> snapshotAll(VortexReader vf, ScanOptions opts) {
        var snapshots = new ArrayList<ChunkSnapshot>();
        try (var iter = vf.scan(opts)) {
            iter.forEachRemaining(c ->
                    snapshots.add(new ChunkSnapshot(c.rowCount(), c.columns().keySet().stream()
                            .map(io.github.dfa1.vortex.core.model.ColumnName::value)
                            .collect(java.util.stream.Collectors.toUnmodifiableSet()))));
        }
        return snapshots;
    }

    @Test
    void writeSegments_startOnTheirAlignment(@TempDir Path tmp) throws IOException {
        // Given a multi-chunk, multi-column file whose encoded buffers are not 8-byte multiples.
        // VortexWriter pads before each segment so it starts on its largest buffer alignment, at
        // least the FlatBuffer's 8, as Rust does (#853); a broken pad — wrong modulus arithmetic or a
        // skipped writePadding — leaves a segment offset off its recorded alignment.
        WriteOptions opts = WriteOptions.cascading(0).withZoneMaps(false).withGlobalDict(false).withoutEditions();
        Path file = tmp.resolve("aligned.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, opts)) {
            for (int c = 0; c < 3; c++) {
                long[] id = {c * 3L, c * 3L + 1, c * 3L + 2};
                double[] value = {c + 0.5, c + 1.5, c + 2.5};
                sut.writeChunk(Map.of(ColumnName.of("id"), id, ColumnName.of("value"), value));
            }
        }

        // When / Then every segment starts on the alignment its spec records, after the leading magic
        try (VortexReader reader = VortexReader.open(file)) {
            assertThat(reader.footer().segmentSpecs()).isNotEmpty();
            assertThat(reader.footer().segmentSpecs().getFirst().offset()).isEqualTo(8);
            for (var spec : reader.footer().segmentSpecs()) {
                assertThat((int) spec.alignmentExponent()).isGreaterThanOrEqualTo(3);
                assertThat(spec.offset() % (1L << spec.alignmentExponent()))
                        .as("segment offset %d aligned", spec.offset()).isZero();
            }
        }
    }

    @Test
    void withExecutor_concurrentCompression_writesSameBytesAsSequential() throws IOException {
        // Given batches that repartition into several segments per column, with a global-dict
        // string column and a nullable column, so compression runs as many concurrent tasks.
        // Segments must still land in submission order with the same encoding-table order:
        // any reordering shifts offsets and changes the bytes.
        WriteOptions sequential = WriteOptions.defaults();
        WriteOptions concurrent = sequential.withExecutor(java.util.concurrent.ForkJoinPool.commonPool());

        // When
        byte[] expected = writeMixedColumns(sequential);
        byte[] result = writeMixedColumns(concurrent);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @Test
    void create_nullableRootStruct_isRejected(@TempDir Path tmp) throws IOException {
        // Given — a nullable root: Rust reads a nullable struct layout only with a leading validity
        // child, which this writer never writes, so vortex-jni refused every such file
        // ("nchildren == expected") and the reader now refuses it at open, as Rust does
        var schema = new DType.Struct(List.of(ColumnName.of("c")), List.of(new DType.Primitive(PType.I64, false)), true);
        Path file = tmp.resolve("nullable-root.vtx");

        // When / Then
        WriteOptions opts = WriteOptions.defaults();
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            assertThatThrownBy(() -> VortexWriter.create(ch, schema, opts))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("root struct cannot be nullable");
        }
    }

    @Test
    void schema_fieldNameWithNulByte_isUnbuildable() {
        // Given a NUL byte inside a field name: legal in our pure-Java stack, but it aborts the
        // reference toolchain's Arrow FFI export (panic-cannot-unwind in arrow-rs, SIGABRT,
        // measured 2026-07-04). With fieldNames typed as ColumnName the schema can no longer even
        // be constructed, so the footgun is rejected before it can reach the writer.
        // When / Then
        assertThatThrownBy(() -> singleI64FieldSchema("col\u0000hidden"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("U+0000");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"a\nb", "tab\there"})
    void schema_controlCharFieldName_isUnbuildable(String name) {
        // Given a control-character field name — rejected by ColumnName on both read and write.
        // Blank names are wire-legal and accepted; only control chars break downstream consumers.
        // When / Then
        assertThatThrownBy(() -> singleI64FieldSchema(name))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /// Builds the one-column i64 schema whose field name is under test. The rejection can come
    /// from `ColumnName` or from the struct constructor, so both stay inside the single call the
    /// assertion invokes.
    private static DType.Struct singleI64FieldSchema(String name) {
        return new DType.Struct(
                List.of(ColumnName.of(name)),
                List.of(new DType.Primitive(PType.I64, false)),
                false);
    }

    // ── writeChunk validation ─────────────────────────────────────────────────

    @Test
    void writeChunk_autoroutesExtensionCollectionViaSpecExtension(@TempDir Path tmp) throws IOException {
        // Given — schema with a vortex.date column; user passes List<LocalDate> directly,
        // expecting the writer to call DateExtension.encodeAll under the hood
        var dateSchema = new DType.Struct(
                List.of(ColumnName.of("birthdays")),
                List.of(io.github.dfa1.vortex.writer.encode.DateExtensionEncoder.INSTANCE.dtype(false)),
                false);
        List<java.time.LocalDate> dates = List.of(
                java.time.LocalDate.of(1996, 2, 12),
                java.time.LocalDate.of(2026, 6, 9));
        Path file = tmp.resolve("dates.vtx");

        // When — Collection input replaces the int[] the writer would normally expect.
        // The auto-route resolves the spec extension, encodes to int[], then drops the
        // logical Extension wrapper before picking a physical encoding.
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, dateSchema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("birthdays"), dates));
        }

        // Then — read back through DateExtension.decodeAll and assert end-to-end equality.
        // ReadRegistry.loadAll() picks up PrimitiveEncoding (storage) plus DateExtension.
        try (var vf = VortexReader.open(file, ReadRegistry.loadAll());
             var iter = vf.scan(ScanOptions.all())) {
            assertThat(iter.hasNext()).isTrue();
            try (Chunk chunk = iter.next()) {
                assertThat(chunk.as(ColumnName.of("birthdays"), java.time.LocalDate.class))
                        .isEqualTo(dates);
            }
        }
    }

    @Test
    void create_withRegistry_usesItsExtensionEncoders(@TempDir Path tmp) throws IOException {
        // Given — a registry whose vortex.date encoder takes epoch-day Integers instead of
        // LocalDates. create(WriteRegistry) used to rebuild the extension set from the four
        // built-ins, silently dropping this one: the built-in then cast an Integer to LocalDate.
        var dateSchema = new DType.Struct(
                List.of(ColumnName.of("d")),
                List.of(io.github.dfa1.vortex.writer.encode.DateExtensionEncoder.INSTANCE.dtype(false)),
                false);
        ExtensionEncoder epochDays = new ExtensionEncoder() {
            @Override
            public io.github.dfa1.vortex.core.model.ExtensionId extensionId() {
                return io.github.dfa1.vortex.core.model.ExtensionId.VORTEX_DATE;
            }

            @Override
            public DType.Extension dtype(boolean nullable) {
                return io.github.dfa1.vortex.writer.encode.DateExtensionEncoder.INSTANCE.dtype(nullable);
            }

            @Override
            public Object encodeAll(DType.Extension dtype, java.util.Collection<?> values) {
                return values.stream().mapToInt(v -> (Integer) v).toArray();
            }
        };
        WriteRegistry.Builder builder = WriteRegistry.builder();
        WriteRegistry.loadAll().encoderMap().values().forEach(builder::register);
        WriteRegistry registry = builder.register(epochDays).build();
        Path file = tmp.resolve("custom_date_encoder.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, dateSchema, WriteOptions.defaults(), registry)) {
            sut.writeChunk(Map.of(ColumnName.of("d"), List.of(0, 20_000)));
        }

        // Then
        try (var vf = VortexReader.open(file, ReadRegistry.loadAll());
             var iter = vf.scan(ScanOptions.all());
             Chunk chunk = iter.next()) {
            assertThat(chunk.as(ColumnName.of("d"), java.time.LocalDate.class))
                    .containsExactly(java.time.LocalDate.ofEpochDay(0), java.time.LocalDate.ofEpochDay(20_000));
        }
    }

    @Test
    void writeChunk_extensionCollectionWithoutEncoder_failsFast(@TempDir Path tmp) throws IOException {
        // Given — a registry with every encoder but no extension encoders. A Collection used to
        // pass through unconverted and fail later with an unrelated encoder error.
        var dateSchema = new DType.Struct(
                List.of(ColumnName.of("d")),
                List.of(io.github.dfa1.vortex.writer.encode.DateExtensionEncoder.INSTANCE.dtype(false)),
                false);
        WriteRegistry.Builder builder = WriteRegistry.builder();
        WriteRegistry.loadAll().encoderMap().values().forEach(builder::register);
        Path file = tmp.resolve("no_ext_encoder.vtx");

        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, dateSchema, WriteOptions.defaults(), builder.build())) {
            // When / Then
            assertThatThrownBy(() -> sut.writeChunk(Map.of(ColumnName.of("d"), List.of(java.time.LocalDate.EPOCH))))
                    .isInstanceOf(io.github.dfa1.vortex.core.error.VortexException.class)
                    .hasMessageContaining("no extension encoder registered for vortex.date");
        }
    }

    @Test
    void writeChunk_extensionCollectionColumn_rowCountValidatedAgainstSibling(@TempDir Path tmp)
            throws IOException {
        // Given — a two-column chunk where one column is a List<LocalDate> (extension auto-route)
        // and the sibling is a same-length long[]. The row-count check must measure the collection
        // by its element count: if it reported anything else, the two columns would look mismatched
        // and writeChunk would reject a perfectly valid chunk.
        var schema = new DType.Struct(
                List.of(ColumnName.of("birthdays"), ColumnName.of("id")),
                List.of(io.github.dfa1.vortex.writer.encode.DateExtensionEncoder.INSTANCE.dtype(false),
                        DTypes.I64),
                false);
        List<java.time.LocalDate> dates = List.of(
                java.time.LocalDate.of(1996, 2, 12),
                java.time.LocalDate.of(2026, 6, 9),
                java.time.LocalDate.of(2030, 1, 1));
        long[] ids = {1L, 2L, 3L};
        Path file = tmp.resolve("ext_rowcount.vtx");

        // When / Then — both columns are 3 rows, so the chunk is accepted and round-trips
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("birthdays"), dates, ColumnName.of("id"), ids));
        }
        try (var vf = VortexReader.open(file, ReadRegistry.loadAll());
             var iter = vf.scan(ScanOptions.all())) {
            try (Chunk chunk = iter.next()) {
                assertThat(chunk.rowCount()).isEqualTo(3);
                assertThat(chunk.as(ColumnName.of("birthdays"), java.time.LocalDate.class))
                        .isEqualTo(dates);
            }
        }
    }

    @Test
    void writeChunk_map_nullablePrimitive_acceptsBoxedArray(@TempDir Path tmp) throws IOException {
        // Given — nullable I64 column passed to the MAP entry point as a boxed Long[] with a null.
        // Regression: the map path used to reject boxed arrays ("unsupported data type: Long[]");
        // only the builder accepted them. Both now share ChunkImpl.validateAndAdapt, so the map
        // form routes the column through nullable → MaskedEncoding. The null round-trip itself is
        // asserted end-to-end (through the JNI reader) by the integration masked test.
        var schema = new DType.Struct(List.of(ColumnName.of("v")),
                List.of(new DType.Primitive(PType.I64, true)), false);
        Path file = tmp.resolve("nullable_map.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("v"), new Long[]{10L, null, 30L}));
        }

        // Then — the masked file is well-formed
        assertThat(Files.size(file)).isPositive();
    }

    @Test
    void aFileWithoutSegments_startsWithTheMagic(@TempDir Path tmp) throws IOException {
        // Given: no writeChunk, so no segment writes the magic; Rust writes it first all the same (#853)
        Path file = tmp.resolve("empty.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            assertThat(sut).isNotNull();
        }

        // Then
        byte[] bytes = Files.readAllBytes(file);
        assertThat(new String(bytes, 0, 4, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("VTXF");
        try (VortexReader reader = VortexReader.open(file)) {
            assertThat(reader.layout().rowCount()).isZero();
            assertThat(reader.footer().segmentSpecs()).isEmpty();
        }
    }

    @Test
    void theFootersEncodingList_isSeededSortedAsRustSeedsIt(@TempDir Path tmp) throws IOException {
        // Given: Rust's new_array_context seeds the list with the ids the editions allow, sorted, or
        // the registered encoders' without editions (#853); an id outside the seed would follow it
        Path withEditions = tmp.resolve("editions.vtx");
        Path withoutEditions = tmp.resolve("none.vtx");
        Map<ColumnName, Object> chunk = Map.of(ColumnName.of("id"), new long[]{1, 2, 3},
                ColumnName.of("value"), new double[]{0.5, 1.5, 2.5});

        // When
        for (var target : List.of(Map.entry(withEditions, WriteOptions.defaults()),
                Map.entry(withoutEditions, WriteOptions.defaults().withoutEditions()))) {
            try (var ch = FileChannel.open(target.getKey(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, SCHEMA, target.getValue())) {
                sut.writeChunk(chunk);
            }
        }

        // Then
        try (VortexReader editions = VortexReader.open(withEditions); VortexReader none = VortexReader.open(withoutEditions)) {
            List<EncodingId> seeded = editions.footer().arraySpecs();
            assertThat(seeded).contains(EncodingId.VORTEX_PCO, EncodingId.VORTEX_ZSTD)
                    .doesNotContain(EncodingId.FASTLANES_DELTA)
                    .isSortedAccordingTo(java.util.Comparator.comparing(EncodingId::id));
            List<EncodingId> registered = none.footer().arraySpecs();
            assertThat(registered).contains(EncodingId.FASTLANES_DELTA)
                    .isSortedAccordingTo(java.util.Comparator.comparing(EncodingId::id));
        }
    }

    @Test
    void writeChunk_nullColumn_writesWithTheDefaultEncoders(@TempDir Path tmp) throws IOException {
        // Given: a null column used to fail with "no encoder for dtype: Null" unless the caller
        // passed a NullEncodingEncoder; Rust writes it as one null constant (#852) and needs no option
        var schema = new DType.Struct(List.of(ColumnName.of("n")), List.of(new DType.Null(true)), false);
        Path file = tmp.resolve("null.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("n"), new long[3]));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file)) {
            assertThat(reader.layout().rowCount()).isEqualTo(3);
            assertThat(UsedEncodings.of(reader)).contains(EncodingId.VORTEX_CONSTANT);
        }
    }

    @Test
    void writeChunk_listViewData_writesAListViewWithoutAnOverride(@TempDir Path tmp) throws IOException {
        // Given: list-view storage for a list column, with no vortex.listview column encoding; it used
        // to reach the vortex.list encoder and fail its cast. Rust keeps an imported list view one.
        var schema = new DType.Struct(List.of(ColumnName.of("l")), List.of(new DType.List(DTypes.I32, false)), false);
        Path file = tmp.resolve("listview.vtx");
        // views [0, 2) and [1, 3) overlap, which only a list view holds
        Object lists = new ListViewData(new int[]{10, 20, 30}, new int[]{0, 1}, new int[]{2, 2}, 2);

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("l"), lists));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file)) {
            assertThat(reader.layout().rowCount()).isEqualTo(2);
            assertThat(UsedEncodings.of(reader)).contains(EncodingId.VORTEX_LISTVIEW);
        }
    }

    @Test
    void writeChunk_map_nonNullablePrimitive_rejectsBoxedArray(@TempDir Path tmp) throws IOException {
        // Given — a non-nullable I64 column rejects a boxed array on the map path, same as the
        // builder: boxed implies nullability, which the schema does not allow.
        Path file = tmp.resolve("err.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            // When / Then
            Map<ColumnName, Object> boxedColumn = Map.of(ColumnName.of("id"), new Long[]{1L, 2L});
            assertThatThrownBy(() -> sut.writeChunk(boxedColumn))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("non-nullable")
                    .hasMessageContaining("id");
        }
    }

    @Test
    void writeChunk_roundTripsTimeExtension(@TempDir Path tmp) throws IOException {
        // Given — milliseconds resolution exercises the I32 storage branch of
        // TimeExtension.encodeAll; ns / μs branches go through I64 (not asserted here
        // to keep the test focused — TimeExtension tests cover both).
        DType.Extension timeDtype = io.github.dfa1.vortex.writer.encode.TimeExtensionEncoder.INSTANCE.dtype(
                io.github.dfa1.vortex.core.model.TimeUnit.Milliseconds, false);
        var schema = new DType.Struct(List.of(ColumnName.of("clock")), List.of(timeDtype), false);
        List<java.time.LocalTime> times = List.of(
                java.time.LocalTime.of(0, 0, 0, 0),
                java.time.LocalTime.of(1, 1, 1, 500_000_000),
                java.time.LocalTime.of(23, 59, 59, 999_000_000));
        Path file = tmp.resolve("times.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("clock"), times));
        }

        // Then
        try (var vf = VortexReader.open(file, ReadRegistry.loadAll());
             var iter = vf.scan(ScanOptions.all())) {
            assertThat(iter.hasNext()).isTrue();
            try (Chunk chunk = iter.next()) {
                assertThat(chunk.as(ColumnName.of("clock"), java.time.LocalTime.class))
                        .isEqualTo(times);
            }
        }
    }

    @Test
    void writeChunk_roundTripsTimestampExtension(@TempDir Path tmp) throws IOException {
        // Given — pre-epoch + epoch + future to exercise sign + boundary; ms resolution
        DType.Extension tsDtype = io.github.dfa1.vortex.writer.encode.TimestampExtensionEncoder.INSTANCE.dtype(
                io.github.dfa1.vortex.core.model.TimeUnit.Milliseconds, null, false);
        var schema = new DType.Struct(List.of(ColumnName.of("events")), List.of(tsDtype), false);
        List<java.time.Instant> instants = List.of(
                java.time.Instant.ofEpochMilli(-1_500L),
                java.time.Instant.EPOCH,
                java.time.Instant.ofEpochMilli(1_733_000_000_000L));
        Path file = tmp.resolve("ts.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("events"), instants));
        }

        // Then
        try (var vf = VortexReader.open(file, ReadRegistry.loadAll());
             var iter = vf.scan(ScanOptions.all())) {
            assertThat(iter.hasNext()).isTrue();
            try (Chunk chunk = iter.next()) {
                assertThat(chunk.as(ColumnName.of("events"), java.time.Instant.class))
                        .isEqualTo(instants);
            }
        }
    }

    @Test
    void chunkAs_mismatchedDomainType_throws(@TempDir Path tmp) throws IOException {
        // Given — a vortex.date column on disk, but caller asks for Instant
        var dateSchema = new DType.Struct(
                List.of(ColumnName.of("birthdays")),
                List.of(io.github.dfa1.vortex.writer.encode.DateExtensionEncoder.INSTANCE.dtype(false)),
                false);
        Path file = tmp.resolve("dates2.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, dateSchema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("birthdays"),
                    List.of(java.time.LocalDate.of(2026, 6, 10))));
        }

        try (var vf = VortexReader.open(file, ReadRegistry.loadAll());
             var iter = vf.scan(ScanOptions.all())) {
            try (Chunk chunk = iter.next()) {
                // When / Then — the accessor must fail-fast, not return a wrongly-cast list
                assertThatThrownBy(() -> chunk.as(ColumnName.of("birthdays"), java.time.Instant.class))
                        .isInstanceOf(io.github.dfa1.vortex.core.error.VortexException.class)
                        .hasMessageContaining("decodes to LocalDate, not Instant");
            }
        }
    }

    @Test
    void writeChunk_roundTripsUuidExtension(@TempDir Path tmp) throws IOException {
        // Given — UUIDs cover both halves of the 16-byte buffer and a sign-extension edge
        DType.Extension uuidDtype = io.github.dfa1.vortex.writer.encode.UuidExtensionEncoder.INSTANCE.dtype(false);
        var schema = new DType.Struct(List.of(ColumnName.of("ids")), List.of(uuidDtype), false);
        List<java.util.UUID> ids = List.of(
                java.util.UUID.fromString("123e4567-e89b-12d3-a456-426614174000"),
                new java.util.UUID(-1L, -1L),
                new java.util.UUID(0L, 0L));
        Path file = tmp.resolve("uuids.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("ids"), ids));
        }

        // Then
        try (var vf = VortexReader.open(file, ReadRegistry.loadAll());
             var iter = vf.scan(ScanOptions.all())) {
            assertThat(iter.hasNext()).isTrue();
            try (Chunk chunk = iter.next()) {
                assertThat(chunk.as(ColumnName.of("ids"), java.util.UUID.class))
                        .isEqualTo(ids);
            }
        }
    }

    @Test
    void writeChunk_cascadeCompressesTimestampExtensionStorage(@TempDir Path tmp) throws IOException {
        // Given — monotonically increasing timestamps that cascade should reduce via
        // FrameOfReference + Bitpacked. Without cascade, storage stays as flat U64.
        DType.Extension tsDtype = io.github.dfa1.vortex.writer.encode.TimestampExtensionEncoder.INSTANCE.dtype(
                io.github.dfa1.vortex.core.model.TimeUnit.Milliseconds, null, false);
        var schema = new DType.Struct(List.of(ColumnName.of("events")), List.of(tsDtype), false);
        long base = 1_733_000_000_000L;
        List<java.time.Instant> instants = new ArrayList<>(4096);
        for (int i = 0; i < 4096; i++) {
            instants.add(java.time.Instant.ofEpochMilli(base + i));
        }

        Path flatFile = tmp.resolve("ts_flat.vtx");
        Path cascadedFile = tmp.resolve("ts_cascaded.vtx");

        // When — same data, depth 0 (no cascade) vs depth 3 (cascade enabled)
        writeOne(flatFile, schema, instants, WriteOptions.cascading(0));
        writeOne(cascadedFile, schema, instants, WriteOptions.cascading(3));

        // Then — cascaded file must be smaller because primitive storage is bit-packed
        long flatSize = java.nio.file.Files.size(flatFile);
        long cascadedSize = java.nio.file.Files.size(cascadedFile);
        assertThat(cascadedSize)
                .as("cascade should compress extension storage; flat=%d cascaded=%d", flatSize, cascadedSize)
                .isLessThan(flatSize);

        // And — cascaded file still round-trips back to the same Instants
        try (var vf = VortexReader.open(cascadedFile, ReadRegistry.loadAll());
             var iter = vf.scan(ScanOptions.all())) {
            try (Chunk chunk = iter.next()) {
                assertThat(chunk.as(ColumnName.of("events"), java.time.Instant.class))
                        .isEqualTo(instants);
            }
        }
    }

    private static void writeOne(Path file, DType.Struct schema, Object data, WriteOptions options)
            throws IOException {
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, options)) {
            sut.writeChunk(Map.of(schema.fieldNames().getFirst(), data));
        }
    }

    @Test
    void writeChunk_missingColumn_throwsIllegalArgument(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("missing.vtx");
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            // When / Then
            Map<ColumnName, Object> partialColumns = Map.of(ColumnName.of("id"), new long[]{1L});
            assertThatThrownBy(() -> sut.writeChunk(partialColumns))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("missing column: value");
        }
    }

    // ── Round-trip: write then read ───────────────────────────────────────────

    @Test
    void writeAndRead_singleChunk_returnsCorrectRowCount(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("single.vtx");
        long[] ids = {1L, 2L, 3L};
        double[] vals = {1.0, 2.0, 3.0};

        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("id"), ids, ColumnName.of("value"), vals));
        }

        // Then
        var registry = ReadRegistry.loadAll();
        try (var vf = VortexReader.open(file, registry)) {
            List<ChunkSnapshot> snapshots = snapshotAll(vf, ScanOptions.all());
            assertThat(snapshots).hasSize(1);
            assertThat(snapshots.getFirst().rowCount()).isEqualTo(3L);
            assertThat(snapshots.getFirst().columnNames()).contains("id", "value");
        }
    }

    @Test
    void writeAndRead_smallBatches_coalesceIntoOneChunk(@TempDir Path tmp) throws IOException {
        // Given — two batches far below Rust's 1 MB repartition target (#470)
        Path file = tmp.resolve("multi.vtx");

        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{1L, 2L}, ColumnName.of("value"), new double[]{1.0, 2.0}));
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{3L, 4L, 5L}, ColumnName.of("value"), new double[]{3.0, 4.0, 5.0}));
        }

        // Then
        var registry = ReadRegistry.loadAll();
        try (var vf = VortexReader.open(file, registry)) {
            List<ChunkSnapshot> snapshots = snapshotAll(vf, ScanOptions.all());
            assertThat(snapshots).singleElement().satisfies(s -> assertThat(s.rowCount()).isEqualTo(5L));
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    @Test
    void writeAndRead_idValues_decodedCorrectly(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("values.vtx");
        long[] ids = {42L, 100L, -1L};

        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("id"), ids, ColumnName.of("value"), new double[]{0.0, 0.0, 0.0}));
        }

        // Then
        var registry = ReadRegistry.loadAll();
        try (var vf = VortexReader.open(file, registry);
             var iter = vf.scan(ScanOptions.all())) {
            assertThat(iter.hasNext()).isTrue();
            try (Chunk chunk = iter.next()) {
                LongArray idArray = chunk.column(ColumnName.of("id"));
                assertThat(idArray.length()).isEqualTo(3L);
                assertThat(idArray.getLong(0)).isEqualTo(42L);
                assertThat(idArray.getLong(1)).isEqualTo(100L);
                assertThat(idArray.getLong(2)).isEqualTo(-1L);
            }
            assertThat(iter.hasNext()).isFalse();
        }
    }

    @Test
    void scanResult_column_returnsTypedArray(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("typed.vtx");
        long[] ids = {10L, 20L, 30L};

        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("id"), ids, ColumnName.of("value"), new double[]{1.0, 2.0, 3.0}));
        }

        // When
        var registry = ReadRegistry.loadAll();
        try (var vf = VortexReader.open(file, registry);
             var iter = vf.scan(ScanOptions.all())) {
            assertThat(iter.hasNext()).isTrue();
            try (Chunk chunk = iter.next()) {
                LongArray idArray = chunk.column(ColumnName.of("id"));

                // Then
                assertThat(idArray.fold(0L, Long::sum)).isEqualTo(60L);
            }
        }
    }

    @Test
    void scanResult_column_unknownName_throwsVortexException(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("unknown.vtx");

        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{1L}, ColumnName.of("value"), new double[]{1.0}));
        }

        // When / Then
        var registry = ReadRegistry.loadAll();
        try (var vf = VortexReader.open(file, registry);
             var iter = vf.scan(ScanOptions.all())) {
            assertThat(iter.hasNext()).isTrue();
            try (Chunk sut = iter.next()) {
                assertThatThrownBy(() -> sut.column(ColumnName.of("nonexistent")))
                        .hasMessageContaining("unknown column: nonexistent");
            }
        }
    }

    @Test
    void writeAndRead_columnProjection_returnsOnlyRequestedColumns(@TempDir Path tmp)
            throws IOException {
        // Given
        Path file = tmp.resolve("proj.vtx");

        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, SCHEMA, WriteOptions.defaults())) {
            // When
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{1L}, ColumnName.of("value"), new double[]{9.9}));
        }

        // Then
        var registry = ReadRegistry.loadAll();
        try (var vf = VortexReader.open(file, registry)) {
            List<ChunkSnapshot> snapshots = snapshotAll(vf, ScanOptions.columns(ColumnName.of("id")));
            assertThat(snapshots).hasSize(1);
            assertThat(snapshots.getFirst().columnNames()).contains("id");
            assertThat(snapshots.getFirst().columnNames()).doesNotContain("value");
        }
    }

    @Test
    void create_withFullRegistry_roundTrips(@TempDir Path tmp) throws IOException {
        // Given — create(WriteRegistry) over loadAll(), the exact combination that broke on Windows.
        // With no cascade, writeSegment picks the first registered encoder whose accepts() matches
        // the dtype. loadAll() pulls in every service encoder, so this is the end-to-end guard that
        // a deterministic order (WriteRegistry's TreeMap) plus an honest accepts() (composite
        // encoders like ChunkedEncodingEncoder no longer claim raw primitive dtypes) keep selection
        // both stable across platforms and correct.
        var schema = new DType.Struct(List.of(ColumnName.of("v")),
                List.of(DTypes.I64), false);
        Path file = tmp.resolve("registry.vortex");
        long[] data = {1L, 2L, 3L, 4L};

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.defaults(), WriteRegistry.loadAll())) {
            sut.writeChunk(Map.of(ColumnName.of("v"), data));
        }

        // Then
        try (var vf = VortexReader.open(file, ReadRegistry.loadAll())) {
            assertThat(VortexReads.readAllLongs(vf, "v")).isEqualTo(data);
        }
    }

    @Test
    void create_binaryColumn_serializesSchemaAndRoundTrips(@TempDir Path tmp) throws IOException {
        // Given — DType.Binary in the schema (e.g. Raincloud waxal-dagbani-asr-test's raw
        // "audio.bytes" field). serializeDType had no case for it despite the wire format
        // (FbsBinary) and the reader-side parser already supporting it — buildDType() /
        // close() threw UnsupportedOperationException("unsupported DType: Binary[...]") for
        // every file with a Binary column in its schema, regardless of the column's data.
        var schema = new DType.Struct(
                List.of(ColumnName.of("bytes")), List.of(new DType.Binary(true)), false);
        Path file = tmp.resolve("binary.vortex");
        byte[][] data = {{(byte) 0x80, 0x01}, null, {0x02}};

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.cascading(1), WriteRegistry.loadAll())) {
            sut.writeChunk(Map.of(ColumnName.of("bytes"), data));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file, ReadRegistry.loadAll())) {
            assertThat(reader.dtype()).isEqualTo(schema);
            try (var iter = reader.scan(ScanOptions.all())) {
                assertThat(iter.hasNext()).isTrue();
                try (var chunk = iter.next()) {
                    io.github.dfa1.vortex.reader.array.MaskedArray col = chunk.column(ColumnName.of("bytes"));
                    io.github.dfa1.vortex.reader.array.VarBinArray values =
                            (io.github.dfa1.vortex.reader.array.VarBinArray) col.inner();
                    assertThat(values.getBytes(0)).isEqualTo(data[0]);
                    assertThat(col.isValid(1)).isFalse();
                    assertThat(values.getBytes(2)).isEqualTo(data[2]);
                }
            }
        }
    }

    @Test
    void create_nonNullableBinaryColumn_roundTrips(@TempDir Path tmp) throws IOException {
        // Given — a non-nullable DType.Binary column. arrayLength() (row-count validation) had no
        // case for byte[][], so this threw IllegalArgumentException("unsupported data type:
        // byte[][]") before a single row was encoded — a non-nullable Binary column could never be
        // written at all, nullable ones only worked because NullableData carries its own length (#352).
        var schema = new DType.Struct(
                List.of(ColumnName.of("bytes")), List.of(new DType.Binary(false)), false);
        Path file = tmp.resolve("binary_nonnull.vortex");
        byte[][] data = {{(byte) 0x80, 0x01}, {}, {0x02, 0x03}};

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.cascading(1), WriteRegistry.loadAll())) {
            sut.writeChunk(Map.of(ColumnName.of("bytes"), data));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file, ReadRegistry.loadAll())) {
            try (var iter = reader.scan(ScanOptions.all())) {
                assertThat(iter.hasNext()).isTrue();
                try (var chunk = iter.next()) {
                    io.github.dfa1.vortex.reader.array.VarBinArray values = chunk.column(ColumnName.of("bytes"));
                    for (int i = 0; i < data.length; i++) {
                        assertThat(values.getBytes(i)).as("index %d", i).isEqualTo(data[i]);
                    }
                }
            }
        }
    }

    @Test
    void create_binaryColumn_cascadeCompetition_roundTripsByteForByte(@TempDir Path tmp) throws IOException {
        // Given — highly repetitive binary rows, large enough to give FSST/VarBinView/Zstd a real
        // shot at winning the cascade competition over the plain vortex.varbin fallback (#352
        // follow-up: Binary now competes the same way Utf8 does). Whichever encoding wins, the
        // decoded bytes must match exactly — this is a correctness guard, not a "which encoding
        // won" assertion.
        var schema = new DType.Struct(
                List.of(ColumnName.of("bytes")), List.of(new DType.Binary(true)), false);
        Path file = tmp.resolve("binary_cascade.vortex");
        byte[] pattern = "the quick brown fox jumps over the lazy dog".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[][] data = new byte[500][];
        for (int i = 0; i < data.length; i++) {
            data[i] = i % 37 == 0 ? null : pattern;
        }

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.cascading(3), WriteRegistry.loadAll())) {
            sut.writeChunk(Map.of(ColumnName.of("bytes"), data));
        }

        // Then
        try (VortexReader reader = VortexReader.open(file, ReadRegistry.loadAll())) {
            try (var iter = reader.scan(ScanOptions.all())) {
                assertThat(iter.hasNext()).isTrue();
                try (var chunk = iter.next()) {
                    io.github.dfa1.vortex.reader.array.MaskedArray col = chunk.column(ColumnName.of("bytes"));
                    io.github.dfa1.vortex.reader.array.VarBinArray values =
                            (io.github.dfa1.vortex.reader.array.VarBinArray) col.inner();
                    for (int i = 0; i < data.length; i++) {
                        assertThat(col.isValid(i)).as("validity[%d]", i).isEqualTo(data[i] != null);
                        if (data[i] != null) {
                            assertThat(values.getBytes(i)).as("index %d", i).isEqualTo(data[i]);
                        }
                    }
                }
            }
        }
    }
    private static byte[] writeMixedColumns(WriteOptions options) throws IOException {
        var schema = new DType.Struct(
                List.of(ColumnName.of("id"), ColumnName.of("price"), ColumnName.of("symbol"), ColumnName.of("qty")),
                List.of(DTypes.I64, DTypes.F64, DTypes.UTF8, new DType.Primitive(PType.I32, true)),
                false);
        var out = new java.io.ByteArrayOutputStream();
        var random = new java.util.Random(42);
        try (var sut = VortexWriter.create(java.nio.channels.Channels.newChannel(out), schema, options)) {
            for (int b = 0; b < 8; b++) {
                int n = 50_000;
                long[] id = new long[n];
                double[] price = new double[n];
                String[] symbol = new String[n];
                Integer[] qty = new Integer[n];
                for (int i = 0; i < n; i++) {
                    id[i] = (long) b * n + i;
                    price[i] = Math.round(random.nextGaussian() * 10_000) / 100.0;
                    symbol[i] = "S" + random.nextInt(30);
                    qty[i] = i % 7 == 0 ? null : random.nextInt(1_000);
                }
                sut.writeChunk(Map.of(ColumnName.of("id"), id, ColumnName.of("price"), price,
                        ColumnName.of("symbol"), symbol, ColumnName.of("qty"), qty));
            }
        }
        return out.toByteArray();
    }

    @Nested
    class Finish {

        private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();

        @Test
        void summarizesTheFile() throws IOException {
            // Given
            VortexWriter sut = VortexWriter.create(java.nio.channels.Channels.newChannel(out), SCHEMA, WriteOptions.defaults());
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{3, 1, 2}, ColumnName.of("value"), new double[]{0.5, 1.5, 2.5}));
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{9}, ColumnName.of("value"), new double[]{-1.0}));

            // When
            WriteSummary result = sut.finish();

            // Then — the stats fold both batches
            assertThat(result.fileSize()).isEqualTo(out.size());
            assertThat(result.rowCount()).isEqualTo(4);
            assertThat(result.columns()).containsOnlyKeys(ColumnName.of("id"), ColumnName.of("value"));
            ArrayStats id = result.columns().get(ColumnName.of("id")).stats();
            assertThat(id).isEqualTo(new ArrayStats(1L, true, 9L, true, null, null, null, null, 0L, 4 * 8L, null));
            assertThat(result.columns().get(ColumnName.of("value")).compressedSize()).isPositive();
        }

        @Test
        void twice_returnsTheSameSummaryAndWritesNothing() throws IOException {
            // Given — close() after finish() used to write a second footer after the first trailer
            VortexWriter sut = VortexWriter.create(java.nio.channels.Channels.newChannel(out), SCHEMA, WriteOptions.defaults());
            sut.writeChunk(Map.of(ColumnName.of("id"), new long[]{1}, ColumnName.of("value"), new double[]{1.0}));
            WriteSummary first = sut.finish();
            int size = out.size();

            // When
            WriteSummary result = sut.finish();
            sut.close();

            // Then
            assertThat(result).isSameAs(first);
            assertThat(out.size()).isEqualTo(size);
        }

        @Test
        void writeChunkAfterFinish_throws() throws IOException {
            // Given — rows written after the trailer would sit outside the file
            VortexWriter sut = VortexWriter.create(java.nio.channels.Channels.newChannel(out), SCHEMA, WriteOptions.defaults());
            sut.finish();
            Map<ColumnName, Object> chunk = Map.of(ColumnName.of("id"), new long[]{1}, ColumnName.of("value"), new double[]{1.0});

            // When / Then
            assertThatThrownBy(() -> sut.writeChunk(chunk))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("finished");
        }

        @Test
        void noRows_zeroNullCountAndSize() throws IOException {
            // Given — Rust's null count and size start at zero; a float column also counts NaNs
            VortexWriter sut = VortexWriter.create(java.nio.channels.Channels.newChannel(out), SCHEMA, WriteOptions.defaults());

            // When
            WriteSummary result = sut.finish();

            // Then
            assertThat(result.rowCount()).isZero();
            assertThat(result.columns().values()).extracting(WriteSummary.Column::stats).containsExactly(
                    new ArrayStats(null, false, null, false, null, null, null, null, 0L, 0L, null),
                    new ArrayStats(null, false, null, false, null, null, null, null, 0L, 0L, 0L));
        }
    }
}

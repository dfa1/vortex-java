package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.Edition;
import io.github.dfa1.vortex.core.model.EditionFamily;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.LayoutId;
import io.github.dfa1.vortex.writer.encode.EncodingEncoder;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.RowCount;
import io.github.dfa1.vortex.writer.encode.StructData;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/// Writes a Vortex file.
///
/// Usage:
/// ```java
/// var schema = DType.structBuilder()
///         .field(ColumnName.of("id"), DTypes.I64)
///         .field(ColumnName.of("value"), DTypes.F64)
///         .build();
/// try (var channel = FileChannel.open(path, CREATE, WRITE);
///      var writer = VortexWriter.create(channel, schema, WriteOptions.defaults())) {
///     writer.writeChunk(Map.of(ColumnName.of("id"), idArray, ColumnName.of("value"), valueArray));
/// }
/// ```
///
/// With global dictionary encoding enabled (the default), candidate columns are buffered in the heap
/// until `close()` so a shared dictionary can span every chunk. Buffering is bounded (ADR 0021): each
/// candidate retains a deduplicated value-to-code map of at most 65,535 entries or 2 MiB per
/// dictionary, as Rust's dict layout does, plus cheap per-chunk code arrays; a column that fills a
/// dictionary starts the next, so retained memory scales with the open dictionary and the row count,
/// not the raw byte size. [WriteOptions#globalDictMaxRetainedBytes()] (default 1 GB) remains a
/// secondary safety net over the aggregate code-array bytes.
public final class VortexWriter implements Closeable {

    private static final WriteRegistry DEFAULT_EXTENSIONS = WriteRegistry.builder().registerDefaultExtensions().build();

    private final DType.Struct schema;
    private final StructColumns structColumns;
    private final WriteOptions options;
    // The only writer state the encoding tasks on WriteOptions#executor() touch; immutable.
    private final SegmentEncoder segmentEncoder;
    private final SegmentSink sink;
    // Extension encoders for the Collection auto-route: the built-ins, or the caller's registry.
    private final WriteRegistry extensionRegistry;
    /// Serializes the schema at close, reusing the extension metadata bytes checked at create.
    private final DTypeFbsSerializer dtypeSerializer;
    // Rust's vortex.zoned: fixed 8192-row zones fed from the raw batches, independent of chunking.
    // Used when the targeted core edition includes the layout; otherwise the legacy per-chunk
    // vortex.stats zone map, whose targets also keep one chunk per batch.
    private final boolean zonedLayout;
    private final GlobalDictWriter globalDict;
    private final ZoneMapWriter zoneMaps;
    // Rust's footer file statistics, one per top-level field in schema order, fed the raw batches.
    private final List<FileStatsAccumulator> fileStats;
    // Every leaf column's chunks: a struct column's fields (see StructColumns) are columns of their own.
    private final Map<ColumnName, List<ChunkRef>> colChunks;
    // Each nullable struct's validity, buffered as the batches arrive and written whole at finish
    // (Rust's struct layout holds it in one flat child), by the struct's leaf-style key.
    private final Map<ColumnName, StructValidity> structValidities;
    // Rust's repartition: each column's batches coalesce into ~1 MB chunks of 8192-row multiples.
    private final Map<ColumnName, Repartitioner> repartitioners;
    // The batch being written: its columns' piece sizes, measured on the executor ahead of appendChunk.
    private final Map<ColumnName, CompletableFuture<long[]>> pieceSizes;
    // Rust's ConstantStrategy: each leaf is held back while all its rows hold one value.
    private final ConstantRunDetector constantRuns;
    // the leaves whose first batch has reached the dict detection
    private final Set<ColumnName> dictDetected;
    private long rowCount;
    // set when finish() starts: the file takes no more chunks, and a failed finish is not retried
    private boolean finishing;
    private WriteSummary summary;

    private VortexWriter(
            WritableByteChannel channel, DType.Struct schema, WriteOptions options, List<EncodingEncoder> encodings,
            WriteRegistry extensionRegistry) {
        // A nullable struct layout carries a leading validity child (Rust's validate_children:
        // nfields + 1 children); the root layout written here has one child per column and no way
        // to mark a row null, so Rust refused every such file ("nchildren == expected").
        if (schema.nullable()) {
            throw new IllegalArgumentException("the root struct cannot be nullable: rows cannot be null");
        }
        // Field names need no check here: DType.Struct guarantees they are unique (the reference
        // writer's "StructLayout must have unique field names") and ColumnName certifies the name
        // policy (no control characters — NUL additionally aborts the reference toolchain's Arrow
        // FFI export).
        this.schema = schema;
        this.options = options;
        this.extensionRegistry = extensionRegistry;
        this.dtypeSerializer = new DTypeFbsSerializer(extensionRegistry);
        validateExtensions(schema);
        this.zonedLayout = options.enableZoneMaps() && editionHasZonedLayout(options.editions());
        // a segment's sum feeds only the legacy vortex.stats zone map
        this.segmentEncoder = new SegmentEncoder(options, encodings, schema.fieldNames(),
                options.enableZoneMaps() && !zonedLayout);
        this.sink = new SegmentSink(channel, segmentEncoder, options.executor());
        this.globalDict = new GlobalDictWriter(options, segmentEncoder, sink, zonedLayout, this::appendChunk);
        this.structColumns = new StructColumns(schema);
        this.zoneMaps = new ZoneMapWriter(structColumns.leafSchema(), options, zonedLayout, segmentEncoder, sink,
                structColumns.unzoned());
        this.fileStats = schema.fieldTypes().stream().map(FileStatsAccumulator::new).toList();
        this.colChunks = new LinkedHashMap<>();
        for (ColumnName name : structColumns.leafSchema().fieldNames()) {
            colChunks.put(name, new ArrayList<>());
        }
        this.structValidities = new LinkedHashMap<>();
        this.repartitioners = new LinkedHashMap<>();
        this.pieceSizes = new HashMap<>();
        this.constantRuns = new ConstantRunDetector();
        this.dictDetected = new HashSet<>();
        this.rowCount = 0;
        this.finishing = false;
        this.summary = null;
    }

    /// Whether the write may emit Rust's `vortex.zoned` layout, added in `core2026.08.0`: with the
    /// edition guard off (Rust's `disable_editions()` writes its latest layouts), or when the
    /// enabled core edition is that one or later.
    private static boolean editionHasZonedLayout(Map<EditionFamily, Edition> editions) {
        if (editions.isEmpty()) {
            return true;
        }
        Edition core = editions.get(EditionFamily.CORE);
        return core != null && Editions.ALL.indexOf(core) >= Editions.ALL.indexOf(Editions.CORE_2026_08_0);
    }

    /// Runs [ExtensionEncoder#validate(DType.Extension)] on every extension dtype in `dtype`, nested
    /// ones included, that has a registered encoder — Rust validates each extension dtype it builds.
    /// Also serializes each one's metadata once, so metadata no encoder can serialize fails here
    /// rather than when the file is closed, after its data is written.
    private void validateExtensions(DType dtype) {
        switch (dtype) {
            case DType.Extension ext -> {
                ExtensionId id = ext.extensionId();
                ExtensionEncoder encoder = extensionRegistry.lookup(id);
                if (encoder != null) {
                    encoder.validate(ext);
                } else if (id instanceof ExtensionId.WellKnown wellKnown) {
                    // written from its storage array; still held to Rust's rules for the id
                    wellKnown.validate(ext);
                }
                dtypeSerializer.metadataBytes(ext);
                checkEdition(id);
                validateExtensions(ext.storageDType());
            }
            case DType.Struct struct -> struct.fieldTypes().forEach(this::validateExtensions);
            case DType.List list -> validateExtensions(list.elementType());
            case DType.FixedSizeList list -> validateExtensions(list.elementType());
            case DType.Map map -> {
                validateExtensions(map.keyType());
                validateExtensions(map.valueType());
            }
            case DType.Union union -> union.variantTypes().forEach(this::validateExtensions);
            case DType.Null _, DType.Bool _, DType.Primitive _, DType.Decimal _, DType.Utf8 _,
                 DType.Binary _, DType.Variant _ -> {
                // no nested dtype
            }
        }
    }

    /// The edition guard for an extension dtype, as Rust's writer refuses a dtype outside its enabled
    /// editions: one that a declared edition lists ([Editions#owningEdition(ExtensionId)]) needs an
    /// enabled edition admitting it, so `vortex.duration` needs `unstable2026.10.0`. A dtype no
    /// declared edition lists is not gated (#548), and neither is anything with the guard off.
    private void checkEdition(ExtensionId id) {
        Map<EditionFamily, Edition> editions = options.editions();
        Optional<Edition> owning = Editions.owningEdition(id);
        if (editions.isEmpty() || owning.isEmpty()) {
            return;
        }
        for (Edition edition : editions.values()) {
            if (Editions.cumulativeDtypes(edition).contains(id)) {
                return;
            }
        }
        String configured = editions.values().stream().map(e -> e.id().toString()).sorted()
                .collect(Collectors.joining(", "));
        throw new VortexException(id.id() + " is outside the configured edition(s) [" + configured + "]; it joins "
                + owning.get().id() + " — enable that edition via WriteOptions.withEdition(...)");
    }

    /// Creates a [VortexWriter] using the default encoder set.
    ///
    /// @param channel the channel to write to
    /// @param schema  the struct schema for the file
    /// @param options write options
    /// @return a new writer
    public static VortexWriter create(WritableByteChannel channel, DType.Struct schema, WriteOptions options) {
        return new VortexWriter(channel, schema, options, SegmentEncoder.DEFAULT_CODECS, DEFAULT_EXTENSIONS);
    }

    /// Creates a [VortexWriter] with a custom encoder list.
    ///
    /// @param channel   the channel to write to
    /// @param schema    the struct schema for the file
    /// @param options   write options
    /// @param encodings custom encoder list
    /// @return a new writer
    public static VortexWriter create(WritableByteChannel channel, DType.Struct schema, WriteOptions options, List<EncodingEncoder> encodings) {
        // Custom encoding list: disable global dict — using DEFAULT_CODECS for values/codes behind the scenes
        // would violate the user's expectation that only their encoding list is used.
        return new VortexWriter(channel, schema, options.withGlobalDict(false), encodings, DEFAULT_EXTENSIONS);
    }

    /// Creates a [VortexWriter] with a custom [WriteRegistry].
    ///
    /// @param channel  the channel to write to
    /// @param schema   the struct schema for the file
    /// @param options  write options
    /// @param registry write registry supplying encoders and extensions
    /// @return a new writer
    public static VortexWriter create(WritableByteChannel channel, DType.Struct schema, WriteOptions options, WriteRegistry registry) {
        return new VortexWriter(channel, schema, options.withGlobalDict(false),
                List.copyOf(registry.encoderMap().values()), registry);
    }

    /// Counts rows for the length-consistency check in [#writeChunk]. Accepts the
    /// same shapes the writer takes plus pre-conversion [Collection]s
    /// from the extension-column auto-route path.
    private static long rowCountForValidation(ColumnName colName, Object data) {
        if (data instanceof Collection<?> coll) {
            return coll.size();
        }
        try {
            return RowCount.of(data);
        } catch (UnsupportedOperationException _) {
            throw new IllegalArgumentException(
                    "column '" + colName + "' has unsupported data type: "
                            + data.getClass().getSimpleName());
        }
    }

    /// Write one chunk via the typed [Chunk] builder. Each `.put` is validated
    /// against the writer's schema (name exists, array type matches dtype, boxed arrays for
    /// nullable columns); after the consumer returns, every schema column must have been
    /// supplied and all column arrays must share the same length.
    ///
    /// ```java
    /// writer.writeChunk(c -> c
    ///     .put(ColumnName.of("timestamp"), new long[]   {1_700_000_000_000L, 1_700_000_001_000L})
    ///     .put(ColumnName.of("symbol"),    new String[] {"AAPL", "AAPL"})
    ///     .put(ColumnName.of("price"),     new double[] {189.95, 190.10})
    ///     .put(ColumnName.of("volume"),    new Long[]   {100L, null}));  // boxed → nullable
    /// ```
    ///
    /// @param builder consumer that populates a [Chunk] with all schema columns
    /// @throws IOException if an I/O error occurs writing to the underlying channel
    public void writeChunk(Consumer<Chunk> builder) throws IOException {
        var impl = new ChunkImpl(schema);
        builder.accept(impl);
        writeChunk(impl.finish());
    }

    /// Write one chunk. Each column is encoded by the first registered encoder that accepts its dtype.
    ///
    /// A nullable column may be supplied as a boxed array (`Long[]`, `Integer[]`, `Double[]`,
    /// `Boolean[]`, …) with `null` marking absent rows; it routes through `MaskedEncoding` just like
    /// the builder form. Non-nullable columns take the raw primitive array (`long[]`, `int[]`, …).
    /// Decimal columns take `BigDecimal[]` (nulls allowed when nullable), each rescaled exactly to
    /// the column scale; a value that would round or overflow the precision is rejected.
    ///
    /// @param columns map from [ColumnName] to typed array data
    /// @throws IOException              if an I/O error occurs writing to the underlying channel
    /// @throws IllegalArgumentException if a schema column is missing from `columns`,
    ///         or if column arrays disagree on row count
    /// @throws IllegalStateException    if the writer is already finished
    public void writeChunk(Map<ColumnName, Object> columns) throws IOException {
        if (finishing) {
            // the trailer is written: more rows would land after it, outside the file
            throw new IllegalStateException("writer is finished");
        }
        // Adapt each column up front so the map entry point accepts the same shapes as the
        // builder: boxed nullable arrays (Long[], Integer[], …) become NullableData,
        // raw primitive arrays pass through. Done before the row-count check so length validation
        // and encoding both see the normalized carrier.
        Map<ColumnName, Object> adapted = new LinkedHashMap<>();
        for (int i = 0; i < schema.fieldNames().size(); i++) {
            ColumnName colName = schema.fieldNames().get(i);
            Object data = columns.get(colName);
            if (data == null) {
                throw new IllegalArgumentException("missing column: " + colName);
            }
            // Rust's import decides a batch's validity once: no null is all valid, no child (#856, #857)
            adapted.put(colName, NullableData.withoutAllValid(
                    ChunkImpl.validateAndAdapt(colName.value(), schema.fieldTypes().get(i), data)));
        }

        // Pre-validate row counts so a length mismatch is rejected with a clear error
        // before any data is serialized. Without this check, the writer would produce a
        // file whose column chunks claim different row counts — readable but logically
        // inconsistent.
        long expectedLen = -1L;
        ColumnName expectedFrom = null;
        for (int i = 0; i < schema.fieldNames().size(); i++) {
            ColumnName colName = schema.fieldNames().get(i);
            long len = rowCountForValidation(colName, adapted.get(colName));
            if (expectedLen < 0) {
                expectedLen = len;
                expectedFrom = colName;
            } else if (len != expectedLen) {
                throw new IllegalArgumentException(
                        "column '" + colName + "' has " + len + " rows but column '"
                                + expectedFrom + "' has " + expectedLen);
            }
        }

        rowCount += Math.max(expectedLen, 0);
        pieceSizes.clear();
        // Route extension columns first, so the columns' batches can be sized in parallel below.
        for (int i = 0; i < schema.fieldNames().size(); i++) {
            ColumnName colName = schema.fieldNames().get(i);
            DType colDtype = schema.fieldTypes().get(i);
            Object data = adapted.get(colName);

            // Auto-route extension columns: callers can pass List<LocalDate>, List<Instant>,
            // etc., and we route through the matching spec extension to produce the int[] /
            // long[] / byte[] storage array. The dtype stays as DType.Extension so
            // ExtEncoding wraps the storage child below — matches Rust's nested layout
            // (ExtEncoding → PrimitiveEncoding) and lets Registry skip its unwrap path.
            if (colDtype instanceof DType.Extension extDtype && data instanceof Collection<?> coll) {
                ExtensionEncoder impl = extensionRegistry.lookup(extDtype.extensionId());
                if (impl == null) {
                    // Without an encoder the Collection would reach the encoders unconverted and
                    // fail far from the cause; raw storage arrays still pass through.
                    throw new VortexException("column '" + colName + "': no extension encoder registered for "
                            + extDtype.extensionId() + "; register one or pass the storage array");
                }
                // converted after the batch's validity was resolved, so resolved here (#856, #857)
                data = NullableData.withoutAllValid(impl.encodeAll(extDtype, coll));
                adapted.put(colName, data);
            }

            // Sizing a string batch reads every string and was the caller thread's largest cost
            // of an import. Columns are independent, so the pool sizes them all at once.
            // A held column's batch may be released behind its run, which these sizes do not measure.
            if (zonedLayout && Repartitioner.supports(colDtype) && Repartitioner.sizeReadsValues(data)
                    && !globalDict.isCandidate(colName)
                    && (!holdsConstantRuns(colName) || constantRuns.isReleased(colName))) {
                // Only read the column's own Repartitioner: creating it here would change the order
                // flushRepartitioners writes the last chunks in.
                Repartitioner own = repartitioners.get(colName);
                long firstRow = own == null ? 0 : own.rows();
                Object batch = data;
                pieceSizes.put(colName, CompletableFuture.supplyAsync(
                        () -> Repartitioner.sizePieces(batch, RowCount.of(batch), firstRow), options.executor()));
            }
        }

        for (int i = 0; i < schema.fieldNames().size(); i++) {
            ColumnName colName = schema.fieldNames().get(i);
            DType colDtype = schema.fieldTypes().get(i);
            Object data = adapted.get(colName);

            fileStats.get(i).add(data, expectedLen);
            writeColumn(colName, colName, colDtype, data, true);
        }
    }

    /// Whether `key` goes through Rust's `ConstantStrategy`: only under `vortex.zoned`, whose targets
    /// are Rust's current writer (the legacy `vortex.stats` ones keep one chunk per batch).
    private boolean holdsConstantRuns(ColumnName key) {
        return zonedLayout && segmentEncoder.writesConstantRuns(key);
    }

    /// Writes one batch of `key`: a struct is split into its fields, each written as a column of its
    /// own, and its validity buffered; any other column is a leaf, written whole.
    ///
    /// @param column the top-level column `key` belongs to
    /// @param zoned  whether Rust zones this column: no struct above it is nullable
    private void writeColumn(ColumnName column, ColumnName key, DType dtype, Object data, boolean zoned)
            throws IOException {
        if (!StructColumns.isLayoutStruct(dtype)) {
            if (!holdsConstantRuns(key)) {
                writeLeaf(key, dtype, data, zoned);
                return;
            }
            for (Object batch : constantRuns.add(key, dtype, data)) {
                writeLeaf(key, dtype, batch, zoned);
            }
            return;
        }
        DType.Struct struct = (DType.Struct) dtype;
        StructData fields;
        if (data instanceof NullableData nullable) {
            fields = (StructData) nullable.values();
            boolean[] visible = nullable.validity();
            structValidities.computeIfAbsent(key, _ -> new StructValidity(column)).batches().add(visible);
            if (nullable.nullCount() > 0) {
                List<Object> normalized = new ArrayList<>(fields.fieldArrays().size());
                for (int i = 0; i < struct.fieldNames().size(); i++) {
                    normalized.add(StructColumns.normalize(struct.fieldTypes().get(i), fields.fieldArrays().get(i), visible));
                }
                fields = new StructData(normalized);
            }
        } else {
            fields = (StructData) data;
            if (struct.nullable()) {
                boolean[] allValid = new boolean[RowCount.of(data)];
                Arrays.fill(allValid, true);
                structValidities.computeIfAbsent(key, _ -> new StructValidity(column)).batches().add(allValid);
            }
        }
        for (int i = 0; i < struct.fieldNames().size(); i++) {
            writeColumn(column, StructColumns.fieldKey(key, struct.fieldNames().get(i)), struct.fieldTypes().get(i),
                    fields.fieldArrays().get(i), zoned && !struct.nullable());
        }
    }

    /// Writes one batch of a leaf column through its zone map, dictionary and chunks: Rust's
    /// pipeline below `ConstantStrategy`.
    private void writeLeaf(ColumnName key, DType dtype, Object data, boolean zoned) throws IOException {
        if (zoned) {
            zoneMaps.add(key, dtype, data);
        }
        if (dictDetected.add(key)) {
            globalDict.detect(key, dtype, data);
        }
        if (globalDict.isCandidate(key)) {
            globalDict.ingest(key, dtype, data);
        } else {
            appendChunk(key, dtype, data);
        }
    }

    /// Writes each column still held by [ConstantRunDetector]: a constant one as its single
    /// `vortex.constant` chunk, a flat layout of its own; one that never got a row through its
    /// normal pipeline, as before.
    private void flushConstantRuns() throws IOException {
        for (Map.Entry<ColumnName, ConstantRunDetector.Run> e : constantRuns.held().entrySet()) {
            ColumnName key = e.getKey();
            ConstantRunDetector.Run run = e.getValue();
            if (run.rows() == 0) {
                writeLeaf(key, columnDtype(key), run.first(), !structColumns.unzoned().contains(key));
            } else {
                colChunks.get(key).add(new ChunkRef(sink.writeConstant(key, run.scalar()), run.rows()));
            }
        }
    }

    /// Writes each nullable struct's validity as one segment, a flat bool child of its layout.
    private Map<ColumnName, ChunkRef> flushStructValidities() throws IOException {
        Map<ColumnName, ChunkRef> written = new LinkedHashMap<>();
        for (Map.Entry<ColumnName, StructValidity> e : structValidities.entrySet()) {
            boolean[] all = e.getValue().concat();
            written.put(e.getKey(), new ChunkRef(
                    sink.write(e.getValue().column(), DTypes.BOOL, all, null, Set.of()), all.length));
        }
        return written;
    }

    /// Hands one batch of a column to its [Repartitioner], writing every chunk it completes; a
    /// column whose carriers cannot be coalesced is written one chunk per batch.
    private void appendChunk(ColumnName colName, DType colDtype, Object data) throws IOException {
        // The legacy vortex.stats zone map is one zone per chunk, so its targets keep batch chunks.
        if (!zonedLayout || !Repartitioner.supports(colDtype)) {
            writeDataChunk(colName, colDtype, data);
            return;
        }
        Repartitioner repartitioner = repartitioners.computeIfAbsent(colName, _ -> new Repartitioner(colDtype));
        CompletableFuture<long[]> sizes = pieceSizes.remove(colName);
        for (Object chunk : repartitioner.add(data, RowCount.of(data), sizes != null ? sizes.join() : null)) {
            writeDataChunk(colName, colDtype, chunk);
        }
    }

    private void writeDataChunk(ColumnName colName, DType colDtype, Object data) throws IOException {
        long rowCount = RowCount.of(data);
        int segIdx = writeSegment(colName, colDtype, data, segmentEncoder.columnEncoder(colName));
        colChunks.get(colName).add(new ChunkRef(segIdx, rowCount));
    }

    /// Writes every column's pending rows as its last chunk or chunks.
    private void flushRepartitioners() throws IOException {
        for (Map.Entry<ColumnName, Repartitioner> e : repartitioners.entrySet()) {
            for (Object last : e.getValue().finish()) {
                writeDataChunk(e.getKey(), columnDtype(e.getKey()), last);
            }
        }
    }

    /// Completes the file — the last chunks, zone maps, footer and trailer — and returns what it
    /// holds, as Rust's `VortexWriter::finish` does. Later calls return the same summary; the
    /// writer then takes no more chunks.
    ///
    /// ```java
    /// WriteSummary summary;
    /// try (VortexWriter writer = VortexWriter.create(channel, schema, WriteOptions.defaults())) {
    ///     writer.writeChunk(columns);
    ///     summary = writer.finish();
    /// }
    /// ```
    ///
    /// @return the file's size, row count and per-column sizes and statistics
    /// @throws IOException          if an I/O error occurs writing to the underlying channel
    /// @throws IllegalStateException if an earlier call failed: the file is incomplete
    public WriteSummary finish() throws IOException {
        if (summary != null) {
            return summary;
        }
        if (finishing) {
            // writing the footer again would append a second one after the partial first
            throw new IllegalStateException("an earlier finish failed; the file is incomplete");
        }
        finishing = true;
        // first: a column that never got a row still goes through its repartitioner
        flushConstantRuns();
        flushRepartitioners();
        Map<ColumnName, ChunkRef> validities = flushStructValidities();
        globalDict.flush();
        zoneMaps.flush(colChunks, globalDict.written());
        // the zoned layout: Rust's "vortex.zoned" when the edition has it, else the legacy
        // "vortex.stats" alias every reader accepts
        LayoutId zoned = LayoutId.STATS;
        if (zonedLayout) {
            zoned = LayoutId.ZONED;
        }
        long fileSize = sink.finish(zoned, dtypeSerializer.buildDType(schema),
                LayoutTree.build(schema, rowCount, colChunks, validities, globalDict.written(), zoneMaps.written()), fileStats);
        Map<ColumnName, Long> sizes = new LinkedHashMap<>();
        sink.columnSizes().forEach((column, bytes) -> sizes.merge(structColumns.owner(column), bytes, Long::sum));
        Map<ColumnName, WriteSummary.Column> columns = new LinkedHashMap<>();
        for (int i = 0; i < schema.fieldNames().size(); i++) {
            ColumnName name = schema.fieldNames().get(i);
            columns.put(name, new WriteSummary.Column(sizes.getOrDefault(name, 0L), fileStats.get(i).arrayStats()));
        }
        summary = new WriteSummary(fileSize, rowCount, columns);
        return summary;
    }

    /// Finishes the file unless [#finish()] already did.
    ///
    /// @throws IOException if an I/O error occurs writing to the underlying channel
    @Override
    public void close() throws IOException {
        finish();
    }

    private int writeSegment(ColumnName column, DType dtype, Object data, EncodingEncoder encodingOverride)
            throws IOException {
        return sink.write(column, dtype, data, encodingOverride, Set.of());
    }

    private DType columnDtype(ColumnName colName) {
        DType.Struct leaves = structColumns.leafSchema();
        return leaves.fieldTypes().get(leaves.fieldNames().indexOf(colName));
    }

    /// A nullable struct's validity batches so far, and the top-level column its bytes count towards.
    private record StructValidity(ColumnName column, List<boolean[]> batches) {
        StructValidity(ColumnName column) {
            this(column, new ArrayList<>());
        }

        boolean[] concat() {
            int rows = 0;
            for (boolean[] batch : batches) {
                rows += batch.length;
            }
            boolean[] all = new boolean[rows];
            int at = 0;
            for (boolean[] batch : batches) {
                System.arraycopy(batch, 0, all, at, batch.length);
                at += batch.length;
            }
            return all;
        }
    }

    /// One written chunk of a column: its segment and row count.
    record ChunkRef(int segIdx, long rowCount) {
    }
}

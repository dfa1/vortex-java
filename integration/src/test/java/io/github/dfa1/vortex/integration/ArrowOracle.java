package io.github.dfa1.vortex.integration;

import dev.vortex.api.DataSource;
import dev.vortex.api.Expression;
import dev.vortex.api.Partition;
import dev.vortex.api.Scan;
import dev.vortex.api.ScanOptions.SelectionMode;
import dev.vortex.api.Session;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.arrow.ArrowExport;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimeUnitMetadata;
import io.github.dfa1.vortex.core.model.TimestampMetadata;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanLimit;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.compute.Predicate;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BaseIntVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.apache.arrow.vector.util.Text;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// Reads one file two ways — vortex-java through its Arrow export (#729), vortex-jni through its own
/// Arrow output — and asserts the two streams agree: the schema field for field, then every row
/// value by value. vortex-jni stays the correctness oracle; Arrow is only the format both sides are
/// compared in, so a test that wants to know whether vortex-java reads a file the way Rust does says
/// so once, as a [ScanOptions], instead of keeping its own `readJava`/`readJni` pair with its own
/// normalization of `Text`, nulls and ordering. Comparing the schemas too checks types and
/// nullability, which a value-only helper misses.
///
/// The scan is described in vortex-java's vocabulary and translated to vortex-jni's: the projection
/// and the [ScanFilter] both reach it as the equivalent expression, the row range and the selection as their own. A filter, a literal or a column
/// dtype vortex-jni has no equivalent for fails here rather than quietly comparing something else.
/// vortex-jni takes no limit of its own — the bundled version refuses a scan with both a filter and a
/// limit — so the rows past a [ScanLimit] are cut here, which is what Rust's ordered scan does.
///
/// Rows are compared as they stream, a row at a time, so a big file is never held in memory twice.
/// A value becomes a plain object first: a string a `String`, binary hex, a nested value recursively,
/// and a NaN a value equal to every other NaN, so a NaN column compares by value instead of failing
/// on `Double.equals`.
///
/// The export covers the dtypes [ArrowExport] maps, which is every dtype but a union (Rust exports
/// none either). A column outside it fails at the `ArrowExport.reader` call,
/// loudly; such a test keeps reading through the per-row array API.
final class ArrowOracle {

    /// vortex-jni's session is a native pointer with no documented thread safety, and test classes
    /// run concurrently one per thread: one session per thread, where every class used to hold its
    /// own static one.
    private static final ThreadLocal<Session> SESSIONS = ThreadLocal.withInitial(Session::create);

    /// vortex-jni's Arrow allocator, shared: an Arrow `RootAllocator` is thread-safe, and a thread
    /// closes every stream it opens before opening the next.
    private static final BufferAllocator JNI_ALLOCATOR = ArrowAllocation.rootAllocator();

    /// Stands in for a NaN, so a NaN cell equals the NaN on the other side instead of failing. Its
    /// own type, so nothing a column can hold compares equal to it.
    private static final Object NAN = new Object() {

        @Override
        public String toString() {
            return "NaN";
        }
    };

    static {
        NativeLoader.loadJni();
    }

    private ArrowOracle() {
    }

    /// Asserts vortex-java's Arrow export and vortex-jni's own Arrow output read `file` the same way
    /// under `options`: the same Arrow schema, and the same rows.
    ///
    /// @param file    the Vortex file both readers open
    /// @param options the scan to run on both, projected, filtered and limited alike
    /// @return how many rows both scans returned, so a caller can pin the count: two readers that
    ///         both come up empty agree too, which only a row count catches
    /// @throws IOException if either scan fails
    static long assertSameRead(Path file, ScanOptions options) throws IOException {
        long limit = options.limit().map(ScanLimit::rows).orElse(Long.MAX_VALUE);
        try (VortexReader reader = VortexReader.open(file);
             BufferAllocator allocator = new RootAllocator();
             Scan jniScan = jniScan(file, options, (DType.Struct) reader.dtype());
             // vortex-java's export first: an Arrow Java extension type it exports (arrow.uuid's
             // UuidType) registers itself as its class loads, and the C Data import of vortex-jni's
             // schema below gives that type only once it is registered, else the bare storage
             ArrowRows java = new ArrowRows(
                     List.of(ArrowExport.reader(reader, options, allocator)).iterator(), Long.MAX_VALUE)) {
            // vortex-jni's schema comes from the scan, not from a partition: a scan whose filter
            // matches no row returns no partition at all, and so no Arrow stream to read one from.
            // It has to be asked before the scan is iterated.
            Schema expected = jniScan.arrowSchema(JNI_ALLOCATOR);
            try (ArrowRows jni = new ArrowRows(jniPartitions(jniScan), limit)) {
                // Given: the same scan through both readers
                // When: their Arrow schemas
                assertThat(java.schema().getFields()).as("the Arrow schema vortex-java exports")
                        .isEqualTo(expected.getFields());
                // Then: the same rows
                return assertSameRows(java, jni);
            }
        }
    }

    /// Asserts vortex-java's export to a caller's `target` schema (#842) reads `file` as vortex-jni's
    /// own Arrow output does: the same rows, value by value, a dictionary-encoded column through its
    /// dictionary. vortex-jni has no target export, so its default output is the reference, and only
    /// targets that keep a value's plain form (a string a string, a list a list) compare.
    ///
    /// @param file    the Vortex file both readers open
    /// @param options the scan to run on both
    /// @param target  vortex-java's target, one field per projected column
    /// @return how many rows both scans returned
    /// @throws IOException if either scan fails
    static long assertSameReadAs(Path file, ScanOptions options, Schema target) throws IOException {
        try (VortexReader reader = VortexReader.open(file);
             BufferAllocator allocator = new RootAllocator();
             Scan jniScan = jniScan(file, options, (DType.Struct) reader.dtype());
             ArrowRows java = new ArrowRows(
                     List.of(ArrowExport.reader(reader, options, target, allocator)).iterator(), Long.MAX_VALUE);
             ArrowRows jni = new ArrowRows(jniPartitions(jniScan), Long.MAX_VALUE)) {
            List<ArrowType> types = new ArrayList<>();
            for (Field field : java.schema().getFields()) {
                types.add(field.getDictionary() == null ? field.getType() : field.getDictionary().getIndexType());
            }
            List<ArrowType> expected = new ArrayList<>();
            for (Field field : target.getFields()) {
                expected.add(field.getDictionary() == null ? field.getType() : field.getDictionary().getIndexType());
            }
            assertThat(types).as("the Arrow types vortex-java exports").isEqualTo(expected);
            return assertSameRows(java, jni);
        }
    }

    /// Asserts two files hold the same data: both read through vortex-java's Arrow export give the
    /// same Arrow schema and the same rows. What the write-parity oracle uses to compare the file
    /// vortex-jni wrote with the one vortex-java wrote from the same Arrow input (#840).
    ///
    /// @param expected the reference file
    /// @param actual   the file under test
    /// @return how many rows both files hold
    /// @throws IOException if either scan fails
    static long assertSameContent(Path expected, Path actual) throws IOException {
        try (VortexReader expectedReader = VortexReader.open(expected);
             VortexReader actualReader = VortexReader.open(actual);
             BufferAllocator allocator = new RootAllocator();
             ArrowRows want = new ArrowRows(
                     List.of(ArrowExport.reader(expectedReader, ScanOptions.all(), allocator)).iterator(), Long.MAX_VALUE);
             ArrowRows got = new ArrowRows(
                     List.of(ArrowExport.reader(actualReader, ScanOptions.all(), allocator)).iterator(), Long.MAX_VALUE)) {
            assertThat(got.schema().getFields()).as("the Arrow schema of %s", actual.getFileName())
                    .isEqualTo(want.schema().getFields());
            return assertSameRows(got, want);
        }
    }

    /// Row by row, failing on the first row that differs with the column named, rather than
    /// AssertJ's dump of every row.
    ///
    /// @return how many rows both scans had
    private static long assertSameRows(ArrowRows java, ArrowRows jni) throws IOException {
        List<String> columns = java.schema().getFields().stream().map(Field::getName).toList();
        long row = 0;
        while (java.hasNext() || jni.hasNext()) {
            if (!java.hasNext()) {
                fail("row %d: vortex-java's scan ended, vortex-jni's has more", row);
            }
            if (!jni.hasNext()) {
                fail("row %d: vortex-jni's scan ended, vortex-java's has more", row);
            }
            List<Object> result = java.next();
            List<Object> expected = jni.next();
            if (!result.equals(expected)) {
                for (int c = 0; c < columns.size(); c++) {
                    assertThat(result.get(c)).as("row %d, column %s", row, columns.get(c))
                            .isEqualTo(expected.get(c));
                }
            }
            row++;
        }
        return row;
    }

    /// The file scanned through vortex-jni: the same projection and the same filter, in file order.
    private static Scan jniScan(Path file, ScanOptions options, DType.Struct dtype) {
        var builder = dev.vortex.api.ScanOptions.builder();
        if (options.hasProjection()) {
            builder.projection(Expression.select(columnNames(options), Expression.root()));
        }
        options.filter().ifPresent(filter -> builder.filter(jniFilter(filter, dtype)));
        options.rowRange().ifPresent(range -> builder.rowRangeBegin(range.begin()).rowRangeEnd(range.end()));
        options.selection().ifPresent(selection -> builder.selectionIndices(selection.rows())
                .selectionMode(selection.isInclude() ? SelectionMode.INCLUDE : SelectionMode.EXCLUDE));
        return DataSource.open(SESSIONS.get(), file.toAbsolutePath().toUri().toString())
                .scan(JniScans.ordered(builder.build()));
    }

    private static String[] columnNames(ScanOptions options) {
        return options.columns().stream().map(ColumnName::value).toArray(String[]::new);
    }

    /// vortex-jni's partitions in order, each its own Arrow stream; a local file scans as one.
    private static Iterator<ArrowReader> jniPartitions(Scan scan) {
        return new Iterator<>() {

            @Override
            public boolean hasNext() {
                return scan.hasNext();
            }

            @Override
            public ArrowReader next() {
                Partition partition = scan.next();
                return partition.scanArrow(JNI_ALLOCATOR);
            }
        };
    }

    /// The same filter in vortex-jni's expression vocabulary, over the file's own dtypes: a literal
    /// is only as good as the column it compares against, so the dtype picks the factory.
    private static Expression jniFilter(ScanFilter filter, DType.Struct dtype) {
        return switch (filter) {
            case ScanFilter.And and -> Expression.and(and.filters().stream()
                    .map(sub -> jniFilter(sub, dtype))
                    .toArray(Expression[]::new));
            case ScanFilter.Column column -> jniPredicate(column.column(), column.predicate(), dtype);
        };
    }

    private static Expression jniPredicate(ColumnName column, Predicate predicate, DType.Struct dtype) {
        Expression field = Expression.column(column.value());
        DType type = dtype.field(column);
        return switch (predicate) {
            case Predicate.Eq p -> compare(Expression.BinaryOp.EQ, field, p.value(), type);
            case Predicate.Neq p -> compare(Expression.BinaryOp.NOT_EQ, field, p.value(), type);
            case Predicate.Gt p -> compare(Expression.BinaryOp.GT, field, p.value(), type);
            case Predicate.Gte p -> compare(Expression.BinaryOp.GTE, field, p.value(), type);
            case Predicate.Lt p -> compare(Expression.BinaryOp.LT, field, p.value(), type);
            case Predicate.Lte p -> compare(Expression.BinaryOp.LTE, field, p.value(), type);
            // a Between is inclusive at both ends, and between's flags say strict
            case Predicate.Between p -> Expression.between(field, literal(p.lo(), type), literal(p.hi(), type),
                    false, false);
            case Predicate.IsNull _ -> Expression.isNull(field);
            case Predicate.IsNotNull _ -> Expression.isNotNull(field);
            case Predicate.And p -> Expression.and(jniPredicate(column, p.left(), dtype),
                    jniPredicate(column, p.right(), dtype));
            case Predicate.Or p -> Expression.or(jniPredicate(column, p.left(), dtype),
                    jniPredicate(column, p.right(), dtype));
        };
    }

    private static Expression compare(Expression.BinaryOp op, Expression field, Object value, DType type) {
        return Expression.binary(op, field, literal(value, type));
    }

    /// The filter's value as a vortex-jni literal of the column's own dtype.
    ///
    /// A literal built from the value alone would carry the value's type, and Rust would either
    /// refuse it or compare it against the column's raw storage, which is a different comparison. So
    /// the dtype picks the factory (#831): an unsigned integer, an F16, a decimal and each temporal
    /// extension have one of their own. A temporal value is what vortex-java's [ScanFilter] takes, the
    /// raw storage number in the column's unit; a decimal value is a [BigDecimal] at most as precise as
    /// the column's scale. Any other dtype fails here, loudly, naming it.
    private static Expression literal(Object value, DType type) {
        return switch (type) {
            case DType.Primitive p -> switch (p.ptype()) {
                case U8 -> Expression.literalU8(((Number) value).intValue());
                case U16 -> Expression.literalU16(((Number) value).intValue());
                case U32 -> Expression.literalU32(((Number) value).longValue());
                case U64 -> Expression.literalU64(((Number) value).longValue());
                case F16 -> Expression.literalF16(((Number) value).floatValue());
                case I8, I16, I32, I64, F32, F64 -> scalarLiteral(value);
            };
            case DType.Bool _, DType.Utf8 _, DType.Binary _ -> scalarLiteral(value);
            case DType.Decimal d -> Expression.literalDecimal(
                    decimal(value).setScale(d.scale(), RoundingMode.UNNECESSARY).unscaledValue(),
                    d.precision(), d.scale());
            case DType.Extension e when value instanceof java.util.UUID uuid -> Expression.literal(uuid);
            case DType.Extension e -> temporalLiteral(((Number) value).longValue(), e);
            default -> throw new IllegalArgumentException("no vortex-jni literal for a filter on a " + type + " column");
        };
    }

    private static Expression scalarLiteral(Object value) {
        return switch (value) {
            case Boolean b -> Expression.literal(b);
            case Byte b -> Expression.literal(b);
            case Short s -> Expression.literal(s);
            case Integer i -> Expression.literal(i);
            case Long l -> Expression.literal(l);
            case Float f -> Expression.literal(f);
            case Double d -> Expression.literal(d);
            case String s -> Expression.literal(s);
            case byte[] bytes -> Expression.literal(bytes);
            default -> throw new IllegalArgumentException("no vortex-jni literal for a filter value of " + value);
        };
    }

    private static BigDecimal decimal(Object value) {
        return switch (value) {
            case BigDecimal d -> d;
            case BigInteger b -> new BigDecimal(b);
            case Byte _, Short _, Integer _, Long _ -> BigDecimal.valueOf(((Number) value).longValue());
            default -> throw new IllegalArgumentException("no vortex-jni decimal literal for a filter value of " + value);
        };
    }

    /// A `vortex.date`, `vortex.time` or `vortex.timestamp` literal in the column's unit (and zone).
    private static Expression temporalLiteral(long value, DType.Extension type) {
        if (ExtensionId.VORTEX_DATE.equals(type.extensionId()) && type.metadata() instanceof TimeUnitMetadata(TimeUnit unit)) {
            return Expression.literalDate(value, jniUnit(unit));
        }
        if (ExtensionId.VORTEX_TIME.equals(type.extensionId()) && type.metadata() instanceof TimeUnitMetadata(TimeUnit unit)) {
            return Expression.literalTime(value, jniUnit(unit));
        }
        if (ExtensionId.VORTEX_TIMESTAMP.equals(type.extensionId()) && type.metadata() instanceof TimestampMetadata(TimeUnit unit, String zone)) {
            return Expression.literalTimestamp(value, jniUnit(unit), zone);
        }
        throw new IllegalArgumentException("no vortex-jni literal for a filter on a " + type + " column");
    }

    private static Expression.TimeUnit jniUnit(TimeUnit unit) {
        return switch (unit) {
            case Nanoseconds -> Expression.TimeUnit.NANOSECONDS;
            case Microseconds -> Expression.TimeUnit.MICROSECONDS;
            case Milliseconds -> Expression.TimeUnit.MILLISECONDS;
            case Seconds -> Expression.TimeUnit.SECONDS;
            case Days -> Expression.TimeUnit.DAYS;
        };
    }

    /// One cell as a plain value: a null as `null`, a string as `String`, binary as hex, a nested
    /// value recursively, and a NaN as [NAN].
    private static Object value(FieldVector vector, int row) {
        if (vector.isNull(row)) {
            return null;
        }
        return normalize(vector.getObject(row));
    }

    private static Object normalize(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Text text) {
            return text.toString();
        }
        if (raw instanceof byte[] bytes) {
            return HexFormat.of().formatHex(bytes);
        }
        if (raw instanceof Double d) {
            return Double.isNaN(d) ? NAN : d;
        }
        if (raw instanceof Float f) {
            return Float.isNaN(f) ? NAN : f;
        }
        if (raw instanceof List<?> list) {
            return list.stream().map(ArrowOracle::normalize).toList();
        }
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((key, item) -> out.put(String.valueOf(key), normalize(item)));
            return out;
        }
        return raw;
    }

    /// One side's Arrow stream as a row sequence, cutting the rows past its cap. It owns the streams
    /// it hands out and closes every one of them, exhausted or not, when it closes.
    ///
    /// Only vortex-jni's side is cut: its scan takes no limit of its own, while vortex-java's already
    /// stops at its [ScanLimit], and cutting both would hide a limit vortex-java did not honor.
    private static final class ArrowRows implements AutoCloseable {

        private final Iterator<ArrowReader> readers;
        private final long limit;
        private Schema schema;
        private ArrowReader reader;
        private FieldVector[] vectors;
        private int rowCount;
        private long produced;
        private int index;
        private boolean loaded;

        ArrowRows(Iterator<ArrowReader> readers, long limit) {
            this.readers = readers;
            this.limit = limit;
        }

        /// The side's Arrow schema, pulling its first batch: even an empty scan has one.
        ///
        /// @return the schema of the side's streams
        /// @throws IOException if the first batch cannot be read
        Schema schema() throws IOException {
            if (schema == null) {
                advance();
            }
            if (schema == null) {
                throw new IllegalStateException("the scan returned no Arrow stream");
            }
            return schema;
        }

        /// Whether another row is available: the scan has more, and the limit is not reached.
        ///
        /// @return whether [#next()] has a row to give
        /// @throws IOException if the next batch cannot be read
        boolean hasNext() throws IOException {
            if (produced >= limit) {
                return false;
            }
            if (!loaded && !advance()) {
                return false;
            }
            return index < rowCount;
        }

        /// The next row, in the schema's field order. Call only after [#hasNext()].
        ///
        /// @return the row's values
        List<Object> next() throws IOException {
            List<Object> row = new ArrayList<>(vectors.length);
            for (FieldVector vector : vectors) {
                DictionaryEncoding encoding = vector.getField().getDictionary();
                if (encoding == null || vector.isNull(index)) {
                    row.add(value(vector, index));
                } else {
                    // a dictionary-encoded column reads as the value its index points at
                    FieldVector values = reader.getDictionaryVectors().get(encoding.getId()).getVector();
                    row.add(value(values, Math.toIntExact(((BaseIntVector) vector).getValueAsLong(index))));
                }
            }
            index++;
            produced++;
            if (index >= rowCount) {
                loaded = false;
                index = 0;
            }
            return row;
        }

        @Override
        public void close() throws IOException {
            closeReader();
        }

        /// Loads the next batch with rows, moving to the next stream when one runs out.
        ///
        /// @return whether a batch is in hand
        private boolean advance() throws IOException {
            while (true) {
                if (reader == null) {
                    if (!readers.hasNext()) {
                        return false;
                    }
                    reader = readers.next();
                    Schema stream = reader.getVectorSchemaRoot().getSchema();
                    if (schema == null) {
                        schema = stream;
                    } else if (!stream.equals(schema)) {
                        // a row is read in the stream's own field order, so a side whose partitions
                        // disagree would compare its columns past each other
                        throw new IllegalStateException("the Arrow stream changed schema between partitions: "
                                + schema.getFields() + " then " + stream.getFields());
                    }
                }
                if (!reader.loadNextBatch()) {
                    closeReader();
                    continue;
                }
                VectorSchemaRoot root = reader.getVectorSchemaRoot();
                if (root.getRowCount() == 0) {
                    continue;
                }
                // by name, so a batch whose vectors come in another order still resolves
                List<Field> fields = schema.getFields();
                vectors = new FieldVector[fields.size()];
                for (int i = 0; i < fields.size(); i++) {
                    vectors[i] = root.getVector(fields.get(i).getName());
                }
                rowCount = root.getRowCount();
                loaded = true;
                index = 0;
                return true;
            }
        }

        private void closeReader() throws IOException {
            if (reader != null) {
                reader.close();
                reader = null;
            }
            vectors = null;
            loaded = false;
            index = 0;
        }
    }
}

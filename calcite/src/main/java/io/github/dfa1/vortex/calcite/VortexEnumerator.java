package io.github.dfa1.vortex.calcite;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanIterator;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.reader.array.Array;
import io.github.dfa1.vortex.reader.array.BoolArray;
import io.github.dfa1.vortex.reader.array.ByteArray;
import io.github.dfa1.vortex.reader.array.DecimalArray;
import io.github.dfa1.vortex.reader.array.DoubleArray;
import io.github.dfa1.vortex.reader.array.Float16Array;
import io.github.dfa1.vortex.reader.array.FixedSizeListArray;
import io.github.dfa1.vortex.reader.array.FloatArray;
import io.github.dfa1.vortex.reader.array.IntArray;
import io.github.dfa1.vortex.reader.array.ListArray;
import io.github.dfa1.vortex.reader.array.ListViewArray;
import io.github.dfa1.vortex.reader.array.LongArray;
import io.github.dfa1.vortex.reader.array.MaskedArray;
import io.github.dfa1.vortex.reader.array.ShortArray;
import io.github.dfa1.vortex.reader.array.StructArray;
import io.github.dfa1.vortex.reader.array.VarBinArray;
import io.github.dfa1.vortex.reader.compute.Compute;
import io.github.dfa1.vortex.reader.compute.RowSelection;
import io.github.dfa1.vortex.reader.extension.DateExtensionDecoder;
import io.github.dfa1.vortex.reader.extension.TimeExtensionDecoder;
import io.github.dfa1.vortex.reader.extension.TimestampExtensionDecoder;
import io.github.dfa1.vortex.reader.extension.UuidExtensionDecoder;
import org.apache.calcite.avatica.util.ByteString;
import org.apache.calcite.linq4j.Enumerator;

import java.math.BigDecimal;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/// Streaming [Enumerator] over a Vortex scan: advances chunk by chunk, decoding each requested
/// column once per chunk and materializing one `Object[]` row per [#moveNext()]. Rows are not
/// retained, so the working set stays at one chunk rather than the whole result.
final class VortexEnumerator implements Enumerator<Object[]> {

    private final AtomicLong chunksScannedLastQuery;
    private final ColumnName[] names;
    private final DType[] types;
    /// Per output column, its temporal conversion or `null`: resolved once, not per row.
    private final Temporal[] temporals;
    /// The row test per chunk of the exact filter, or `null`: one per scan, so a shared dictionary is
    /// evaluated once.
    private final Function<Chunk, RowSelection> matcher;
    private final VortexReader reader;
    private final ScanOptions scanOptions;
    private ScanIterator scan;
    private Chunk chunk;
    private RowSelection rowMatcher;
    private Object[] columns;
    private long rowInChunk;
    private long currentRow;
    private long chunkRows;
    private Object[] current;

    /// @param file                   the Vortex file to scan
    /// @param chunksScannedLastQuery counter reset to zero here and incremented per decoded chunk,
    ///                               so [VortexTable#chunksScannedLastQuery()] reports this scan
    /// @param options                the scan options (projection plus any pushed [io.github.dfa1.vortex.reader.ScanFilter])
    /// @param names                  output column names, in emission order
    /// @param types                  output column dtypes, parallel to `names`
    /// @param exactFilter            a predicate [VortexTable#scan(DataContext, java.util.List, int[])]
    ///                               removed from Calcite's own re-check list, enforced here row-by-row
    ///                               via [Compute#matcher(ScanFilter)] so the result stays
    ///                               exact — or `null` when every pushed predicate is still Calcite's to
    ///                               re-check
    VortexEnumerator(Path file, AtomicLong chunksScannedLastQuery, ScanOptions options, ColumnName[] names, DType[] types, ScanFilter exactFilter) {
        this.chunksScannedLastQuery = chunksScannedLastQuery;
        this.names = names;
        this.types = types;
        this.temporals = new Temporal[types.length];
        for (int c = 0; c < types.length; c++) {
            temporals[c] = Temporal.of(types[c]);
        }
        this.matcher = exactFilter == null ? null : Compute.matcher(exactFilter);
        chunksScannedLastQuery.set(0);
        this.reader = open(file);
        this.scanOptions = options;
    }

    private VortexReader open(Path file) {
        try {
            return VortexReader.open(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Object[] current() {
        return current;
    }

    @Override
    public boolean moveNext() {
        if (!advance()) {
            return false;
        }
        current = row();
        return true;
    }

    /// Moves to the next row the filter keeps without building it, so a caller that needs only a
    /// few of its columns ([#column(int)]) does not box the rest.
    ///
    /// @return `false` when the scan is exhausted
    boolean advance() {
        while (!advanceInChunk()) {
            if (!nextChunk()) {
                return false;
            }
        }
        return true;
    }

    /// Moves to the next row the filter keeps in the current chunk.
    ///
    /// @return `false` at the end of the chunk, or before the first [#nextChunk()]
    private boolean advanceInChunk() {
        if (chunk == null || rowInChunk >= chunkRows) {
            return false;
        }
        // the selection jumps to its next row, past whole words of rows a filter bitmap rejects
        long row = rowMatcher == null ? rowInChunk : rowMatcher.nextSelected(rowInChunk);
        if (row < 0) {
            rowInChunk = chunkRows;
            return false;
        }
        currentRow = row;
        rowInChunk = row + 1;
        return true;
    }

    /// Closes the current chunk and decodes the next one the scan keeps.
    ///
    /// @return `false` when the scan is exhausted
    boolean nextChunk() {
        if (scan == null) {
            this.scan = reader.scan(this.scanOptions);
        }
        if (chunk != null) {
            chunk.close();
            chunk = null;
        }
        if (!scan.hasNext()) {
            return false;
        }
        chunk = scan.next();
        chunksScannedLastQuery.incrementAndGet();
        chunkRows = chunk.rowCount();
        rowInChunk = 0;
        rowMatcher = matcher == null ? null : matcher.apply(chunk);
        // read on first use: a top-N reads only its sort keys for most rows, and the chunk then
        // decodes only those columns
        columns = new Object[names.length];
        return true;
    }

    /// The number of rows of the current chunk, before the filter.
    long chunkRowCount() {
        return chunkRows;
    }

    /// The rows of the current chunk the filter keeps, or `null` when there is no filter and every
    /// row is kept.
    RowSelection selection() {
        return rowMatcher;
    }

    /// Column `c` of the row [#advance()] moved to.
    Object column(int c) {
        return column(c, currentRow);
    }

    /// Column `c` of the current chunk as decoded, read on first use.
    Object array(int c) {
        Object array = columns[c];
        if (array == null) {
            array = chunk.column(names[c]);
            columns[c] = array;
        }
        return array;
    }

    /// Column `c` of row `r` of the current chunk.
    Object column(int c, long r) {
        Object array = array(c);
        Temporal temporal = temporals[c];
        return temporal == null ? value(array, types[c], r) : temporal.read(array, r);
    }

    /// Every column of the row [#advance()] moved to.
    Object[] row() {
        Object[] row = new Object[names.length];
        for (int c = 0; c < names.length; c++) {
            row[c] = column(c);
        }
        return row;
    }

    @Override
    public void reset() {
        throw new UnsupportedOperationException("VortexEnumerator does not support reset");
    }

    @Override
    public void close() {
        try {
            if (chunk != null) {
                chunk.close();
            }
        } finally {
            scan.close();
            reader.close();
        }
    }

    private static Object value(Object array, DType type, long r) {
        // A nullable column decodes to a MaskedArray wrapping the payload plus a validity mask;
        // emit SQL NULL for an invalid row, otherwise read the row from the inner payload array.
        if (array instanceof MaskedArray masked) {
            return masked.isValid(r) ? value(masked.inner(), type, r) : null;
        }
        return switch (type) {
            case DType.Primitive p -> switch (p.ptype()) {
                case F64 -> ((DoubleArray) array).getDouble(r);
                // REAL is a java.lang.Float to Calcite's generated code: a Double here made every SQL
                // query that read an F32 column fail with a ClassCastException
                case F32 -> ((FloatArray) array).getFloat(r);
                case F16 -> ((Float16Array) array).getFloat(r);
                case I64 -> ((LongArray) array).getLong(r);
                // U64 maps to DECIMAL(20, 0): the high half (>= 2^63) has no signed-long representation
                case U64 -> unsignedDecimal(((LongArray) array).getLong(r));
                // U32 exceeds signed INTEGER, so it maps to BIGINT and widens losslessly here.
                case U32 -> Integer.toUnsignedLong(((IntArray) array).getInt(r));
                // Narrow ints decode to their own array width (Byte/Short/Int), not IntArray —
                // each exposes getInt(r) with the correct sign/zero extension. U16/U8 zero-extend
                // into the wider signed SQL type (INTEGER/SMALLINT) they map to. Each value is
                // boxed as its SQL type's Java class (SMALLINT a Short, TINYINT a Byte): Calcite's
                // generated code casts to it, so an Integer failed every WHERE on such a column.
                case I32 -> ((IntArray) array).getInt(r);
                case U16 -> ((ShortArray) array).getInt(r);
                case I16 -> (short) ((ShortArray) array).getInt(r);
                case U8 -> (short) ((ByteArray) array).getInt(r);
                case I8 -> (byte) ((ByteArray) array).getInt(r);
            };
            case DType.Utf8 _ -> ((VarBinArray) array).getString(r);
            case DType.Binary _ -> new ByteString(((VarBinArray) array).getBytes(r));
            case DType.Bool _ -> ((BoolArray) array).getBoolean(r);
            case DType.Null _ -> null;
            case DType.Decimal _ -> ((DecimalArray) array).getDecimal(r);
            // Calcite's internal forms: DATE is days since the epoch (int), TIME milliseconds of the
            // day (int), TIMESTAMP milliseconds since the epoch (long)
            case DType.Extension ext -> switch (ext.extensionId()) {
                case ExtensionId.WellKnown.VORTEX_DATE ->
                    Math.toIntExact(DateExtensionDecoder.INSTANCE.decode(ext, (Array) array, r).toEpochDay());
                case ExtensionId.WellKnown.VORTEX_TIME ->
                    (int) (TimeExtensionDecoder.INSTANCE.decode(ext, (Array) array, r).toNanoOfDay() / 1_000_000);
                case ExtensionId.WellKnown.VORTEX_TIMESTAMP ->
                    TimestampExtensionDecoder.INSTANCE.instant(ext, (Array) array, r).toEpochMilli();
                case ExtensionId.WellKnown.VORTEX_UUID -> UuidExtensionDecoder.INSTANCE.decode((Array) array, r);
                default -> value(array, ext.storageDType(), r);
            };
            // Calcite's internal forms: an ARRAY is a List of its elements' internal forms, a ROW an
            // Object[] of its fields'
            case DType.List l -> list(array, l.elementType(), r);
            case DType.FixedSizeList l -> {
                FixedSizeListArray fixed = (FixedSizeListArray) array;
                yield elements(fixed.elements(), l.elementType(), r * l.fixedSize(), l.fixedSize());
            }
            case DType.Struct s -> {
                StructArray struct = (StructArray) array;
                // a nullable struct keeps its validity itself, not under a MaskedArray
                if (!struct.isValid(r)) {
                    yield null;
                }
                Object[] fields = new Object[s.fieldTypes().size()];
                for (int i = 0; i < fields.length; i++) {
                    fields[i] = value(struct.field(i), s.fieldTypes().get(i), r);
                }
                // Calcite's field access casts a ROW to Object[]; an array compares by identity, so
                // DISTINCT, GROUP BY and INTERSECT on a whole struct column do not match equal structs
                yield fields;
            }
            case DType.Map _, DType.Union _, DType.Variant _ ->
                    throw new VortexException("SQL cannot read a " + type + " column yet");
        };
    }

    /// Row `r` of a list column, decoded as offsets or as offsets and sizes (a list view).
    private static List<Object> list(Object array, DType element, long r) {
        return switch (array) {
            case ListArray list -> {
                long start = index(list.offsets(), r);
                yield elements(list.elements(), element, start, index(list.offsets(), r + 1) - start);
            }
            case ListViewArray view -> elements(view.elements(), element, index(view.offsets(), r),
                    index(view.sizes(), r));
            default -> throw new VortexException("SQL cannot read a list decoded as " + array.getClass().getSimpleName());
        };
    }

    private static List<Object> elements(Array elements, DType element, long start, long count) {
        // offsets and sizes come from the file: a malformed list is a VortexException, as any bad input
        if (start < 0 || count < 0 || count > elements.length() - start || count > Integer.MAX_VALUE) {
            throw new VortexException("list row [" + start + ", +" + count + ") is outside its "
                    + elements.length() + " elements");
        }
        List<Object> values = new ArrayList<>(Math.toIntExact(count));
        for (long i = start; i < start + count; i++) {
            values.add(value(elements, element, i));
        }
        return values;
    }

    /// An offset or a size, of whatever integer width the list stores it in, unsigned ones
    /// zero-extended (a U32 offset past 2^31 is not negative).
    private static long index(Array array, long i) {
        return switch (array) {
            case LongArray a -> a.getLong(i);
            case IntArray a when array.dtype() instanceof DType.Primitive p && p.ptype() == PType.U32 ->
                    Integer.toUnsignedLong(a.getInt(i));
            case IntArray a -> a.getInt(i);
            case ShortArray a -> a.getInt(i);
            case ByteArray a -> a.getInt(i);
            default -> throw new VortexException("list offsets decoded as " + array.getClass().getSimpleName());
        };
    }

    /// Widens a raw U64 value into the `DECIMAL(20, 0)` Calcite maps U64 to.
    ///
    /// @param raw the raw U64 bits read from the column
    /// @return the unsigned value as an exact decimal
    private static BigDecimal unsignedDecimal(long raw) {
        if (raw >= 0) {
            return BigDecimal.valueOf(raw);
        }
        return new BigDecimal(Long.toUnsignedString(raw));
    }
}

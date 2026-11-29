package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.writer.encode.ComparableValues;
import io.github.dfa1.vortex.writer.encode.DateTimePartsData;
import io.github.dfa1.vortex.writer.encode.FixedSizeListData;
import io.github.dfa1.vortex.writer.encode.ListData;
import io.github.dfa1.vortex.writer.encode.ListViewData;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.RowCount;
import io.github.dfa1.vortex.writer.encode.StructData;

import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/// Coalesces one column's `writeChunk` batches into the chunks Rust's default write strategy
/// emits (`vortex-file/src/strategy.rs`). Its outer `RepartitionStrategy` first re-cuts the stream
/// into [#BLOCK_ROWS]-row blocks aligned to the column's first row, whatever the batches; the inner
/// one (`vortex-layout/src/layouts/repartition.rs`) emits every pending block as one chunk the
/// moment they reach [#BLOCK_BYTES], each block measured as a whole by Rust's exact uncompressed
/// size. The partial block at the end becomes the last chunk, after the pending whole blocks when
/// it tops them up to [#BLOCK_BYTES]. So a fixed-width column gets chunks of the fewest whole blocks
/// reaching 1 MB: 131 072 rows of 8-byte values, 524 288 of U16 dict codes.
///
/// Nested columns (lists, maps, fixed-size lists) are cut the same way, a block sized as one
/// canonical array per [UncompressedSize]. A fixed-width dtype wider than 128 bytes a row takes
/// blocks of `ceil(1 MiB / width)` rows instead (`RepartitionWriterOptions::effective_block_len`),
/// each one a chunk of its own.
///
/// Chunk size drives both segment granularity and compression: a ~1 MB chunk gives the cascade's
/// sample enough rows to pick what Rust picks (#458, #470).
final class Repartitioner {

    /// Rust's `row_block_size`.
    static final int BLOCK_ROWS = 8192;

    /// Rust's `data_block_target_bytes` (`ONE_MEG`), the coalescing `block_size_minimum`.
    static final long BLOCK_BYTES = 1L << 20;

    // A row range of one batch inside one block, with the bytes its valid out-of-line strings add.
    private record Piece(Object data, int offset, int length, long outOfLineBytes) {
    }

    private final DType dtype;
    private final int blockLen;
    private final List<Piece> block = new ArrayList<>();
    private int blockRows;
    private final List<Piece> pending = new ArrayList<>();
    private long pendingBytes;
    private long rows;

    Repartitioner(DType dtype) {
        this.dtype = dtype;
        this.blockLen = blockLen(dtype);
    }

    /// Whether this column's carriers can be coalesced. Columns holding a variant are written one
    /// chunk per batch.
    static boolean supports(DType dtype) {
        // ponytail: Rust sizes a variant block by the bytes it holds (`nbytes`), which no Java
        // carrier models; coalesce variants once one does.
        return switch (storage(dtype)) {
            case DType.Primitive _, DType.Bool _, DType.Decimal _, DType.Utf8 _, DType.Binary _ -> true;
            case DType.List _, DType.FixedSizeList _, DType.Map _ -> UncompressedSize.supports(dtype);
            default -> false;
        };
    }

    /// Rust's `effective_block_len`: [#BLOCK_ROWS], or fewer rows when a fixed-width row is so
    /// wide that a block would pass [#BLOCK_BYTES].
    private static int blockLen(DType dtype) {
        long width = elementSize(dtype);
        if (width <= 0) {
            return BLOCK_ROWS;
        }
        return (int) Math.max(1, Math.min(BLOCK_ROWS, Math.ceilDiv(BLOCK_BYTES, width)));
    }

    /// Rust's `DType::element_size`: the bytes of one fixed-width row (a bool counts 1), or `-1`
    /// for a variable-width dtype.
    private static long elementSize(DType dtype) {
        return switch (dtype) {
            case DType.Null _ -> 0;
            case DType.Bool _ -> 1;
            case DType.Primitive p -> p.ptype().byteSize();
            case DType.Decimal d -> d.byteWidth();
            case DType.Extension ext -> elementSize(ext.storageDType());
            case DType.FixedSizeList f -> {
                long element = elementSize(f.elementType());
                yield element < 0 ? -1 : element * f.fixedSize();
            }
            case DType.Struct s -> {
                long sum = 0;
                for (DType field : s.fieldTypes()) {
                    long size = elementSize(field);
                    if (size < 0) {
                        yield -1;
                    }
                    sum += size;
                }
                yield sum;
            }
            default -> -1;
        };
    }

    private static DType storage(DType dtype) {
        return dtype instanceof DType.Extension ext ? ext.storageDType() : dtype;
    }

    /// The rows added so far: where the next batch starts.
    long rows() {
        return rows;
    }

    /// Measures the pieces of a batch ahead of [#add(Object,long,long[])], so a caller can measure
    /// the columns of a batch in parallel: columns are independent, and measuring a string column
    /// reads every one of its strings.
    ///
    /// @param data     the batch, as it will be handed to [#add(Object,long,long[])]
    /// @param rows     the batch's row count
    /// @param firstRow the column's [#rows()] before the batch
    /// @return the out-of-line string bytes of each piece, in order
    static long[] sizePieces(Object data, long rows, long firstRow) {
        int len = (int) rows;
        int first = pieceRows(len, firstRow, BLOCK_ROWS);
        long[] sizes = new long[len == 0 ? 0 : 1 + (len - first + BLOCK_ROWS - 1) / BLOCK_ROWS];
        int piece = 0;
        int off = 0;
        while (off < len) {
            int length = pieceRows(len - off, firstRow + off, BLOCK_ROWS);
            sizes[piece] = outOfLineBytes(data, off, length);
            piece++;
            off += length;
        }
        return sizes;
    }

    /// The first `rows` rows of a batch, in the batch's carrier shape.
    ///
    /// @param data a batch of a column [#supports(DType)] accepts
    /// @param rows how many leading rows to keep, at most the batch's row count
    /// @return the leading rows
    static Object head(Object data, int rows) {
        return concat(List.of(new Piece(data, 0, rows, 0)));
    }

    /// A batch without its first `from` rows, in the batch's carrier shape.
    ///
    /// @param data a batch of a column [#supports(DType)] accepts
    /// @param from how many leading rows to drop, less than the batch's row count
    /// @return the remaining rows
    static Object tail(Object data, int from) {
        return concat(List.of(new Piece(data, from, RowCount.of(data) - from, 0)));
    }

    /// `rows` rows cycling through a batch's rows, in the batch's carrier shape: a constant batch
    /// stretched or cut to any length.
    ///
    /// @param data a non-empty batch of a column [#supports(DType)] accepts
    /// @param rows how many rows to return
    /// @return the repeated rows
    static Object repeat(Object data, int rows) {
        int len = RowCount.of(data);
        List<Piece> parts = new ArrayList<>();
        for (int at = 0; at < rows; at += len) {
            parts.add(new Piece(data, 0, Math.min(len, rows - at), 0));
        }
        return concat(parts);
    }

    /// Whether sizing a batch of `data` reads its values, as for strings and binaries -- the
    /// only batches worth [#sizePieces(Object,long,long)] ahead of time.
    ///
    /// @param data the batch
    /// @return `true` for a variable-width batch
    static boolean sizeReadsValues(Object data) {
        return values(data) instanceof Object[];
    }

    /// Adds one batch and returns the chunks now ready, in order.
    ///
    /// @param data the batch, as handed to the column's encoder
    /// @param rows the batch's row count
    /// @return the chunks to write, possibly none
    List<Object> add(Object data, long rows) {
        return add(data, rows, null);
    }

    /// Adds one batch whose pieces were already measured by [#sizePieces(Object,long,long)].
    ///
    /// @param data       the batch, as handed to the column's encoder
    /// @param rows       the batch's row count
    /// @param pieceSizes the batch's [#sizePieces(Object,long,long)], or `null` to measure it here
    /// @return the chunks to write, possibly none
    List<Object> add(Object data, long rows, long[] pieceSizes) {
        List<Object> out = new ArrayList<>();
        int len = (int) rows;
        int piece = 0;
        int off = 0;
        while (off < len) {
            int length = pieceRows(len - off, this.rows, blockLen);
            long outOfLine = pieceSizes != null ? pieceSizes[piece] : outOfLineBytes(data, off, length);
            piece++;
            block.add(new Piece(data, off, length, outOfLine));
            blockRows += length;
            this.rows += length;
            off += length;
            if (blockRows == blockLen) {
                pendingBytes += blockBytes();
                pending.addAll(block);
                block.clear();
                blockRows = 0;
                if (pendingBytes >= BLOCK_BYTES) {
                    out.add(drainPending());
                }
            }
        }
        return out;
    }

    /// The rows still pending, as the column's last chunks: the whole blocks, when the partial
    /// block tops them up to [#BLOCK_BYTES], then the partial block, as Rust's `ChunksBuffer`
    /// does when the outer repartition flushes it; otherwise all of them as one chunk.
    List<Object> finish() {
        List<Object> out = new ArrayList<>();
        if (!pending.isEmpty() && pendingBytes + blockBytes() >= BLOCK_BYTES) {
            out.add(drainPending());
        }
        pending.addAll(block);
        if (!pending.isEmpty()) {
            out.add(drainPending());
        }
        block.clear();
        blockRows = 0;
        return out;
    }

    // A piece starting at column row `at` runs to the end of that row's block, or of the batch.
    private static int pieceRows(int remaining, long at, int blockLen) {
        return (int) Math.min(remaining, blockLen - at % blockLen);
    }

    private Object drainPending() {
        Object chunk = concat(pending);
        pending.clear();
        pendingBytes = 0;
        return chunk;
    }

    /// Rust's exact `uncompressed_size_in_bytes` of the block being filled, as one canonical
    /// array (`vortex-array/src/aggregate_fn/fns/uncompressed_size_in_bytes`): fixed-width values
    /// at their width, Utf8/Binary as a 16-byte view per row plus each valid value too long to
    /// inline in its view, and the validity per [UncompressedSize#validityBytes(long,long)].
    private long blockBytes() {
        if (isNested(storage(dtype))) {
            // Rust measures the block as one array: a validity bitmap or a list's element run
            // spanning two batches is not the sum of its halves.
            Piece only = block.getFirst();
            if (block.size() == 1) {
                return UncompressedSize.of(dtype, only.data(), only.offset(), only.length());
            }
            return UncompressedSize.of(dtype, concat(block), blockRows);
        }
        long outOfLine = 0;
        long valid = 0;
        for (Piece p : block) {
            outOfLine += p.outOfLineBytes();
            valid += validRows(p);
        }
        DType storage = dtype instanceof DType.Extension ext ? ext.storageDType() : dtype;
        long values = switch (storage) {
            case DType.Utf8 _, DType.Binary _ -> 16L * blockRows + outOfLine;
            case DType.Bool _ -> (blockRows + 7L) / 8;
            default -> (long) blockRows * elementBytes(storage);
        };
        return values + UncompressedSize.validityBytes(valid, blockRows);
    }

    private static long validRows(Piece p) {
        if (!(p.data() instanceof NullableData nd)) {
            return p.length();
        }
        long valid = 0;
        for (int i = p.offset(); i < p.offset() + p.length(); i++) {
            if (nd.validity()[i]) {
                valid++;
            }
        }
        return valid;
    }

    // The bytes of the valid values longer than 12, which a VarBinView keeps out of its views
    // (BinaryView::MAX_INLINED_SIZE); zero for any other carrier.
    private static long outOfLineBytes(Object data, int offset, int rows) {
        boolean[] validity = data instanceof NullableData nd ? nd.validity() : null;
        long n = 0;
        switch (values(data)) {
            case String[] a -> {
                for (int i = offset; i < offset + rows; i++) {
                    if (a[i] != null && (validity == null || validity[i])) {
                        // Encoding to count beats a char-by-char count by 2x: the JDK encodes ASCII
                        // with a vectorized copy, and the throwaway array dies young.
                        int length = a[i].getBytes(StandardCharsets.UTF_8).length;
                        n += length > 12 ? length : 0;
                    }
                }
            }
            case byte[][] a -> {
                for (int i = offset; i < offset + rows; i++) {
                    if (a[i] != null && (validity == null || validity[i])) {
                        n += a[i].length > 12 ? a[i].length : 0;
                    }
                }
            }
            default -> {
                // fixed width: blockBytes sizes it from the dtype
            }
        }
        return n;
    }

    private static long elementBytes(DType storage) {
        return switch (storage) {
            case DType.Primitive p -> p.ptype().byteSize();
            case DType.Decimal d -> d.byteWidth();
            default -> 8;
        };
    }

    // ── carriers ───────────────────────────────────────────────────────────

    private static Object values(Object data) {
        Object v = data instanceof NullableData nd ? nd.values() : data;
        return v instanceof ComparableValues cv ? cv.values() : v;
    }

    private static boolean isNested(DType storage) {
        return storage instanceof DType.List || storage instanceof DType.FixedSizeList || storage instanceof DType.Map;
    }

    private static Object concat(List<Piece> parts) {
        Piece first = parts.getFirst();
        Object firstValues = first.data() instanceof NullableData nd ? nd.values() : first.data();
        if (firstValues instanceof StructData || firstValues instanceof ListData
                || firstValues instanceof ListViewData || firstValues instanceof FixedSizeListData) {
            return concatNested(parts);
        }
        if (parts.size() == 1 && first.offset() == 0 && first.length() == Array.getLength(rawValues(first.data()))) {
            return first.data();
        }
        int total = parts.stream().mapToInt(Piece::length).sum();
        Object out = Array.newInstance(rawValues(first.data()).getClass().getComponentType(), total);
        int at = 0;
        for (Piece p : parts) {
            System.arraycopy(rawValues(p.data()), p.offset(), out, at, p.length());
            at += p.length();
        }
        return rewrap(first.data(), out, concatValidity(parts, total));
    }

    /// The pieces' validities end to end, or `null` when no piece is nullable.
    private static boolean[] concatValidity(List<Piece> parts, int total) {
        if (parts.stream().noneMatch(p -> p.data() instanceof NullableData)) {
            return null;
        }
        boolean[] validity = new boolean[total];
        int at = 0;
        for (Piece p : parts) {
            if (p.data() instanceof NullableData nd) {
                System.arraycopy(nd.validity(), p.offset(), validity, at, p.length());
            } else {
                Arrays.fill(validity, at, at + p.length(), true);
            }
            at += p.length();
        }
        return validity;
    }

    /// Joins pieces of a struct, list, list view or fixed-size list carrier: the rows' children
    /// are joined in turn, each list keeping only the element run its rows reference.
    private static Object concatNested(List<Piece> parts) {
        Piece first = parts.getFirst();
        if (parts.size() == 1 && first.offset() == 0 && first.length() == RowCount.of(first.data())) {
            return first.data();
        }
        int total = parts.stream().mapToInt(Piece::length).sum();
        boolean[] validity = concatValidity(parts, total);
        List<Piece> values = new ArrayList<>(parts.size());
        for (Piece p : parts) {
            Object v = p.data() instanceof NullableData nd ? nd.values() : p.data();
            values.add(new Piece(v, p.offset(), p.length(), 0));
        }
        Object joined = switch (values.getFirst().data()) {
            case StructData s -> {
                List<Object> fields = new ArrayList<>(s.fieldArrays().size());
                for (int f = 0; f < s.fieldArrays().size(); f++) {
                    List<Piece> field = new ArrayList<>(values.size());
                    for (Piece p : values) {
                        field.add(new Piece(((StructData) p.data()).fieldArrays().get(f), p.offset(), p.length(), 0));
                    }
                    fields.add(concat(field));
                }
                yield new StructData(fields);
            }
            case ListData _ -> concatLists(values, total);
            case ListViewData _ -> concatListViews(values, total);
            case FixedSizeListData _ -> concatFixedSizeLists(values, total);
            default -> throw new IllegalStateException("not a nested carrier: " + values.getFirst().data().getClass());
        };
        return validity == null ? joined : new NullableData(joined, validity);
    }

    private static ListData concatLists(List<Piece> parts, int total) {
        long[] offsets = new long[total + 1];
        List<Piece> elements = new ArrayList<>(parts.size());
        int at = 0;
        for (Piece p : parts) {
            ListData d = (ListData) p.data();
            long start = d.offsets()[p.offset()];
            long base = offsets[at];
            for (int i = 1; i <= p.length(); i++) {
                offsets[at + i] = base + d.offsets()[p.offset() + i] - start;
            }
            long end = d.offsets()[p.offset() + p.length()];
            elements.add(new Piece(d.elements(), Math.toIntExact(start), Math.toIntExact(end - start), 0));
            at += p.length();
        }
        return new ListData(concat(elements), offsets, total);
    }

    private static ListViewData concatListViews(List<Piece> parts, int total) {
        int[] offsets = new int[total];
        int[] sizes = new int[total];
        List<Piece> elements = new ArrayList<>(parts.size());
        int at = 0;
        int base = 0;
        for (Piece p : parts) {
            ListViewData d = (ListViewData) p.data();
            int lo = Integer.MAX_VALUE;
            int hi = 0;
            for (int r = p.offset(); r < p.offset() + p.length(); r++) {
                if (d.sizes()[r] > 0) {
                    lo = Math.min(lo, d.offsets()[r]);
                    hi = Math.max(hi, d.offsets()[r] + d.sizes()[r]);
                }
            }
            if (lo == Integer.MAX_VALUE) {
                lo = 0;
            }
            for (int i = 0; i < p.length(); i++) {
                int r = p.offset() + i;
                sizes[at + i] = d.sizes()[r];
                offsets[at + i] = d.sizes()[r] > 0 ? base + d.offsets()[r] - lo : base;
            }
            elements.add(new Piece(d.elements(), lo, hi - lo, 0));
            base += hi - lo;
            at += p.length();
        }
        return new ListViewData(concat(elements), offsets, sizes, total);
    }

    private static FixedSizeListData concatFixedSizeLists(List<Piece> parts, int total) {
        List<Piece> elements = new ArrayList<>(parts.size());
        for (Piece p : parts) {
            FixedSizeListData d = (FixedSizeListData) p.data();
            int width = Math.toIntExact(RowCount.of(d.elements()) / d.outerLen());
            elements.add(new Piece(d.elements(), p.offset() * width, p.length() * width, 0));
        }
        return new FixedSizeListData(concat(elements), total);
    }

    /// The plain array behind a carrier: the values of a [NullableData], the raw timestamps of a
    /// [DateTimePartsData].
    private static Object rawValues(Object data) {
        Object v = data instanceof NullableData nd ? nd.values() : data;
        return v instanceof DateTimePartsData dtp ? dtp.timestamps() : v;
    }

    /// Rebuilds `like`'s carrier shape around new values (and validity, for a nullable carrier).
    /// A validity always wraps the plain values: no encoder takes [DateTimePartsData] inside
    /// [NullableData], so a parts piece coalesced with a nullable one (#627) becomes nullable
    /// plain storage, the shape a nullable `Instant` column takes.
    private static Object rewrap(Object like, Object values, boolean[] validity) {
        if (validity != null) {
            return new NullableData(values, validity);
        }
        return like instanceof DateTimePartsData dtp ? new DateTimePartsData((long[]) values, dtp.nullable()) : values;
    }
}

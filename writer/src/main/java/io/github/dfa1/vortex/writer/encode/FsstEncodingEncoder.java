package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.compute.PrimitiveArrays;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.io.PTypeIO;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.proto.ProtoFSSTMetadata;
import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import io.github.dfa1.vortex.fsst.Compressor;
import io.github.dfa1.vortex.fsst.CompressorBuilder;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Set;
import java.util.List;

/// Write-only encoder for `vortex.fsst`.
///
/// This class is a thin wire adapter over the standalone `vortex-fsst` module (issue #287): the
/// FSST compression algorithm — symbol-table training and greedy longest-match compression — lives
/// entirely in [CompressorBuilder]/[Compressor]. This adapter normalizes the input (Utf8 `String[]`
/// UTF-8 encoded, Binary `byte[][]` passed through — [VarBinBytes]) to raw row bytes, drives
/// training, compresses each row, and lays the result out in the `vortex.fsst` wire format (symbol
/// table buffers, remapped code stream, per-row uncompressed lengths and code offsets, plus the
/// [ProtoFSSTMetadata] describing the two offset ptypes).
///
/// The wire format packs each symbol's bytes LSB-first into a `long` (first byte in the low byte)
/// alongside a per-symbol length byte, and reserves code `0xFF` as the single-literal-byte escape.
/// Real symbol codes are therefore `0..254` (max 255 symbols), each 1-8 bytes long.
///
/// Symbols are laid out on the wire in length order — all multi-byte symbols (length 2-8) first in
/// non-decreasing length order, then all length-1 symbols — as the `vortex.fsst` wire contract
/// requires (mirroring Rust `FSSTData::validate_symbol_lengths`), and within the 2-byte ones as Rust's
/// `fsst-rs` numbers them ([Compressor#codesSortedByLength()]). The [Compressor] numbers its codes in
/// the order it took them, so this adapter remaps every code the compressor emits into that wire
/// order (see [#encode]).
public final class FsstEncodingEncoder implements EncodingEncoder {

    /// This encoding, barred from its own children: the lengths and code offsets are primitive
    /// arrays FSST cannot compress anyway, and the slots exist for bitpacking/constant folding.
    private static final Set<EncodingId> SELF = Set.of(EncodingId.VORTEX_FSST);

    /// Creates the encoder.
    public FsstEncodingEncoder() {
    }

    @Override
    public EncodingId encodingId() {
        return EncodingId.VORTEX_FSST;
    }

    @Override
    public boolean accepts(DType dtype) {
        return dtype instanceof DType.Utf8 || dtype instanceof DType.Binary;
    }

    /// A nullable text array keeps its validity as a third child, a plain `vortex.bool`, as Rust's
    /// `fsst_compress` rebuilds it on the codes from the rows' mask (`Validity::from_mask`): the
    /// bitmap compression Rust's FSST scheme runs first does not survive, and an all-valid array
    /// has no validity. The symbol table is trained on the valid rows only
    /// (`fsst_train_compressor`), and a null row is compressed as an empty one.
    @Override
    public boolean acceptsNullable(DType dtype) {
        return accepts(dtype);
    }

    @Override
    public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
        Arena arena = ctx.arena();
        if (data instanceof NullableData nullable) {
            VarBinBytes.Rows rows = VarBinBytes.toContiguous(nullable.values());
            return toEncodeResult(compress(nullable.values(), nullable.validity(), rows, arena), arena,
                    ZoneMapStats.of(dtype.withNullable(false), nullable)).withMaskValidity(nullable.validity(), ctx);
        }
        VarBinBytes.Rows rows = VarBinBytes.toContiguous(data);
        return toEncodeResult(compress(data, null, rows, arena), arena, VarBinEncodingEncoder.textMinMax(dtype, data, rows));
    }

    /// Lays out a compression product in the terminal `vortex.fsst` wire format: the per-row
    /// length and cumulative-offset children as raw primitive segments (buffers 3 and 4). The
    /// cascading path ([#encodeCascade]) instead exposes them as open child slots so they can be
    /// bitpacked/constant-folded.
    ///
    /// Package-private so tests can drive it directly off a [#compressPerRow] result — the
    /// fallback path only [VarBinBytes#toContiguous] can trigger, at a >2 GB corpus no unit test
    /// can afford to allocate.
    ///
    /// @param c     the compression product to lay out
    /// @param arena arena backing the length/offset buffers
    /// @param stats the `{min, max}` zone-map scalars (the same bounds a plain `vortex.varbin` would
    ///              report, so choosing FSST costs no pruning), or `null`
    /// @return the terminal `vortex.fsst` encode result
    static EncodeResult toEncodeResult(Fsst c, Arena arena, MinMax stats) {
        long uncompLenBytes = c.uncompLenPType().byteSize();
        MemorySegment uncompLenBuf = arena.allocate(Math.max(c.n() * uncompLenBytes, 1));
        for (int i = 0; i < c.n(); i++) {
            PTypeIO.set(uncompLenBuf, i * uncompLenBytes, c.uncompLenPType(), c.uncompLens()[i]);
        }
        long codesOffBytes = c.codesOffPType().byteSize();
        MemorySegment codesOffBuf = arena.allocate((c.n() + 1) * codesOffBytes);
        for (int i = 0; i <= c.n(); i++) {
            PTypeIO.set(codesOffBuf, i * codesOffBytes, c.codesOffPType(), c.codesOffsets()[i]);
        }

        EncodeNode uncompLensNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 3);
        EncodeNode codesOffNode = EncodeNode.leaf(EncodingId.VORTEX_PRIMITIVE, 4).withStats(codesOffsetsStats(c));
        EncodeNode root = new EncodeNode(
                EncodingId.VORTEX_FSST,
                MemorySegment.ofArray(c.metaBytes()),
                new EncodeNode[]{uncompLensNode, codesOffNode},
                new int[]{0, 1, 2});

        return new EncodeResult(root,
                List.of(EncodedBuffer.of(c.symBuf(), PType.U64), EncodedBuffer.bytes(c.symLenBuf()),
                        EncodedBuffer.bytes(c.compBuf()), EncodedBuffer.of(uncompLenBuf, c.uncompLenPType()),
                        EncodedBuffer.of(codesOffBuf, c.codesOffPType())),
                stats != null ? stats.min() : null, stats != null ? stats.max() : null);
    }

    /// Cascading FSST: expose the per-row uncompressed-length and code-offset children as open
    /// primitive slots so the cascade can compress them — bitpacking the monotonic offsets and
    /// constant-folding the lengths of fixed-width columns (dates, coordinates). Matches the Rust
    /// reference, which stores these children as `fastlanes.bitpacked` / `vortex.constant` rather
    /// than raw primitives; leaving them raw cost ~2-4 bytes/row and was the largest remaining gap
    /// on the nyc-311 date columns (#299). At cascade depth 0 there is no competition, so fall back
    /// to the terminal raw-primitive layout.
    ///
    /// @param dtype the Utf8/Binary type being encoded
    /// @param data  the Utf8 (`String[]`) or Binary (`byte[][]`) values
    /// @param ctx   encoding context supplying the arena and cascade depth
    /// @return a cascade step with the two offset children left open, or a terminal step at depth 0
    @Override
    public CascadeStep encodeCascade(DType dtype, Object data, EncodeContext ctx) {
        if (ctx.allowedCascading() == 0) {
            return CascadeStep.terminal(encode(dtype, data, ctx));
        }
        if (data instanceof NullableData nullable) {
            VarBinBytes.Rows rows = VarBinBytes.toContiguous(nullable.values());
            Fsst c = compress(nullable.values(), nullable.validity(), rows, ctx.arena());
            return cascadeStep(c, ZoneMapStats.of(dtype.withNullable(false), nullable))
                    .withMaskValidity(nullable.validity(), ctx);
        }
        VarBinBytes.Rows rows = VarBinBytes.toContiguous(data);
        return cascadeStep(compress(data, null, rows, ctx.arena()), VarBinEncodingEncoder.textMinMax(dtype, data, rows));
    }

    /// The cascade step of a compression product: the two offset children left open.
    private static CascadeStep cascadeStep(Fsst c, MinMax stats) {
        Object uncompLens = PrimitiveArrays.fromIntsArray(c.uncompLens(), c.uncompLenPType(), EncodingId.VORTEX_FSST);
        Object codesOffsets = PrimitiveArrays.fromLongsArray(c.codesOffsets(), c.codesOffPType(), EncodingId.VORTEX_FSST);
        EncodeNode partialRoot = new EncodeNode(
                EncodingId.VORTEX_FSST,
                MemorySegment.ofArray(c.metaBytes()),
                new EncodeNode[]{null, null},
                new int[]{0, 1, 2});
        return new CascadeStep(partialRoot,
                List.of(EncodedBuffer.of(c.symBuf(), PType.U64), EncodedBuffer.bytes(c.symLenBuf()),
                        EncodedBuffer.bytes(c.compBuf())),
                List.of(new ChildSlot(new DType.Primitive(c.uncompLenPType(), false), uncompLens, 0, SELF),
                        new ChildSlot(new DType.Primitive(c.codesOffPType(), false), codesOffsets, 1, SELF,
                                codesOffsetsStats(c))),
                stats != null ? stats.min() : null, stats != null ? stats.max() : null, true);
    }

    /// The stats Rust sets on the codes offsets, whatever they were compressed to: rebuilding the
    /// codes `VarBinArray` around them validates them (`validate_offset_slice`), which keeps the
    /// checked facts as exact stats. The offsets are sorted, so they run from the first offset to
    /// the last. They are unsigned, so both bounds are `uint64` scalars.
    private static NodeStats codesOffsetsStats(Fsst c) {
        return new NodeStats(ProtoScalarValue.ofUint64Value(c.codesOffsets()[0]),
                ProtoScalarValue.ofUint64Value(c.codesOffsets()[c.n()]), null, true, null, null, null, null);
    }

    /// The FSST-specific product of compression: the symbol-table buffers, the wire code stream, the
    /// [ProtoFSSTMetadata] bytes, the per-row uncompressed lengths as `int[]` and the cumulative code
    /// offsets as `long[]` (the two offset children, in narrowest-unsigned ptypes).
    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
    record Fsst(
            MemorySegment symBuf, MemorySegment symLenBuf, MemorySegment compBuf,
            byte[] metaBytes, int[] uncompLens, long[] codesOffsets,
            PType uncompLenPType, PType codesOffPType, int n) {
    }

    /// @param validity per-row validity, or `null` when every row is valid
    private static Fsst compress(Object data, boolean[] validity, VarBinBytes.Rows rows, Arena arena) {
        // Contiguous rows (one shared byte[] plus offsets) rather than one byte[] per row: a 50k-row
        // chunk otherwise holds 50k live objects for the whole encode, which the collector must
        // trace, and that was profiled as this write path's single largest allocation source. Above
        // 2 GB of row bytes the rows cannot share one array, and toContiguous returns null — fall
        // back to the per-row shape, which has no such ceiling.
        if (rows == null) {
            return compressPerRow(VarBinBytes.toByteArrays(data), validity, arena);
        }
        byte[] rowBytes = rows.bytes();
        int[] rowOffsets = rows.offsets();
        int n = rows.count();

        long totalInput = rowOffsets[n];
        int maxUncompLen = 0;
        int[] uncompLens = new int[n];
        for (int i = 0; i < n; i++) {
            uncompLens[i] = rowOffsets[i + 1] - rowOffsets[i];
            maxUncompLen = Math.max(maxUncompLen, uncompLens[i]);
        }

        Compressor trained;
        if (validity == null) {
            trained = new CompressorBuilder().train(rowBytes, rowOffsets, n);
        } else {
            trained = trainOnValidRows(rowBytes, rowOffsets, validity);
        }

        // byte[]-input overload over the shared row buffer: the intrinsified VarHandle word load
        // is faster than wrapping each row in a MemorySegment first, and the row is addressed as
        // a range of the contiguous array rather than an array of its own.
        return finishCompress(trained, n, totalInput, maxUncompLen, uncompLens, arena,
                (compressor, i, scratch, destOffset) -> compressor.compress(
                        rowBytes, rowOffsets[i], rowOffsets[i + 1], scratch, destOffset));
    }

    /// Per-row fallback for corpora whose bytes exceed a single `byte[]` (over 2 GB in one chunk),
    /// where [VarBinBytes#toContiguous] cannot produce a shared buffer. Identical in output to the
    /// contiguous path — same sample, same table, same code stream — just addressing each row as
    /// its own array. Package-private (rather than `private`) so a test can drive this path
    /// directly — the public path only reaches it past a >2 GB corpus.
    static Fsst compressPerRow(byte[][] byteArrays, Arena arena) {
        return compressPerRow(byteArrays, null, arena);
    }

    private static Fsst compressPerRow(byte[][] byteArrays, boolean[] validity, Arena arena) {
        int n = byteArrays.length;

        long totalInput = 0;
        int maxUncompLen = 0;
        int[] uncompLens = new int[n];
        for (int i = 0; i < n; i++) {
            uncompLens[i] = byteArrays[i].length;
            totalInput += uncompLens[i];
            maxUncompLen = Math.max(maxUncompLen, uncompLens[i]);
        }

        byte[][] trainingRows = byteArrays;
        if (validity != null) {
            List<byte[]> valid = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (validity[i]) {
                    valid.add(byteArrays[i]);
                }
            }
            trainingRows = valid.toArray(new byte[0][]);
        }
        Compressor trained = new CompressorBuilder().train(trainingRows);

        return finishCompress(trained, n, totalInput, maxUncompLen, uncompLens, arena,
                (compressor, i, scratch, destOffset) -> {
                    byte[] row = byteArrays[i];
                    return compressor.compress(row, 0, row.length, scratch, destOffset);
                });
    }

    /// Rust's `fsst_train_compressor` trains on the valid rows only. A null row is empty in
    /// `rowBytes`, so the valid rows stay back to back there and only their offsets are picked out.
    private static Compressor trainOnValidRows(byte[] rowBytes, int[] rowOffsets, boolean[] validity) {
        int[] validOffsets = new int[validity.length + 1];
        int valid = 0;
        for (int i = 0; i < validity.length; i++) {
            if (validity[i]) {
                validOffsets[valid++] = rowOffsets[i];
            }
        }
        validOffsets[valid] = rowOffsets[validity.length];
        return new CompressorBuilder().train(rowBytes, validOffsets, valid);
    }

    /// Shared tail of `compress`/`compressPerRow`: renumbers the trained symbol table to wire
    /// order, lays out the symbol buffers, then drives `rowCompressor` over every row into one
    /// arena scratch segment. Identical for both row-storage shapes — only how a row's bytes are
    /// located differs, which `rowCompressor` encapsulates.
    ///
    /// @param trained       the compressor after training, not yet renumbered to wire order
    /// @param n             the row count
    /// @param totalInput    total input bytes across all rows, bounding the compressed scratch size
    /// @param maxUncompLen  the longest row's uncompressed length, for choosing `uncompLenPType`
    /// @param uncompLens    each row's uncompressed length, already computed by the caller
    /// @param arena         arena backing the symbol/compressed buffers
    /// @param rowCompressor compresses row `i` into `scratch` starting at `destOffset`, returning
    ///                      the new total compressed length
    /// @return the FSST compression product ready for wire layout
    private static Fsst finishCompress(Compressor trained, int n, long totalInput, int maxUncompLen,
            int[] uncompLens, Arena arena, RowCompressor rowCompressor) {
        int numSymbols = trained.symbolCount();

        // Wire order: the wire lists symbols in length order (multi-byte length-ascending, then
        // length-1 last), whereas training numbers its codes in the order it took them.
        // wireOrder[i] is the trained (internal) code that belongs at wire position i.
        int[] wireOrder = trained.codesSortedByLength();

        MemorySegment symBuf = arena.allocate(numSymbols * 8L, 8);
        MemorySegment symLenBuf = arena.allocate(numSymbols);
        for (int i = 0; i < numSymbols; i++) {
            int internalCode = wireOrder[i];
            symBuf.setAtIndex(VortexFormat.LE_LONG, i, trained.packedSymbol(internalCode));
            symLenBuf.set(ValueLayout.JAVA_BYTE, i, (byte) trained.symbolLength(internalCode));
        }

        // Renumber the trained compressor's own codes to wire order (reusing its matcher's backing
        // arrays) so compression emits wire codes directly — no second pass remapping every emitted
        // code byte afterward. trained itself must not be read again past this point.
        Compressor compressor = trained.withCodeOrder(wireOrder);

        // Compress every row back-to-back directly into an arena-allocated scratch segment: a heap
        // scratch plus a copy into the arena costs a full extra allocation and copy of the whole
        // stream, the AGENTS.md allocation rule this violated. Worst case each input byte escapes
        // to 2 output bytes, so 2 * totalInput bounds the entire stream.
        MemorySegment scratch = arena.allocate(Math.max(2 * totalInput, 1));
        // Written directly at wire position: codesOffsets[0] stays its default 0, and each row's
        // end lands at codesOffsets[i + 1] as it compresses, so no separate rowEnds array (and no
        // copy into a codesOffsets array afterward) is needed.
        // long, as Rust's fsst_compress takes i64 offsets once the codes may pass i32::MAX (#629):
        // a chunk of large, barely compressible rows (audio, images) does.
        long[] codesOffsets = new long[n + 1];
        long totalCompressed = 0;
        for (int i = 0; i < n; i++) {
            totalCompressed = rowCompressor.compress(compressor, i, scratch, totalCompressed);
            codesOffsets[i + 1] = totalCompressed;
        }

        // A slice, not a copy: scratch is already arena-owned, so trimming the worst-case 2x
        // allocation down to the real compressed length needs no further copy.
        MemorySegment compBuf = scratch.asSlice(0, totalCompressed).asReadOnly();

        // Narrowest ptype that fits every value: row lengths and cumulative offsets are
        // typically far below the 4-byte ceiling this always used to pay (e.g. a 6-byte string
        // column needs only U8 lengths, not I32), and the wire format carries the chosen ptype
        // per FSSTMetadata specifically so a reader never has to guess.
        PType uncompLenPType = PType.narrowestUnsigned(maxUncompLen);
        PType codesOffPType = PType.narrowestUnsigned(totalCompressed);

        byte[] metaBytes = new ProtoFSSTMetadata(
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(uncompLenPType.ordinal()),
                io.github.dfa1.vortex.core.proto.ProtoPType.fromValue(codesOffPType.ordinal())
        ).encode();

        return new Fsst(symBuf, symLenBuf, compBuf, metaBytes, uncompLens, codesOffsets,
                uncompLenPType, codesOffPType, n);
    }

    /// Compresses one row into `scratch` starting at `destOffset`, returning the new total
    /// compressed length — abstracts over how `compress`/`compressPerRow` locate a row's bytes.
    @FunctionalInterface
    private interface RowCompressor {
        long compress(Compressor compressor, int rowIndex, MemorySegment scratch, long destOffset);
    }
}

package io.github.dfa1.vortex.integration;

import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.core.proto.ProtoDictMetadata;
import io.github.dfa1.vortex.core.proto.ProtoPType;
import io.github.dfa1.vortex.reader.ScanFilter;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.ScanRowRange;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteOptions;
import io.github.dfa1.vortex.writer.WriteRegistry;
import io.github.dfa1.vortex.writer.encode.BoolEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.EncodeContext;
import io.github.dfa1.vortex.writer.encode.EncodeNode;
import io.github.dfa1.vortex.writer.encode.EncodeResult;
import io.github.dfa1.vortex.writer.encode.EncodedBuffer;
import io.github.dfa1.vortex.writer.encode.EncodingEncoder;
import io.github.dfa1.vortex.writer.encode.NullableData;
import io.github.dfa1.vortex.writer.encode.PrimitiveEncodingEncoder;
import io.github.dfa1.vortex.writer.encode.VarBinEncodingEncoder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Array;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// `vortex.dict` columns whose null rows carry codes past the values pool. Rust's `take` zeroes a
/// null row's code (`fill_null(0)`) before it bounds-checks the rest, so vortex-jni reads such a
/// column; vortex-java refused it as a code out of range. Both must now read the same rows, on a
/// full scan, a row range that cuts the chunk, and a filtered scan.
class DictNullRowCodeInteropIntegrationTest {

    private static final ColumnName INTS = ColumnName.of("i");
    private static final ColumnName STRINGS = ColumnName.of("s");
    private static final int ROWS = 64;
    private static final int[] INT_POOL = {100, 200, 300};
    private static final String[] STRING_POOL = {"a", "bb", "ccc"};
    /// Past the 3-entry pools: written under every null row.
    private static final byte GARBAGE_CODE = 77;

    static {
        NativeLoader.loadJni();
    }

    @TempDir
    static Path dir;
    private static Path file;

    @BeforeAll
    static void write() throws IOException {
        file = dir.resolve("dict.vortex");
        int[] ints = new int[ROWS];
        String[] strings = new String[ROWS];
        boolean[] validity = new boolean[ROWS];
        for (int i = 0; i < ROWS; i++) {
            validity[i] = i % 5 != 0;
            ints[i] = INT_POOL[i % 3];
            strings[i] = STRING_POOL[i % 3];
        }
        DType.Struct schema = new DType.Struct(List.of(INTS, STRINGS),
                List.of(new DType.Primitive(PType.I32, true), new DType.Utf8(true)), false);
        WriteRegistry registry = WriteRegistry.builder()
                .register(new GarbageUnderNullsDictEncoder())
                .register(new BoolEncodingEncoder())
                .build();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = VortexWriter.create(channel, schema, WriteOptions.defaults().withZoneMaps(false), registry)) {
            writer.writeChunk(Map.of(INTS, new NullableData(ints, validity),
                    STRINGS, new NullableData(strings, validity)));
        }
    }

    static Stream<Arguments> scans() {
        return Stream.of(
                Arguments.of("full", ScanOptions.all()),
                Arguments.of("row range", ScanOptions.all().withRowRange(ScanRowRange.of(7, 50))),
                Arguments.of("filtered", ScanOptions.all().withFilter(ScanFilter.gt(INTS, 150))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scans")
    void bothReadersReadTheSameRows(String name, ScanOptions options) throws IOException {
        // Given: the file written in @BeforeAll, every fifth row null with code GARBAGE_CODE
        // When
        long rows = ArrowOracle.assertSameRead(file, options);

        // Then
        assertThat(rows).isPositive();
    }

    /// Writes a nullable I32 or Utf8 column as Rust's proto `vortex.dict` over its 3-entry pool:
    /// U8 codes with their own validity, and [#GARBAGE_CODE] in place of the code under every null.
    private static final class GarbageUnderNullsDictEncoder implements EncodingEncoder {

        @Override
        public EncodingId encodingId() {
            return EncodingId.VORTEX_DICT;
        }

        @Override
        public boolean accepts(DType dtype) {
            return dtype instanceof DType.Utf8 || dtype instanceof DType.Primitive p && p.ptype() == PType.I32;
        }

        @Override
        public boolean acceptsNullable(DType dtype) {
            return accepts(dtype);
        }

        @Override
        public EncodeResult encode(DType dtype, Object data, EncodeContext ctx) {
            NullableData nullable = (NullableData) data;
            Object values = nullable.values();
            boolean[] validity = nullable.validity();
            Object pool = dtype instanceof DType.Utf8 ? STRING_POOL : INT_POOL;
            byte[] codes = new byte[validity.length];
            for (int i = 0; i < codes.length; i++) {
                codes[i] = validity[i] ? (byte) indexIn(pool, Array.get(values, i)) : GARBAGE_CODE;
            }
            EncodeResult codesResult = new PrimitiveEncodingEncoder().encode(new DType.Primitive(PType.U8, true),
                    new NullableData(codes, validity), ctx);
            EncodeResult poolResult = dtype instanceof DType.Utf8
                    ? new VarBinEncodingEncoder().encode(new DType.Utf8(false), STRING_POOL.clone(), ctx)
                    : new PrimitiveEncodingEncoder().encode(new DType.Primitive(PType.I32, false), INT_POOL.clone(), ctx);
            byte[] meta = new ProtoDictMetadata(3, ProtoPType.fromValue(PType.U8.ordinal()), true, null).encode();
            List<EncodedBuffer> buffers = new ArrayList<>(codesResult.encodedBuffers());
            int codesBuffers = buffers.size();
            buffers.addAll(poolResult.encodedBuffers());
            EncodeNode root = new EncodeNode(EncodingId.VORTEX_DICT, MemorySegment.ofArray(meta),
                    new EncodeNode[]{codesResult.rootNode(),
                            EncodeNode.remapBufferIndices(poolResult.rootNode(), codesBuffers)},
                    new int[0]);
            return new EncodeResult(root, List.copyOf(buffers), null, null);
        }

        private static int indexIn(Object pool, Object value) {
            for (int k = 0; k < Array.getLength(pool); k++) {
                if (Array.get(pool, k).equals(value)) {
                    return k;
                }
            }
            throw new IllegalArgumentException("not in the pool: " + value);
        }
    }
}

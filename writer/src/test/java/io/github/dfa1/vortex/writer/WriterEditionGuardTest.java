package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.core.model.Editions;
import io.github.dfa1.vortex.core.model.DurationDtype;
import io.github.dfa1.vortex.core.model.ExtensionId;
import io.github.dfa1.vortex.core.model.OpaqueMetadata;
import io.github.dfa1.vortex.core.model.TimeUnit;
import io.github.dfa1.vortex.core.model.TimeUnitMetadata;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.stream.Stream;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.encode.DeltaEncodingEncoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static io.github.dfa1.vortex.writer.VortexReads.readAllLongs;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// End-to-end tests for the [WriteOptions#editions()] guard (issue #301): [VortexWriter]'s
/// backstop check in `registerEncodingIds`, which fires for selection paths that don't consult
/// [io.github.dfa1.vortex.writer.encode.EncodeContext#excluded()] at all — e.g. a forced,
/// single-candidate explicit encoder list, as used here. The graceful-fallback filtering behavior
/// for cost-based competitions is covered separately by
/// `io.github.dfa1.vortex.writer.encode.MaskedValidityCascadeEditionExclusionTest`.
///
/// The only escape hatch is turning the guard off entirely, as Rust's `disable_editions()` does:
/// an encoding in no edition is not reachable any other way (see
/// [#withoutEditions_allowsTheForcedEncoder]).
class WriterEditionGuardTest {

    private static final DType.Struct I64_SCHEMA = new DType.Struct(
            List.of(ColumnName.of("ts")),
            List.of(DTypes.I64),
            false);

    private static ReadRegistry deltaRegistry() {
        return ReadRegistry.builder()
                .register(new io.github.dfa1.vortex.reader.decode.DeltaEncodingDecoder())
                .register(new io.github.dfa1.vortex.reader.decode.PrimitiveEncodingDecoder())
                .build();
    }

    @Test
    void defaultGuard_forcedOutOfEditionEncoder_throwsNamingIdAndEdition(@TempDir Path tmp) {
        // Given — fastlanes.delta is in preview2026.08.0, so outside the default core2026.08.3 guard;
        // at depth 0 the explicit single-encoder list forces findEncoder's first-match dispatch
        // straight to it, bypassing CascadingCompressor's exclusion-aware competition entirely
        Path file = tmp.resolve("delta_guarded.vtx");
        long[] data = {100L, 105L, 110L, 115L, 120L};
        Map<ColumnName, Object> chunk = Map.of(ColumnName.of("ts"), data);

        // When / Then — the batch is buffered for repartitioning (#470), so the guard fires by close
        assertThatThrownBy(() -> {
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, I64_SCHEMA, WriteOptions.cascading(0),
                         List.of(new DeltaEncodingEncoder()))) {
                sut.writeChunk(chunk);
            }
        })
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("fastlanes.delta")
                    .hasMessageContaining("core2026.08.3")
                    .hasMessageContaining("it joins preview2026.08.0")
                    .hasMessageContaining("withEdition");
    }

    @Test
    void withoutEditions_allowsTheForcedEncoder(@TempDir Path tmp) throws IOException {
        // Given — the guard turned off, as Rust's disable_editions()
        Path file = tmp.resolve("delta_no_editions.vtx");
        long[] data = {100L, 105L, 110L, 115L, 120L};
        WriteOptions options = WriteOptions.defaults().withoutEditions();

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I64_SCHEMA, options, List.of(new DeltaEncodingEncoder()))) {
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        try (var vf = VortexReader.open(file, deltaRegistry())) {
            assertThat(readAllLongs(vf, "ts")).isEqualTo(data);
        }
    }

    /// A custom encoder list is the whole candidate set, even with the guard off: Rust 0.97's
    /// `vortex.patched.integer` has no encoder a caller could list, only sparse's refine writes it,
    /// so a writer holding just primitive and sparse keeps sparse rather than emit an id (and a
    /// `vortex.constant` base) the caller's read registry may not decode.
    @Test
    void withoutEditions_customEncoders_neverRefineToPatched(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("sparse_custom.vtx");
        long[] data = new long[4096];
        java.util.Arrays.fill(data, 7L);
        data[100] = 1_000_000L;
        data[3000] = 2_000_000L;
        WriteOptions options = WriteOptions.defaults().withoutEditions();

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I64_SCHEMA, options,
                     List.of(new io.github.dfa1.vortex.writer.encode.PrimitiveEncodingEncoder(),
                             new io.github.dfa1.vortex.writer.encode.SparseEncodingEncoder()))) {
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        try (var vf = VortexReader.open(file)) {
            assertThat(UsedEncodings.of(vf)).contains(io.github.dfa1.vortex.core.model.EncodingId.VORTEX_SPARSE)
                    .doesNotContain(io.github.dfa1.vortex.core.model.EncodingId.VORTEX_PATCHED_INTEGER);
            assertThat(readAllLongs(vf, "ts")).isEqualTo(data);
        }
    }

    /// Delta joins the cascade like Rust's `DeltaScheme`: registered, but in `preview2026.08.0`, so
    /// only offered when that edition is enabled or editions are disabled (issue #410). Default
    /// writes must never emit it, even on data it would win.
    @Test
    void cascading_defaultEditions_neverEmitDelta(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("delta_default.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I64_SCHEMA, WriteOptions.cascading(3))) {
            sut.writeChunk(Map.of(ColumnName.of("ts"), jitteredTimestamps()));
        }

        // Then
        try (var vf = VortexReader.open(file)) {
            assertThat(UsedEncodings.of(vf)).isNotEmpty().doesNotContain(io.github.dfa1.vortex.core.model.EncodingId.FASTLANES_DELTA);
        }
    }

    @Test
    void cascading_withoutEditions_picksDeltaOnJitteredTimestamps(@TempDir Path tmp) throws IOException {
        // Given — ~1s ticks with sub-second jitter: FoR needs the whole span (~23 bits), the
        // transposed deltas only the jitter around the lane stride
        Path file = tmp.resolve("delta_no_editions_cascade.vtx");
        long[] data = jitteredTimestamps();
        WriteOptions options = WriteOptions.cascading(3).withoutEditions();

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I64_SCHEMA, options)) {
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        try (var vf = VortexReader.open(file)) {
            assertThat(UsedEncodings.of(vf)).contains(io.github.dfa1.vortex.core.model.EncodingId.FASTLANES_DELTA);
            assertThat(readAllLongs(vf, "ts")).isEqualTo(data);
        }
    }

    /// Rust 0.95 moved delta into `preview2026.08.0`, and its compressor offers `DeltaScheme`
    /// whenever the enabled editions allow it (`delta_follows_editions_in_all_writer_presets`), so
    /// enabling preview next to the default core edition is enough.
    @Test
    void cascading_previewEdition_picksDeltaOnJitteredTimestamps(@TempDir Path tmp) throws IOException {
        // Given
        Path file = tmp.resolve("delta_preview_cascade.vtx");
        long[] data = jitteredTimestamps();
        WriteOptions options = WriteOptions.cascading(3).withEdition(Editions.PREVIEW_2026_08_0);

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, I64_SCHEMA, options)) {
            sut.writeChunk(Map.of(ColumnName.of("ts"), data));
        }

        // Then
        try (var vf = VortexReader.open(file)) {
            assertThat(UsedEncodings.of(vf)).contains(io.github.dfa1.vortex.core.model.EncodingId.FASTLANES_DELTA);
            assertThat(readAllLongs(vf, "ts")).isEqualTo(data);
        }
    }

    private static long[] jitteredTimestamps() {
        java.util.Random random = new java.util.Random(7);
        long[] data = new long[8_192];
        for (int i = 0; i < data.length; i++) {
            data[i] = 1_700_000_000_000L + i * 1_000L + random.nextInt(1_000);
        }
        return data;
    }

    /// The edition policy must reach candidates an encoder keeps privately: Sparse compresses a
    /// validity bitmap's patch indices over its own list, which offers `fastlanes.delta`. Before,
    /// only the writer's own encoder lists were excluded, so once cascading delta could win there
    /// a default-edition write failed with "fastlanes.delta: outside the configured edition(s)".
    @Test
    void cascading_defaultEditions_privateCandidateListsHonorTheEdition(@TempDir Path tmp) throws IOException {
        // Given — a nullable column with a periodic null pattern: its validity goes sparse, and
        // the regular patch indices are exactly what delta compresses best
        DType.Struct schema = new DType.Struct(List.of(ColumnName.of("s")), List.of(new DType.Utf8(true)), false);
        String[] categories = {"alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta"};
        java.util.Random random = new java.util.Random(42);
        String[] data = new String[50_000];
        for (int i = 0; i < data.length; i++) {
            data[i] = i % 10 == 0 ? null : categories[random.nextInt(categories.length)];
        }
        Path file = tmp.resolve("sparse_validity.vtx");

        // When
        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var sut = VortexWriter.create(ch, schema, WriteOptions.cascading(3).withGlobalDict(false))) {
            sut.writeChunk(Map.of(ColumnName.of("s"), data));
        }

        // Then
        try (var vf = VortexReader.open(file)) {
            assertThat(UsedEncodings.of(vf)).isNotEmpty().doesNotContain(io.github.dfa1.vortex.core.model.EncodingId.FASTLANES_DELTA);
        }
    }

    /// Extension dtypes are edition members too (#827): Rust's writer refuses `vortex.duration`
    /// outside `unstable2026.10.0`, and `vortex.uuid` before `core2026.08.3`, when the writer is
    /// created rather than once data is written.
    @Nested
    class ExtensionDtypes {

        @ParameterizedTest(name = "{0}")
        @MethodSource("refusedSchemas")
        void refusesADtypeOutsideTheEnabledEditions(String name, DType dtype, WriteOptions options, String joins,
                                                   @TempDir Path tmp) {
            // Given
            DType.Struct schema = new DType.Struct(List.of(ColumnName.of("c")), List.of(dtype), false);

            // When / Then
            assertThatThrownBy(() -> create(tmp, schema, options))
                    .isInstanceOf(VortexException.class)
                    .hasMessageContaining("outside the configured edition(s)")
                    .hasMessageContaining("it joins " + joins);
        }

        static Stream<Arguments> refusedSchemas() {
            DType uuid = new DType.Extension(ExtensionId.VORTEX_UUID, new DType.FixedSizeList(DTypes.U8, 16, false),
                    OpaqueMetadata.EMPTY, false);
            return Stream.of(
                    Arguments.of("duration, default editions", DurationDtype.of(false), WriteOptions.defaults(),
                            "unstable2026.10.0"),
                    Arguments.of("duration nested in a list", new DType.List(DurationDtype.of(false), false),
                            WriteOptions.defaults(), "unstable2026.10.0"),
                    Arguments.of("uuid before core2026.08.3", uuid,
                            WriteOptions.defaults().withEdition(Editions.CORE_2026_08_0), "core2026.08.3"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("admittedSchemas")
        void admitsADtypeAnEnabledEditionHasOrNoneDeclares(String name, DType dtype, WriteOptions options,
                                                         @TempDir Path tmp) throws IOException {
            // Given
            DType.Struct schema = new DType.Struct(List.of(ColumnName.of("c")), List.of(dtype), false);

            // When / Then: the writer is created and closed without a row
            create(tmp, schema, options);
        }

        static Stream<Arguments> admittedSchemas() {
            return Stream.of(
                    Arguments.of("duration under unstable2026.10.0", DurationDtype.of(false),
                            WriteOptions.defaults().withEdition(Editions.UNSTABLE_2026_10_0)),
                    Arguments.of("duration with the guard off", DurationDtype.of(false),
                            WriteOptions.defaults().withoutEditions()),
                    Arguments.of("date under the default core edition", dateDtype(), WriteOptions.defaults()),
                    // declared by Rust's vortex-json crate, which the catalog does not model (#548)
                    Arguments.of("json, in no declared edition", new DType.Extension(ExtensionId.VORTEX_JSON,
                            DTypes.UTF8, OpaqueMetadata.EMPTY, false), WriteOptions.defaults()));
        }

        private static DType dateDtype() {
            return new DType.Extension(ExtensionId.VORTEX_DATE, DTypes.I32, new TimeUnitMetadata(TimeUnit.Days), false);
        }

        private static void create(Path tmp, DType.Struct schema, WriteOptions options) throws IOException {
            try (var ch = FileChannel.open(tmp.resolve("ext.vtx"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var sut = VortexWriter.create(ch, schema, options)) {
                assertThat(sut).isNotNull();
            }
        }
    }
}

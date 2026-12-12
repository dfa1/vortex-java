package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.model.EncodingId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/// Rust 0.97's bitmap compression picks by its own estimates, not by measured size: run-end at
/// `runs × (end width + 0.125)` bytes, the end as wide as the row count; sparse at
/// `exceptions × index width + 4`, the index as wide as the last exception; the plain bitmap when
/// neither beats it. The cases mirror Rust's `boolean.rs` tests (#12258).
class BitmapCompressorTest {

    @Test
    void aFewScatteredNullsAreSparseWithConstantPatchValues() {
        // Given — 3 nulls in 4000 rows: 7 runs would cost 57 bytes, 3 exceptions 14
        boolean[] validity = new boolean[4000];
        Arrays.fill(validity, true);
        validity[10] = false;
        validity[1999] = false;
        validity[3500] = false;

        // When
        EncodeResult result = BitmapCompressor.compress(validity, EncodeTestHelper.testCtx());

        // Then — the patch values are all the minority value, so one constant
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_SPARSE);
        assertThat(result.rootNode().children()[1].encodingId()).isEqualTo(EncodingId.VORTEX_CONSTANT);
    }

    @Test
    void aLoneExceptionAtRowZeroIsTwoRuns() {
        // Given — one null, at row 0, as a dict values pool's null entry sits: two runs with u8 ends
        // cost 2.25 bytes, one exception a 1-byte index plus 4 bytes of scalars, so Rust 0.97 picks
        // run-end where 0.95, pricing the run at 8.125 bytes, picked sparse
        boolean[] validity = new boolean[100];
        Arrays.fill(validity, true);
        validity[0] = false;

        // When
        EncodeResult result = BitmapCompressor.compress(validity, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_RUNEND);
    }

    /// Rust drops an all-true bitmap once `constant(true)` is smaller: 3 bitmap bytes, from 17
    /// rows. A nullable array the compressor saw with no null then has no validity child.
    @ParameterizedTest(name = "{0} rows, one null: {1}, constant excluded: {2}")
    @CsvSource({"16, false, false, false", "17, false, false, true", "4000, false, false, true",
            "4000, true, false, false",
            // with vortex.constant excluded Rust's resolve_all_valid_bitmap keeps the bitmap
            "4000, false, true, false"})
    void anAllValidBitmapIsDroppedOnceAConstantIsSmaller(int rows, boolean oneNull, boolean constantExcluded,
                                                         boolean expected) {
        // Given
        boolean[] validity = new boolean[rows];
        Arrays.fill(validity, true);
        validity[rows - 1] = !oneNull;
        EncodeContext ctx = EncodeTestHelper.testCtx();
        if (constantExcluded) {
            ctx = ctx.withExcluded(Set.of(EncodingId.VORTEX_CONSTANT));
        }

        // When
        boolean result = BitmapCompressor.isAllValid(validity, ctx);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    @Test
    void longRunsAreRunEnd() {
        // Given — 4 runs of 1000: 33 bytes of runs against 2002 of exceptions and a 500-byte bitmap
        boolean[] validity = new boolean[4000];
        for (int i = 0; i < validity.length; i++) {
            validity[i] = i / 1000 % 2 == 0;
        }

        // When
        EncodeResult result = BitmapCompressor.compress(validity, EncodeTestHelper.testCtx());

        // Then — Rust keeps the run values a plain bitmap
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_RUNEND);
        assertThat(result.rootNode().children()[1].encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
    }

    @Test
    void randomBitsStayABitmap() {
        // Given — about half the rows null at random: every estimate is worse than the bitmap
        Random random = new Random(7);
        boolean[] validity = new boolean[4000];
        for (int i = 0; i < validity.length; i++) {
            validity[i] = random.nextBoolean();
        }

        // When
        EncodeResult result = BitmapCompressor.compress(validity, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_BOOL);
    }

    @Test
    void mediumRunsAreRunEndOnceTheirEndsAreNarrow() {
        // Given — Rust's test_bool_runend_compresses_medium_runs: runs of 24 in 4096 rows, 171 runs
        // at 2.125 bytes (u16 ends) is about 363 bytes against a 512-byte bitmap; at 0.95's 8.125
        // bytes a run it stayed a bitmap
        boolean[] validity = new boolean[4096];
        for (int i = 0; i < validity.length; i++) {
            validity[i] = i / 24 % 2 == 0;
        }

        // When
        EncodeResult result = BitmapCompressor.compress(validity, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_RUNEND);
    }

    @Test
    void scatteredExceptionsAreSparseOnceTheirIndicesAreNarrow() {
        // Given — Rust's test_bool_sparse_prices_u16_indices_at_65536_rows: 2979 exceptions with
        // u16 indices are about 5962 bytes against an 8192-byte bitmap; at 0.95's 4 bytes an index
        // it stayed a bitmap
        boolean[] validity = new boolean[65_536];
        for (int i = 0; i < validity.length; i++) {
            validity[i] = i % 22 == 0;
        }

        // When
        EncodeResult result = BitmapCompressor.compress(validity, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_SPARSE);
    }

    @ParameterizedTest(name = "fill {0}")
    @CsvSource({"false", "true"})
    void exceptionsClusteredEarlyArePricedByTheLastOne(boolean fill) {
        // Given — Rust's test_bool_sparse_prices_clustered_prefix_by_last_patch: 192 exceptions all
        // below row 256 take u8 indices (196 bytes) though 64000 rows would need u16, which ranked
        // run-end (272 bytes) first
        boolean[] validity = new boolean[64_000];
        for (int i = 0; i < validity.length; i++) {
            validity[i] = (i < 256 && i % 4 != 3) ^ fill;
        }

        // When
        EncodeResult result = BitmapCompressor.compress(validity, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().encodingId()).isEqualTo(EncodingId.VORTEX_SPARSE);
    }

    @Test
    void theRunEndsTakeNoPositionScheme() {
        // Given — 4 long runs: the ends 1000, 2000, 3000, 4000 would otherwise be a candidate for
        // the schemes Rust's monotonic_index_exclusions rules out on a strictly increasing child
        boolean[] validity = new boolean[4000];
        for (int i = 0; i < validity.length; i++) {
            validity[i] = i / 1000 % 2 == 0;
        }

        // When
        EncodeResult result = BitmapCompressor.compress(validity, EncodeTestHelper.testCtx());

        // Then
        assertThat(result.rootNode().children()[0].encodingId())
                .isNotIn(EncodingId.VORTEX_DICT, EncodingId.VORTEX_RUNEND, EncodingId.FASTLANES_RLE,
                        EncodingId.VORTEX_SPARSE);
    }
}

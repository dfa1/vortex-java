package io.github.dfa1.vortex.reader;

import io.github.dfa1.vortex.core.model.ArrayStats;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;
import io.github.dfa1.vortex.reader.compute.Predicate;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// [ScanIterator#provesAll(Predicate, ArrayStats, long, DType)]: a zone whose statistics prove a
/// predicate true for every row skips that predicate's row test. A wrong `true` would return rows
/// the filter rejects, so every case pins the edge on both sides, and every guard (nulls, NaN,
/// inexact bounds) has a case where the bounds alone would wrongly prove the predicate.
class ScanIteratorProvesAllTest {

    private static final DType I64 = DTypes.I64;
    private static final DType NULLABLE_I64 = DTypes.I64.asNullable();
    private static final DType F64 = DTypes.F64;

    // a zone of 100 rows holding values in [10, 20]
    private static final ArrayStats ZONE = stats(10L, true, 20L, true, 0L, null);

    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of("gte at min", new Predicate.Gte(10L), ZONE, I64, true),
                Arguments.of("gte above min", new Predicate.Gte(11L), ZONE, I64, false),
                Arguments.of("gt below min", new Predicate.Gt(9L), ZONE, I64, true),
                Arguments.of("gt at min", new Predicate.Gt(10L), ZONE, I64, false),
                Arguments.of("lte at max", new Predicate.Lte(20L), ZONE, I64, true),
                Arguments.of("lte below max", new Predicate.Lte(19L), ZONE, I64, false),
                Arguments.of("lt above max", new Predicate.Lt(21L), ZONE, I64, true),
                Arguments.of("lt at max", new Predicate.Lt(20L), ZONE, I64, false),
                Arguments.of("between covering", new Predicate.Between(10L, 20L), ZONE, I64, true),
                Arguments.of("between cutting", new Predicate.Between(11L, 20L), ZONE, I64, false),
                Arguments.of("neq outside", new Predicate.Neq(21L), ZONE, I64, true),
                Arguments.of("neq inside", new Predicate.Neq(15L), ZONE, I64, false),
                Arguments.of("eq constant zone", new Predicate.Eq(7L), stats(7L, true, 7L, true, 0L, null), I64, true),
                Arguments.of("eq ranged zone", new Predicate.Eq(10L), ZONE, I64, false),
                // inexact bounds bracket the values: enough for a range, not for equality
                Arguments.of("gte inexact min", new Predicate.Gte(10L), stats(10L, false, 20L, false, 0L, null), I64, true),
                Arguments.of("eq inexact", new Predicate.Eq(7L), stats(7L, false, 7L, false, 0L, null), I64, false),
                // a null row fails every value test, and min/max skip nulls
                Arguments.of("gte nullable with nulls", new Predicate.Gte(10L), stats(10L, true, 20L, true, 3L, null),
                        NULLABLE_I64, false),
                Arguments.of("gte nullable, null count unknown", new Predicate.Gte(10L),
                        stats(10L, true, 20L, true, null, null), NULLABLE_I64, false),
                Arguments.of("gte non-nullable, no null count", new Predicate.Gte(10L),
                        stats(10L, true, 20L, true, null, null), I64, true),
                Arguments.of("is not null, no nulls", new Predicate.IsNotNull(), ZONE, NULLABLE_I64, true),
                Arguments.of("is null, all null", new Predicate.IsNull(), stats(null, false, null, false, 100L, null),
                        NULLABLE_I64, true),
                Arguments.of("is null, some null", new Predicate.IsNull(), stats(10L, true, 20L, true, 3L, null),
                        NULLABLE_I64, false),
                // min/max skip NaN, which orders below -inf or above +inf by its sign: a zone that may
                // hold one has no bound either way
                Arguments.of("lte float, no NaN", new Predicate.Lte(20.0), stats(10.0, true, 20.0, true, 0L, 0L), F64, true),
                Arguments.of("lte float, NaN count unknown", new Predicate.Lte(20.0),
                        stats(10.0, true, 20.0, true, 0L, null), F64, false),
                Arguments.of("gte float with NaN, maybe -NaN", new Predicate.Gte(10.0), stats(10.0, true, 20.0, true, 0L, 2L), F64,
                        false),
                Arguments.of("and both", new Predicate.And(new Predicate.Gte(10L), new Predicate.Lte(20L)), ZONE, I64, true),
                Arguments.of("and one", new Predicate.And(new Predicate.Gte(10L), new Predicate.Lte(19L)), ZONE, I64, false),
                Arguments.of("or one", new Predicate.Or(new Predicate.Gte(30L), new Predicate.Lte(20L)), ZONE, I64, true),
                Arguments.of("missing stats", new Predicate.Gte(0L), ArrayStats.empty(), I64, false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void provesAll(String name, Predicate predicate, ArrayStats stats, DType dtype, boolean expected) {
        // Given: a 100-row zone with `stats`

        // When
        boolean result = ScanIterator.provesAll(predicate, stats, 100, dtype);

        // Then
        assertThat(result).isEqualTo(expected);
    }

    private static ArrayStats stats(Object min, boolean minExact, Object max, boolean maxExact, Long nullCount,
            Long nanCount) {
        return new ArrayStats(min, minExact, max, maxExact, null, null, null, null, nullCount, null, nanCount);
    }
}

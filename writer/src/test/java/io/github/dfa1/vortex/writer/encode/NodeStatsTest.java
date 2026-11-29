package io.github.dfa1.vortex.writer.encode;

import io.github.dfa1.vortex.core.proto.ProtoScalarValue;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class NodeStatsTest {

    /// Rust's `StatsSet::set` replaces one stat at a time: what the overriding stats carry wins, and
    /// every stat they leave unset keeps the node's own (FSST's codes offsets keep the null count and
    /// size their compression cached while validation sets the sorted flag and the bounds, #708).
    @Test
    void overriddenBy_replacesOnlyTheStatsTheOtherCarries() {
        // Given
        NodeStats sut = new NodeStats(ProtoScalarValue.ofUint64Value(1L), ProtoScalarValue.ofUint64Value(9L), false,
                null, true, 0L, 80L, null);
        NodeStats set = new NodeStats(ProtoScalarValue.ofUint64Value(0L), ProtoScalarValue.ofUint64Value(30L), null,
                true, null, null, null, null);

        // When
        NodeStats result = sut.overriddenBy(set);

        // Then
        assertThat(result).isEqualTo(new NodeStats(ProtoScalarValue.ofUint64Value(0L),
                ProtoScalarValue.ofUint64Value(30L), false, true, true, 0L, 80L, null));
    }

    @Test
    void overriddenBy_none_keepsEveryStat() {
        // Given
        NodeStats sut = new NodeStats(null, null, false, null, null, 0L, 80L, null);

        // When
        NodeStats result = sut.overriddenBy(NodeStats.NONE);

        // Then
        assertThat(result).isEqualTo(sut);
    }
}

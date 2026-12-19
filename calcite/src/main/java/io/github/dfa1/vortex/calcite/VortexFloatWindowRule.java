package io.github.dfa1.vortex.calcite;

import org.apache.calcite.adapter.enumerable.EnumerableRules;
import org.apache.calcite.plan.Convention;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.rel.RelCollation;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.convert.ConverterRule;
import org.apache.calcite.rel.core.Window;
import org.apache.calcite.rel.logical.LogicalWindow;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexWindowBound;
import org.apache.calcite.rex.RexWindowBounds;
import org.apache.calcite.sql.SqlAggFunction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/// Windows over floats as DuckDB computes them: a window `MIN`/`MAX` takes `NaN` as the largest value
/// (#908), and a window ordered by a float holding `NaN` or an infinity answers instead of failing in
/// Calcite's `BigDecimal` comparator (#909). Each float order key gets a `BIGINT` key column
/// ([FloatOrder#KEY_FUNCTION]) appended to the window's input, the window orders by it instead, and a float
/// `MIN`/`MAX` becomes the total-order aggregate [VortexFloatExtremesRule] uses; the keys are projected
/// away after. Done in the conversion, replacing Calcite's window converter, for the reason
/// [VortexFloatExtremesRule] gives. A `RANGE` frame with an offset keeps its float order key, which
/// its bound is arithmetic on.
// Same justification as VortexAggregatePushDownRule: the classic operand() constructor is deprecated
// but needs no Immutables-annotated Config, which ConverterRule's would drag into the compile.
@SuppressWarnings("deprecation")
final class VortexFloatWindowRule extends RelOptRule {

    /// The replacement for [EnumerableRules#ENUMERABLE_WINDOW_RULE], which it delegates to.
    static final VortexFloatWindowRule INSTANCE = new VortexFloatWindowRule();

    private static final ConverterRule CALCITE_WINDOW = EnumerableRules.ENUMERABLE_WINDOW_RULE;

    private VortexFloatWindowRule() {
        super(operand(LogicalWindow.class, Convention.NONE, any()), "VortexEnumerableWindowRule");
    }

    /// Replaces Calcite's window converter in `planner`, when it has it.
    ///
    /// @param planner the planner a Vortex scan registers on
    static void register(RelOptPlanner planner) {
        if (planner.removeRule(CALCITE_WINDOW)) {
            planner.addRule(INSTANCE);
        }
    }

    @Override
    public void onMatch(RelOptRuleCall call) {
        RelNode converted = convert(call.rel(0));
        if (converted != null) {
            call.transformTo(converted);
        }
    }

    private static RelNode convert(LogicalWindow window) {
        RelNode input = window.getInput();
        int width = input.getRowType().getFieldCount();
        Map<Integer, Integer> keys = FloatOrder.keyColumns(input.getRowType(),
                window.groups.stream().filter(VortexFloatWindowRule::keysOrder).map(g -> g.orderKeys).toList());
        boolean extremes = window.groups.stream().flatMap(g -> g.aggCalls.stream())
                .anyMatch(a -> totalOrder(a) != null);
        if (keys.isEmpty() && !extremes) {
            return CALCITE_WINDOW.convert(window);
        }
        RexBuilder rex = window.getCluster().getRexBuilder();
        RelNode keyedInput = FloatOrder.withKeys(rex, input, keys);
        // a constant is an input ref past the input's columns, so the key columns shift it
        int shift = keys.size();
        RexShuttle shiftConstants = new RexShuttle() {
            @Override
            public RexNode visitInputRef(RexInputRef ref) {
                return ref.getIndex() < width ? ref : new RexInputRef(ref.getIndex() + shift, ref.getType());
            }
        };
        RelDataTypeFactory types = window.getCluster().getTypeFactory();
        RelDataTypeFactory.Builder rowType = types.builder().addAll(keyedInput.getRowType().getFieldList());
        List<RelDataTypeField> aggFields = window.getRowType().getFieldList().subList(width, window.getRowType().getFieldCount());
        List<Window.Group> groups = new ArrayList<>();
        int aggField = 0;
        for (Window.Group group : window.groups) {
            List<Window.RexWinAggCall> calls = new ArrayList<>();
            for (Window.RexWinAggCall a : group.aggCalls) {
                Window.RexWinAggCall call = rewrite(a, shiftConstants.apply(a.getOperands()), types);
                calls.add(call);
                rowType.add(aggFields.get(aggField++).getName(), call.getType());
            }
            RelCollation order = keysOrder(group) ? FloatOrder.rekey(group.orderKeys, keys) : group.orderKeys;
            groups.add(new Window.Group(group.keys, group.isRows, shift(group.lowerBound, shiftConstants),
                    shift(group.upperBound, shiftConstants), group.exclude, order, calls));
        }
        RelNode converted = CALCITE_WINDOW.convert(LogicalWindow.create(window.getTraitSet(), keyedInput,
                window.getConstants(), rowType.build(), groups));
        if (converted == null) {
            return null;
        }
        // the input's columns, then each aggregate past the keys, cast back to the type the plan expects
        return FloatOrder.castBack(rex, converted, window.getRowType(), i -> i < width ? i : i + shift);
    }

    /// `call` over `operands`, a float `MIN`/`MAX` taking the total-order aggregate.
    private static Window.RexWinAggCall rewrite(Window.RexWinAggCall call, List<RexNode> operands,
                                                RelDataTypeFactory types) {
        SqlAggFunction totalOrder = totalOrder(call);
        if (totalOrder == null) {
            return new Window.RexWinAggCall(call.getParserPosition(), (SqlAggFunction) call.getOperator(),
                    call.getType(), operands, call.ordinal, call.distinct, call.ignoreNulls);
        }
        return new Window.RexWinAggCall(call.getParserPosition(), totalOrder,
                VortexFloatExtremesRule.totalOrderType(types), operands, call.ordinal, call.distinct, call.ignoreNulls);
    }

    private static SqlAggFunction totalOrder(Window.RexWinAggCall call) {
        return VortexFloatExtremesRule.totalOrder(call.getKind(),
                call.getOperands().stream().map(RexNode::getType).toList());
    }

    /// Whether a group may order by keys: a `RANGE` frame with an offset is arithmetic on its order
    /// key, which a key would not keep.
    private static boolean keysOrder(Window.Group group) {
        return group.isRows || group.lowerBound.getOffset() == null && group.upperBound.getOffset() == null;
    }

    private static RexWindowBound shift(RexWindowBound bound, RexShuttle shuttle) {
        RexNode offset = bound.getOffset();
        if (offset == null) {
            return bound;
        }
        RexNode shifted = offset.accept(shuttle);
        return bound.isPreceding() ? RexWindowBounds.preceding(shifted) : RexWindowBounds.following(shifted);
    }
}

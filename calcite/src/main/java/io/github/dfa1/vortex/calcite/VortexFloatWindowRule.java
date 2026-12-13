package io.github.dfa1.vortex.calcite;

import org.apache.calcite.adapter.enumerable.EnumerableProject;
import org.apache.calcite.adapter.enumerable.EnumerableRules;
import org.apache.calcite.plan.Convention;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelFieldCollation;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.convert.ConverterRule;
import org.apache.calcite.rel.core.Window;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.logical.LogicalWindow;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexWindowBound;
import org.apache.calcite.rex.RexWindowBounds;
import org.apache.calcite.sql.SqlAggFunction;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.type.SqlTypeName;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Windows over floats as DuckDB computes them: a window `MIN`/`MAX` takes `NaN` as the largest value
/// (#908), and a window ordered by a float holding `NaN` or an infinity answers instead of failing in
/// Calcite's `BigDecimal` comparator (#909). Each float order key gets a `BIGINT` key column
/// ([FloatOrder#KEY]) appended to the window's input, the window orders by it instead, and a float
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
        List<RelDataTypeField> fields = input.getRowType().getFieldList();
        int width = fields.size();
        // the float order keys to key, in first-seen order: each gets a column after the input's
        Map<Integer, Integer> keyColumns = new LinkedHashMap<>();
        boolean extremes = false;
        for (Window.Group group : window.groups) {
            if (keysOrder(group)) {
                for (RelFieldCollation c : group.orderKeys.getFieldCollations()) {
                    if (FloatOrder.isFloat(fields.get(c.getFieldIndex()).getType())) {
                        keyColumns.putIfAbsent(c.getFieldIndex(), width + keyColumns.size());
                    }
                }
            }
            extremes |= group.aggCalls.stream().anyMatch(a -> isFloatExtreme(a));
        }
        if (keyColumns.isEmpty() && !extremes) {
            return CALCITE_WINDOW.convert(window);
        }
        RexBuilder rex = window.getCluster().getRexBuilder();
        RelDataTypeFactory types = window.getCluster().getTypeFactory();
        List<RexNode> keyed = new ArrayList<>(rex.identityProjects(input.getRowType()));
        keyColumns.keySet().forEach(column -> keyed.add(FloatOrder.key(rex, rex.makeInputRef(input, column))));
        RelNode keyedInput = LogicalProject.create(input, List.of(), keyed, (List<String>) null, Set.of());
        // a constant is an input ref past the input's columns, so the key columns shift it
        int shift = keyColumns.size();
        RexShuttle shiftConstants = new RexShuttle() {
            @Override
            public RexNode visitInputRef(RexInputRef ref) {
                return ref.getIndex() < width ? ref : new RexInputRef(ref.getIndex() + shift, ref.getType());
            }
        };
        RelDataType nullableDouble = types.createTypeWithNullability(
                types.createSqlType(SqlTypeName.DOUBLE), true);
        List<Window.Group> groups = new ArrayList<>();
        RelDataTypeFactory.Builder rowType = types.builder().addAll(keyedInput.getRowType().getFieldList());
        int aggField = width;
        for (Window.Group group : window.groups) {
            List<RelFieldCollation> order = new ArrayList<>();
            for (RelFieldCollation c : group.orderKeys.getFieldCollations()) {
                Integer key = keysOrder(group) ? keyColumns.get(c.getFieldIndex()) : null;
                order.add(key == null ? c : c.withFieldIndex(key));
            }
            List<Window.RexWinAggCall> calls = new ArrayList<>();
            for (Window.RexWinAggCall a : group.aggCalls) {
                List<RexNode> operands = shiftConstants.apply(a.getOperands());
                Window.RexWinAggCall shifted;
                if (isFloatExtreme(a)) {
                    shifted = new Window.RexWinAggCall(a.getParserPosition(),
                            VortexFloatExtremesRule.totalOrder(a.getKind()), nullableDouble, operands, a.ordinal,
                            a.distinct, a.ignoreNulls);
                } else {
                    shifted = new Window.RexWinAggCall(a.getParserPosition(), (SqlAggFunction) a.getOperator(), a.getType(),
                            operands, a.ordinal, a.distinct, a.ignoreNulls);
                }
                calls.add(shifted);
                rowType.add(window.getRowType().getFieldList().get(aggField++).getName(), shifted.getType());
            }
            groups.add(new Window.Group(group.keys, group.isRows, shift(group.lowerBound, shiftConstants),
                    shift(group.upperBound, shiftConstants), group.exclude, RelCollations.of(order), calls));
        }
        LogicalWindow keyedWindow = LogicalWindow.create(window.getTraitSet(), keyedInput, window.getConstants(),
                rowType.build(), groups);
        RelNode converted = CALCITE_WINDOW.convert(keyedWindow);
        if (converted == null) {
            return null;
        }
        // the input's columns, then each aggregate cast back to the type the plan expects
        List<RexNode> projects = new ArrayList<>();
        List<RelDataTypeField> outFields = window.getRowType().getFieldList();
        for (int i = 0; i < outFields.size(); i++) {
            RexNode ref = rex.makeInputRef(converted, i < width ? i : i + shift);
            RelDataType type = outFields.get(i).getType();
            projects.add(ref.getType().equals(type) ? ref : rex.makeAbstractCast(type, ref, false));
        }
        return EnumerableProject.create(converted, projects, window.getRowType());
    }

    /// Whether a group may order by keys: a `RANGE` frame with an offset is arithmetic on its order
    /// key, which a key would not keep.
    private static boolean keysOrder(Window.Group group) {
        return group.isRows || group.lowerBound.getOffset() == null && group.upperBound.getOffset() == null;
    }

    private static boolean isFloatExtreme(Window.RexWinAggCall call) {
        return (call.getKind() == SqlKind.MIN || call.getKind() == SqlKind.MAX) && call.getOperands().size() == 1
                && FloatOrder.isFloat(call.getOperands().getFirst().getType());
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

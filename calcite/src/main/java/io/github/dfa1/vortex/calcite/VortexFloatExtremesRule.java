package io.github.dfa1.vortex.calcite;

import org.apache.calcite.adapter.enumerable.EnumerableRules;
import org.apache.calcite.plan.Convention;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.convert.ConverterRule;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.schema.impl.AggregateFunctionImpl;
import org.apache.calcite.sql.SqlAggFunction;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeTransforms;
import org.apache.calcite.sql.validate.SqlUserDefinedAggFunction;
import org.apache.calcite.util.Optionality;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/// `MIN`/`MAX` of a float as DuckDB computes them: `NaN` above every value, so `MAX` is `NaN` when
/// any value is and `MIN` when all are. Calcite's own compare with `<`/`>`, which `NaN` never
/// satisfies: they skip it, and over only `NaN` return their `Double.MAX_VALUE` seed. The aggregate
/// is converted to its enumerable form with such calls swapped for aggregates ordering by
/// [Double#compare(double, double)], the total order the pushed filters use, then cast back to the
/// original type. Done in the conversion, replacing Calcite's two aggregate converter rules, rather
/// than as a logical rewrite: that would only add an alternative the planner may pass over, miss the
/// aggregates the planner makes itself, and hide `MIN`/`MAX` from the statistics push-down
/// ([VortexAggregatePushDownRule]), which still answers a column proven to hold no `NaN`.
// Same justification as VortexAggregatePushDownRule: the classic operand() constructor is deprecated
// but needs no Immutables-annotated Config, which ConverterRule's would drag into the compile.
@SuppressWarnings("deprecation")
final class VortexFloatExtremesRule extends RelOptRule {

    /// The replacements for [EnumerableRules#ENUMERABLE_AGGREGATE_RULE] and
    /// [EnumerableRules#ENUMERABLE_SORTED_AGGREGATE_RULE], which they delegate to.
    static final List<VortexFloatExtremesRule> RULES = List.of(
            new VortexFloatExtremesRule(EnumerableRules.ENUMERABLE_AGGREGATE_RULE, "VortexEnumerableAggregateRule"),
            new VortexFloatExtremesRule(EnumerableRules.ENUMERABLE_SORTED_AGGREGATE_RULE,
                    "VortexEnumerableSortedAggregateRule"));

    private static final SqlAggFunction TOTAL_MIN = function("VORTEX_TOTAL_MIN", TotalMin.class);
    private static final SqlAggFunction TOTAL_MAX = function("VORTEX_TOTAL_MAX", TotalMax.class);

    private final ConverterRule delegate;

    private VortexFloatExtremesRule(ConverterRule delegate, String name) {
        super(operand(LogicalAggregate.class, Convention.NONE, any()), name);
        this.delegate = delegate;
    }

    /// Replaces each of Calcite's aggregate converters `planner` has with its wrapper; one it lacks
    /// (the sorted one is not a default rule) stays absent, so no plan shape is added.
    ///
    /// @param planner the planner a Vortex scan registers on
    static void register(RelOptPlanner planner) {
        for (VortexFloatExtremesRule rule : RULES) {
            if (planner.removeRule(rule.delegate)) {
                planner.addRule(rule);
            }
        }
    }

    private static SqlAggFunction function(String name, Class<?> implementation) {
        return new SqlUserDefinedAggFunction(new SqlIdentifier(name, SqlParserPos.ZERO), SqlKind.OTHER_FUNCTION,
                ReturnTypes.cascade(ReturnTypes.explicit(SqlTypeName.DOUBLE), SqlTypeTransforms.FORCE_NULLABLE), null,
                null, AggregateFunctionImpl.create(implementation), false, false, Optionality.FORBIDDEN);
    }

    @Override
    public void onMatch(RelOptRuleCall call) {
        RelNode converted = convert(call.rel(0));
        if (converted != null) {
            call.transformTo(converted);
        }
    }

    /// The total-order aggregate standing in for an aggregate of `kind` over `operands`: `MIN`/`MAX` of
    /// one float. A window's `MIN`/`MAX` ([VortexFloatWindowRule]) takes it too.
    ///
    /// @param kind     the aggregate's kind
    /// @param operands the types of its operands
    /// @return the aggregate ordering by [FloatOrder.Key], or `null` when the call keeps its own
    static SqlAggFunction totalOrder(SqlKind kind, List<RelDataType> operands) {
        if (operands.size() != 1 || !FloatOrder.isFloat(operands.getFirst())) {
            return null;
        }
        return switch (kind) {
            case MIN -> TOTAL_MIN;
            case MAX -> TOTAL_MAX;
            default -> null;
        };
    }

    /// The type [#totalOrder(SqlKind, List)]'s aggregates return.
    ///
    /// @param types the type factory
    /// @return a nullable `DOUBLE`
    static RelDataType totalOrderType(RelDataTypeFactory types) {
        return types.createTypeWithNullability(types.createSqlType(SqlTypeName.DOUBLE), true);
    }

    private RelNode convert(LogicalAggregate aggregate) {
        RexBuilder rex = aggregate.getCluster().getRexBuilder();
        // an aggregate's own float ordering (WITHIN GROUP) sorts on a key column appended to its input,
        // as Calcite's comparator fails on a NaN or an infinity (#909)
        Map<Integer, Integer> keys = FloatOrder.keyColumns(aggregate.getInput().getRowType(),
                aggregate.getAggCallList().stream().map(a -> a.collation).toList());
        RelNode input = FloatOrder.withKeys(rex, aggregate.getInput(), keys);
        List<AggregateCall> calls = new ArrayList<>();
        for (AggregateCall call : aggregate.getAggCallList()) {
            AggregateCall agg = call.withCollation(FloatOrder.rekey(call.collation, keys));
            SqlAggFunction totalOrder = totalOrder(agg.getAggregation().getKind(),
                    agg.getArgList().stream().map(i -> input.getRowType().getFieldList().get(i).getType()).toList());
            if (totalOrder != null) {
                agg = AggregateCall.create(totalOrder, agg.isDistinct(), agg.getArgList(), agg.filterArg, input,
                        totalOrderType(aggregate.getCluster().getTypeFactory()), agg.getName());
            }
            calls.add(agg);
        }
        if (keys.isEmpty() && calls.equals(aggregate.getAggCallList())) {
            return delegate.convert(aggregate);
        }
        RelNode converted = delegate.convert(aggregate.copy(aggregate.getTraitSet(), input, aggregate.getGroupSet(),
                aggregate.getGroupSets(), calls));
        if (converted == null) {
            return null;
        }
        // the aggregates return a nullable DOUBLE: cast each back to the type the plan expects
        return FloatOrder.castBack(rex, converted, aggregate.getRowType(), i -> i);
    }

    /// `value` when it orders on the `sign` side of `acc` or ties with it, else `acc`; `null` ignored.
    /// Orders by DuckDB's sort key ([FloatOrder.Key]), so a tie (`-0.0` with `0.0`, a `NaN`
    /// with any other) keeps the later value, as DuckDB does.
    private static Double pick(Double acc, Number value, int sign) {
        if (value == null) {
            return acc;
        }
        double v = value.doubleValue();
        if (acc == null) {
            return v;
        }
        int order = Long.compare(FloatOrder.Key.key(v), FloatOrder.Key.key(acc));
        return order == 0 || Integer.signum(order) == sign ? v : acc;
    }

    /// `MIN` in total order: `NaN` only when every value is.
    public static final class TotalMin {

        /// Creates the accumulator factory Calcite instantiates.
        public TotalMin() {
        }

        /// @return no value yet
        public Double init() {
            return null;
        }

        /// @param acc   the smallest value so far, or `null`
        /// @param value the next value (a `REAL` column hands a `float`), `null` ignored
        /// @return the smaller of the two in total order
        public Double add(Double acc, Number value) {
            return pick(acc, value, -1);
        }

        /// @param a one partial result
        /// @param b another
        /// @return the smaller
        public Double merge(Double a, Double b) {
            return add(a, b);
        }

        /// @param acc the accumulator
        /// @return the minimum, `null` over no value
        public Double result(Double acc) {
            return acc;
        }
    }

    /// `MAX` in total order: `NaN` when any value is.
    public static final class TotalMax {

        /// Creates the accumulator factory Calcite instantiates.
        public TotalMax() {
        }

        /// @return no value yet
        public Double init() {
            return null;
        }

        /// @param acc   the largest value so far, or `null`
        /// @param value the next value (a `REAL` column hands a `float`), `null` ignored
        /// @return the larger of the two in total order
        public Double add(Double acc, Number value) {
            return pick(acc, value, 1);
        }

        /// @param a one partial result
        /// @param b another
        /// @return the larger
        public Double merge(Double a, Double b) {
            return add(a, b);
        }

        /// @param acc the accumulator
        /// @return the maximum, `null` over no value
        public Double result(Double acc) {
            return acc;
        }
    }
}

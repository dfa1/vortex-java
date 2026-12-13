package io.github.dfa1.vortex.calcite;

import io.github.dfa1.vortex.reader.compute.Compare;
import org.apache.calcite.adapter.enumerable.EnumerableConvention;
import org.apache.calcite.adapter.enumerable.EnumerableProject;
import org.apache.calcite.adapter.enumerable.EnumerableRules;
import org.apache.calcite.adapter.enumerable.EnumerableSort;
import org.apache.calcite.plan.Convention;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptRule;
import org.apache.calcite.plan.RelOptRuleCall;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelFieldCollation;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.convert.ConverterRule;
import org.apache.calcite.rel.logical.LogicalSort;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.schema.impl.ScalarFunctionImpl;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;

import java.util.ArrayList;
import java.util.List;

/// `ORDER BY` a float as DuckDB orders it: `NaN` above every value, `-0.0` tied with `0.0`. Calcite's
/// sort compares every number as a `BigDecimal`, which holds no `NaN` or infinity, so the query failed
/// (#895). A sort on a float key is converted to its enumerable form over an extra `BIGINT` key per
/// float column, one that orders the floats as DuckDB does, then the keys are projected away. Done in
/// the conversion, replacing Calcite's sort converter rule, for the reason [VortexFloatExtremesRule]
/// gives. A `LIMIT` reaches this rule too: Calcite splits it into a limit over a plain sort.
// Same justification as VortexAggregatePushDownRule: the classic operand() constructor is deprecated
// but needs no Immutables-annotated Config, which ConverterRule's would drag into the compile.
@SuppressWarnings("deprecation")
final class VortexFloatSortRule extends RelOptRule {

    /// The replacement for [EnumerableRules#ENUMERABLE_SORT_RULE], which it delegates to.
    static final VortexFloatSortRule INSTANCE = new VortexFloatSortRule();

    // typed as its public supertype: EnumerableSortRule itself is package-private in Calcite
    private static final ConverterRule CALCITE_SORT = EnumerableRules.ENUMERABLE_SORT_RULE;

    private static final SqlFunction SORT_KEY = new SqlUserDefinedFunction(
            new SqlIdentifier("VORTEX_FLOAT_SORT_KEY", SqlParserPos.ZERO), SqlKind.OTHER_FUNCTION,
            ReturnTypes.BIGINT_NULLABLE, null, null, ScalarFunctionImpl.create(SortKey.class, "of"));

    private VortexFloatSortRule() {
        super(operand(LogicalSort.class, Convention.NONE, any()), "VortexEnumerableSortRule");
    }

    /// Replaces Calcite's sort converter in `planner`, when it has it.
    ///
    /// @param planner the planner a Vortex scan registers on
    static void register(RelOptPlanner planner) {
        if (planner.removeRule(CALCITE_SORT)) {
            planner.addRule(INSTANCE);
        }
    }

    /// Whether `type` is a float, whose `NaN` and `-0.0` SQL here orders as DuckDB does.
    ///
    /// @param type a column or expression type
    /// @return `true` for `REAL`, `FLOAT` and `DOUBLE`
    static boolean isFloat(RelDataType type) {
        return SqlTypeName.APPROX_TYPES.contains(type.getSqlTypeName());
    }

    @Override
    public void onMatch(RelOptRuleCall call) {
        RelNode converted = convert(call.rel(0));
        if (converted != null) {
            call.transformTo(converted);
        }
    }

    private static RelNode convert(LogicalSort sort) {
        RelNode input = sort.getInput();
        List<RelDataTypeField> fields = input.getRowType().getFieldList();
        if (sort.getCollation().getFieldCollations().stream().noneMatch(c -> isFloat(fields.get(c.getFieldIndex()).getType()))) {
            return CALCITE_SORT.convert(sort);
        }
        if (sort.offset != null || sort.fetch != null) {
            return null; // Calcite's limit rule splits it into a limit over a sort with neither
        }
        RexBuilder rex = sort.getCluster().getRexBuilder();
        RelDataTypeFactory types = sort.getCluster().getTypeFactory();
        RelDataType nullableDouble = types.createTypeWithNullability(types.createSqlType(SqlTypeName.DOUBLE), true);
        // the input's columns, then a key per float sort column, which the sort orders by instead
        List<RexNode> keyed = new ArrayList<>(rex.identityProjects(input.getRowType()));
        List<RelFieldCollation> collations = new ArrayList<>();
        for (RelFieldCollation c : sort.getCollation().getFieldCollations()) {
            if (isFloat(fields.get(c.getFieldIndex()).getType())) {
                collations.add(c.withFieldIndex(keyed.size()));
                keyed.add(rex.makeCall(SORT_KEY, rex.makeCast(nullableDouble, rex.makeInputRef(input, c.getFieldIndex()))));
            } else {
                collations.add(c);
            }
        }
        RelNode enumerableInput = convert(input, input.getTraitSet().replace(EnumerableConvention.INSTANCE));
        RelNode sorted = EnumerableSort.create(
                EnumerableProject.create(enumerableInput, keyed, RexUtil.createStructType(types, keyed, null, null)),
                RelCollations.of(collations), null, null);
        // ordered by the sort's own collation on the original columns, which the plan above it requires
        return new EnumerableProject(sort.getCluster(), sort.getTraitSet().replace(EnumerableConvention.INSTANCE),
                sorted, rex.identityProjects(input.getRowType()), sort.getRowType());
    }

    /// The sort key of a float as DuckDB orders it.
    public static final class SortKey {

        private SortKey() {
        }

        /// A `long` ordering as `value` does in DuckDB: every `NaN` above every value, `+Infinity`
        /// included, and `-0.0` equal to `0.0`.
        ///
        /// @param value the float, widened to a double, or `null`
        /// @return its key, `null` for `null`
        public static Long of(Double value) {
            if (value == null) {
                return null;
            }
            return key(value);
        }

        /// [#of(Double)] of a value known not to be `null`.
        ///
        /// @param value the float, widened to a double
        /// @return its key
        static long key(double value) {
            // the canonical NaN's key is above +Infinity's, and both zeros take 0.0's
            double v = Double.isNaN(value) ? Double.NaN : value;
            return Compare.totalOrderKey(v == 0.0 ? 0.0 : v);
        }
    }
}

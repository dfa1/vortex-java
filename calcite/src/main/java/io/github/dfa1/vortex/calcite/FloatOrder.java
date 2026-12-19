package io.github.dfa1.vortex.calcite;

import io.github.dfa1.vortex.reader.compute.Compare;
import org.apache.calcite.adapter.enumerable.EnumerableProject;
import org.apache.calcite.rel.RelCollation;
import org.apache.calcite.rel.RelCollations;
import org.apache.calcite.rel.RelFieldCollation;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.schema.impl.ScalarFunctionImpl;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntUnaryOperator;

/// DuckDB's order of floats, which SQL here follows: every `NaN` equals every other and sorts above
/// every value, `+Infinity` included, and `-0.0` equals `0.0`. Calcite's own operators follow IEEE 754
/// (`NaN` equal to nothing, unordered) and its sort fails on a `NaN`. Each float a comparison or a
/// sort reads is mapped to a `BIGINT` key ([#KEY_FUNCTION]) that orders as the float does in DuckDB, and the
/// key is compared instead, so an ordinary `BIGINT` comparison gives DuckDB's answer.
final class FloatOrder {

    /// `VORTEX_FLOAT_KEY(x)`: the [Key] of a float, `null` for `null`.
    static final SqlFunction KEY_FUNCTION = new SqlUserDefinedFunction(
            new SqlIdentifier("VORTEX_FLOAT_KEY", SqlParserPos.ZERO), SqlKind.OTHER_FUNCTION,
            ReturnTypes.BIGINT_NULLABLE, null, null, ScalarFunctionImpl.create(Key.class, "of"));

    /// The comparisons [#keyComparisons(RexBuilder, RexNode)] keys, Calcite's `SqlKind.COMPARISON`
    /// without `IN` (a list of `=`) and with the `DISTINCT FROM` pair.
    static final Set<SqlKind> COMPARISONS = EnumSet.of(SqlKind.EQUALS, SqlKind.NOT_EQUALS,
            SqlKind.LESS_THAN, SqlKind.LESS_THAN_OR_EQUAL, SqlKind.GREATER_THAN, SqlKind.GREATER_THAN_OR_EQUAL,
            SqlKind.IS_DISTINCT_FROM, SqlKind.IS_NOT_DISTINCT_FROM);

    private FloatOrder() {
    }

    /// Whether `type` is a float, whose `NaN` and `-0.0` SQL here orders as DuckDB does.
    ///
    /// @param type a column or expression type
    /// @return `true` for `REAL`, `FLOAT` and `DOUBLE`
    static boolean isFloat(RelDataType type) {
        return SqlTypeName.APPROX_TYPES.contains(type.getSqlTypeName());
    }

    /// The key of the float `node`: [#KEY_FUNCTION] over it, widened to `DOUBLE` first when narrower.
    ///
    /// @param rex  the builder
    /// @param node a float expression
    /// @return the key expression
    static RexNode key(RexBuilder rex, RexNode node) {
        RexNode value = node;
        if (node.getType().getSqlTypeName() != SqlTypeName.DOUBLE) {
            RelDataType doubleType = rex.getTypeFactory().createSqlType(SqlTypeName.DOUBLE);
            value = rex.makeCast(rex.getTypeFactory().createTypeWithNullability(doubleType, node.getType().isNullable()),
                    node);
        }
        return rex.makeCall(KEY_FUNCTION, value);
    }

    /// The float columns `collations` order by, each with the index of the key column that
    /// [#withKeys(RexBuilder, RelNode, Map)] appends after the `rowType`'s columns, in first-seen order.
    ///
    /// @param rowType    the row type the collations index
    /// @param collations the orders to key
    /// @return float column to key column, empty when none orders by a float
    static Map<Integer, Integer> keyColumns(RelDataType rowType, Iterable<RelCollation> collations) {
        Map<Integer, Integer> keys = new LinkedHashMap<>();
        for (RelCollation collation : collations) {
            for (RelFieldCollation c : collation.getFieldCollations()) {
                if (isFloat(rowType.getFieldList().get(c.getFieldIndex()).getType())) {
                    keys.putIfAbsent(c.getFieldIndex(), rowType.getFieldCount() + keys.size());
                }
            }
        }
        return keys;
    }

    /// `input` with the key of each float column in `keys` appended, or `input` itself when there is none.
    ///
    /// @param rex   the builder
    /// @param input the relational expression to key
    /// @param keys  float column to key column, from [#keyColumns(RelDataType, Iterable)]
    /// @return the keyed input
    static RelNode withKeys(RexBuilder rex, RelNode input, Map<Integer, Integer> keys) {
        if (keys.isEmpty()) {
            return input;
        }
        List<RexNode> keyed = new ArrayList<>(rex.identityProjects(input.getRowType()));
        keys.keySet().forEach(column -> keyed.add(key(rex, rex.makeInputRef(input, column))));
        return LogicalProject.create(input, List.of(), keyed, (List<String>) null, Set.of());
    }

    /// `collation` ordering each float column by its key column instead.
    ///
    /// @param collation the order
    /// @param keys      float column to key column
    /// @return the keyed order
    static RelCollation rekey(RelCollation collation, Map<Integer, Integer> keys) {
        List<RelFieldCollation> order = new ArrayList<>();
        for (RelFieldCollation c : collation.getFieldCollations()) {
            Integer key = keys.get(c.getFieldIndex());
            order.add(key == null ? c : c.withFieldIndex(key));
        }
        return RelCollations.of(order);
    }

    /// The `rowType` the plan expects over `converted`: field `i` read from `source(i)` and cast back
    /// to its type, or `converted` itself when that changes nothing.
    ///
    /// @param rex       the builder
    /// @param converted the rewritten relational expression
    /// @param rowType   the row type the plan expects
    /// @param source    the field of `converted` each expected field comes from
    /// @return the projection, or `converted`
    static RelNode castBack(RexBuilder rex, RelNode converted, RelDataType rowType, IntUnaryOperator source) {
        List<RexNode> projects = new ArrayList<>();
        boolean identity = converted.getRowType().getFieldCount() == rowType.getFieldCount();
        for (int i = 0; i < rowType.getFieldCount(); i++) {
            RexNode ref = rex.makeInputRef(converted, source.applyAsInt(i));
            RelDataType type = rowType.getFieldList().get(i).getType();
            identity &= source.applyAsInt(i) == i && ref.getType().equals(type);
            projects.add(ref.getType().equals(type) ? ref : rex.makeAbstractCast(type, ref, false));
        }
        return identity ? converted : EnumerableProject.create(converted, projects, rowType);
    }

    /// Rewrites each comparison of two floats in `node` to compare their keys.
    ///
    /// @param rex  the builder
    /// @param node an expression
    /// @return `node` with its float comparisons on keys
    static RexNode keyComparisons(RexBuilder rex, RexNode node) {
        return node.accept(new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                RexCall visited = (RexCall) super.visitCall(call);
                if (!COMPARISONS.contains(visited.getKind()) || visited.getOperands().size() != 2
                        || !isFloat(visited.getOperands().get(0).getType())
                        || !isFloat(visited.getOperands().get(1).getType())) {
                    return visited;
                }
                return rex.makeCall(visited.getOperator(), key(rex, visited.getOperands().get(0)),
                        key(rex, visited.getOperands().get(1)));
            }
        });
    }

    /// The operand of a [#KEY_FUNCTION] call, or `null` when `node` is not one.
    ///
    /// @param node an expression
    /// @return the keyed float expression, under the widening cast [#key] may add
    static RexNode keyed(RexNode node) {
        if (node instanceof RexCall call && call.getOperator() == KEY_FUNCTION) {
            return call.getOperands().getFirst();
        }
        return null;
    }

    /// The float whose key is `key`: the inverse of [Key#key(double)], the canonical `NaN` for a
    /// `NaN`'s key and `0.0` for a zero's.
    ///
    /// @param key a key
    /// @return the float it keys
    static double fromKey(long key) {
        if (key == Key.key(Double.NaN)) {
            return Double.NaN;
        }
        // total order flips every bit but the sign of a negative value; flipping them again undoes it
        return Double.longBitsToDouble(key ^ ((key >> 63) >>> 1));
    }

    /// The key of a float in DuckDB's order.
    public static final class Key {

        private Key() {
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

package io.github.dfa1.vortex.calcite;

import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelShuttleImpl;
import org.apache.calcite.rel.core.AggregateCall;
import org.apache.calcite.rel.core.SetOp;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.rel.core.RelFactories;
import org.apache.calcite.rel.logical.LogicalAggregate;
import org.apache.calcite.rel.logical.LogicalFilter;
import org.apache.calcite.rel.logical.LogicalIntersect;
import org.apache.calcite.rel.logical.LogicalJoin;
import org.apache.calcite.rel.logical.LogicalMinus;
import org.apache.calcite.rel.logical.LogicalProject;
import org.apache.calcite.rel.logical.LogicalUnion;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.sql2rel.RelDecorrelator;
import org.apache.calcite.sql2rel.TopDownGeneralDecorrelator;
import org.apache.calcite.tools.RelBuilder;
import org.apache.calcite.schema.impl.ScalarFunctionImpl;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;
import org.apache.calcite.tools.Program;
import org.apache.calcite.util.ImmutableBitSet;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// Value equality for struct columns (#928). Calcite holds a `ROW` as an `Object[]` (its
/// `JavaRowFormat` fixes that for a nested row), and its hash-based operators compare an array by
/// identity, so `DISTINCT`, `GROUP BY`, `INTERSECT`, `EXCEPT`, `UNION` and an equi-join treated equal
/// structs as different. Before planning, [#PROGRAM] gives each of those operators a value-equal key
/// ([#KEY]) in place of every struct it compares, a list of structs included, and turns the key back
/// into the struct ([#ROW], [#LIST]) above it. A window's `PARTITION BY` a struct is not keyed yet.
final class StructKey {

    /// `VORTEX_STRUCT_KEY(x)`: the value-equal [Functions#key(Object)] of a struct or a list holding one.
    static final SqlFunction KEY = function("VORTEX_STRUCT_KEY", "key");

    /// `VORTEX_STRUCT_ROW(k)`: the struct a [#KEY] of a struct stands for.
    static final SqlFunction ROW = function("VORTEX_STRUCT_ROW", "row");

    /// `VORTEX_STRUCT_LIST(k)`: the list a [#KEY] of a list stands for.
    static final SqlFunction LIST = function("VORTEX_STRUCT_LIST", "list");

    /// Keys every struct an operator compares, run on the plan before the planner. A correlated subquery
    /// is decorrelated first, as Calcite's standard program would right after, so that the joins and
    /// aggregates it becomes are keyed too.
    static final Program PROGRAM = (planner, rel, traits, materializations, lattices) ->
            decorrelate(planner, rel).accept(new Keyer());

    private StructKey() {
    }

    // Calcite's Programs.DecorrelateProgram, which is private
    private static RelNode decorrelate(RelOptPlanner planner, RelNode rel) {
        CalciteConnectionConfig config = planner.getContext().maybeUnwrap(CalciteConnectionConfig.class)
                .orElse(CalciteConnectionConfig.DEFAULT);
        if (!config.forceDecorrelate()) {
            return rel;
        }
        RelBuilder builder = RelFactories.LOGICAL_BUILDER.create(rel.getCluster(), null);
        if (config.topDownGeneralDecorrelationEnabled()) {
            return TopDownGeneralDecorrelator.decorrelateQuery(rel, builder);
        }
        return RelDecorrelator.decorrelateQuery(rel, builder);
    }

    private static SqlFunction function(String name, String method) {
        // the return type is given by every call (RexBuilder#makeCall(RelDataType, ...)), never inferred
        return new SqlUserDefinedFunction(new SqlIdentifier(name, SqlParserPos.ZERO), SqlKind.OTHER_FUNCTION,
                ReturnTypes.ARG0, null, null, ScalarFunctionImpl.create(Functions.class, method));
    }

    /// Whether a value of `type` holds a struct, at any depth, which only a key compares by value.
    private static boolean needsKey(RelDataType type) {
        if (type.isStruct()) {
            return true;
        }
        RelDataType component = type.getComponentType();
        return component != null && needsKey(component);
    }

    private static RexNode keyOf(RexBuilder rex, RexNode node) {
        RelDataType any = rex.getTypeFactory().createTypeWithNullability(
                rex.getTypeFactory().createSqlType(SqlTypeName.ANY), node.getType().isNullable());
        return rex.makeCall(any, KEY, List.of(node));
    }

    private static RexNode unkey(RexBuilder rex, RexNode key, RelDataType type) {
        return rex.makeCall(type, type.isStruct() ? ROW : LIST, List.of(key));
    }

    /// `columns` with each column in `keys` replaced by its key's column.
    private static ImmutableBitSet remap(ImmutableBitSet columns, Map<Integer, Integer> keys) {
        return ImmutableBitSet.of(columns.asList().stream().map(c -> keys.getOrDefault(c, c)).toList());
    }

    /// `input` with a [#KEY] of each of `columns` appended, in their order.
    private static RelNode withKeys(RexBuilder rex, RelNode input, Iterable<Integer> columns) {
        List<RexNode> projects = new ArrayList<>(rex.identityProjects(input.getRowType()));
        columns.forEach(c -> projects.add(keyOf(rex, rex.makeInputRef(input, c))));
        return LogicalProject.create(input, List.of(), projects, (List<String>) null, Set.of());
    }

    /// Rewrites the operators that compare whole values, bottom up.
    private static final class Keyer extends RelShuttleImpl {

        @Override
        public RelNode visit(LogicalAggregate aggregate) {
            LogicalAggregate visited = (LogicalAggregate) super.visit(aggregate);
            RelNode input = visited.getInput();
            List<RelDataType> types = input.getRowType().getFieldList().stream().map(f -> f.getType()).toList();
            // a group column, or the argument of a count comparing values: COUNT(DISTINCT p). Another
            // DISTINCT aggregate carries the value into its result, where a key cannot go: ARRAY_AGG(DISTINCT p)
            Map<Integer, Integer> keys = new LinkedHashMap<>();
            for (int c : visited.getGroupSet()) {
                if (needsKey(types.get(c))) {
                    keys.put(c, types.size() + keys.size());
                }
            }
            for (AggregateCall call : visited.getAggCallList()) {
                if (counts(call)) {
                    call.getArgList().stream().filter(c -> needsKey(types.get(c)))
                            .forEach(c -> keys.putIfAbsent(c, types.size() + keys.size()));
                }
            }
            if (keys.isEmpty()) {
                return visited;
            }
            RexBuilder rex = visited.getCluster().getRexBuilder();
            RelNode keyed = withKeys(rex, input, keys.keySet());
            ImmutableBitSet groupSet = remap(visited.getGroupSet(), keys);
            // in the order Calcite requires, which moving a column to its key's position can change
            List<ImmutableBitSet> groupSets = ImmutableBitSet.ORDERING.immutableSortedCopy(
                    visited.getGroupSets().stream().map(s -> remap(s, keys)).toList());
            List<AggregateCall> calls = new ArrayList<>();
            for (AggregateCall call : visited.getAggCallList()) {
                if (counts(call) || call.getAggregation().getKind() == SqlKind.GROUPING) {
                    calls.add(call.withArgList(call.getArgList().stream().map(c -> keys.getOrDefault(c, c)).toList()));
                } else {
                    calls.add(call);
                }
            }
            LogicalAggregate grouped = LogicalAggregate.create(keyed, visited.getHints(), groupSet, groupSets, calls);
            // a group column moved to its key's position: each output column is found again by where its
            // (keyed) group column now sorts, then turned back from its key
            List<Integer> before = visited.getGroupSet().asList();
            List<Integer> after = groupSet.asList();
            List<RexNode> projects = new ArrayList<>();
            for (int i = 0; i < before.size(); i++) {
                int column = before.get(i);
                RexNode ref = rex.makeInputRef(grouped, after.indexOf(keys.getOrDefault(column, column)));
                projects.add(keys.containsKey(column) ? unkey(rex, ref, visited.getRowType().getFieldList().get(i).getType()) : ref);
            }
            for (int i = before.size(); i < visited.getRowType().getFieldCount(); i++) {
                projects.add(rex.makeInputRef(grouped, i));
            }
            return LogicalProject.create(grouped, List.of(), projects, visited.getRowType(), Set.of());
        }

        /// Whether `call` counts distinct values (`COUNT`, `APPROX_COUNT_DISTINCT`) rather than carrying
        /// one into its result, so its argument can be a key.
        private static boolean counts(AggregateCall call) {
            return call.isDistinct() && call.getAggregation().getKind() == SqlKind.COUNT;
        }

        /// A filter comparing two whole structs compares their keys. Besides a `WHERE`, this is where an
        /// implicit join's condition waits until the planner pushes it into the join.
        @Override
        public RelNode visit(LogicalFilter filter) {
            LogicalFilter visited = (LogicalFilter) super.visit(filter);
            RexBuilder rex = visited.getCluster().getRexBuilder();
            RexNode condition = visited.getCondition().accept(new RexShuttle() {
                @Override
                public RexNode visitCall(RexCall call) {
                    RexCall v = (RexCall) super.visitCall(call);
                    if (!isStructEquality(v)) {
                        return v;
                    }
                    return rex.makeCall(v.getOperator(), v.getOperands().stream().map(o -> keyOf(rex, o)).toList());
                }
            });
            if (condition.equals(visited.getCondition())) {
                return visited;
            }
            return visited.copy(visited.getTraitSet(), visited.getInput(), condition);
        }

        @Override
        public RelNode visit(LogicalUnion union) {
            RelNode visited = super.visit(union);
            return union.all ? visited : keySetOp((SetOp) visited);
        }

        @Override
        public RelNode visit(LogicalIntersect intersect) {
            return keySetOp((SetOp) super.visit(intersect));
        }

        @Override
        public RelNode visit(LogicalMinus minus) {
            return keySetOp((SetOp) super.visit(minus));
        }

        /// A set operation compares whole rows: each struct column is replaced by its key in every
        /// input, at the same position, and turned back above.
        private static RelNode keySetOp(SetOp setOp) {
            RelDataType rowType = setOp.getRowType();
            if (rowType.getFieldList().stream().noneMatch(f -> needsKey(f.getType()))) {
                return setOp;
            }
            RexBuilder rex = setOp.getCluster().getRexBuilder();
            List<RelNode> inputs = new ArrayList<>();
            for (RelNode input : setOp.getInputs()) {
                List<RexNode> projects = new ArrayList<>();
                for (int i = 0; i < input.getRowType().getFieldCount(); i++) {
                    RexNode ref = rex.makeInputRef(input, i);
                    projects.add(needsKey(rowType.getFieldList().get(i).getType()) ? keyOf(rex, ref) : ref);
                }
                inputs.add(LogicalProject.create(input, List.of(), projects, (List<String>) null, Set.of()));
            }
            SetOp keyed = setOp.copy(setOp.getTraitSet(), inputs, setOp.all);
            List<RexNode> projects = new ArrayList<>();
            for (int i = 0; i < rowType.getFieldCount(); i++) {
                RexNode ref = rex.makeInputRef(keyed, i);
                RelDataType type = rowType.getFieldList().get(i).getType();
                projects.add(needsKey(type) ? unkey(rex, ref, type) : ref);
            }
            return LogicalProject.create(keyed, List.of(), projects, rowType, Set.of());
        }

        @Override
        public RelNode visit(LogicalJoin join) {
            LogicalJoin visited = (LogicalJoin) super.visit(join);
            int leftCount = visited.getLeft().getRowType().getFieldCount();
            // the columns of each side an equality on two whole structs reads
            Map<Integer, Integer> leftKeys = new LinkedHashMap<>();
            Map<Integer, Integer> rightKeys = new LinkedHashMap<>();
            visited.getCondition().accept(new RexShuttle() {
                @Override
                public RexNode visitCall(RexCall call) {
                    if (isStructEquality(call)) {
                        for (RexNode operand : call.getOperands()) {
                            int c = ((RexInputRef) operand).getIndex();
                            if (c < leftCount) {
                                leftKeys.putIfAbsent(c, leftCount + leftKeys.size());
                            } else {
                                rightKeys.putIfAbsent(c - leftCount, rightKeys.size());
                            }
                        }
                    }
                    return super.visitCall(call);
                }
            });
            if (leftKeys.isEmpty() && rightKeys.isEmpty()) {
                return visited;
            }
            RexBuilder rex = visited.getCluster().getRexBuilder();
            RelNode left = withKeys(rex, visited.getLeft(), leftKeys.keySet());
            RelNode right = withKeys(rex, visited.getRight(), rightKeys.keySet());
            int rightCount = visited.getRight().getRowType().getFieldCount();
            int shift = leftKeys.size();
            // the joined row is left, left keys, right, right keys
            List<RelDataType> joined = new ArrayList<>(left.getRowType().getFieldList().stream().map(f -> f.getType()).toList());
            right.getRowType().getFieldList().forEach(f -> joined.add(f.getType()));
            RexNode condition = visited.getCondition().accept(new RexShuttle() {
                @Override
                public RexNode visitCall(RexCall call) {
                    if (!isStructEquality(call)) {
                        return super.visitCall(call);
                    }
                    List<RexNode> operands = new ArrayList<>();
                    for (RexNode operand : call.getOperands()) {
                        int c = ((RexInputRef) operand).getIndex();
                        int k = c < leftCount ? leftKeys.get(c) : leftCount + shift + rightCount + rightKeys.get(c - leftCount);
                        operands.add(new RexInputRef(k, joined.get(k)));
                    }
                    return rex.makeCall(call.getOperator(), operands);
                }

                @Override
                public RexNode visitInputRef(RexInputRef ref) {
                    int c = ref.getIndex() < leftCount ? ref.getIndex() : ref.getIndex() + shift;
                    return new RexInputRef(c, ref.getType());
                }
            });
            LogicalJoin keyed = visited.copy(visited.getTraitSet(), condition, left, right, visited.getJoinType(),
                    visited.isSemiJoinDone());
            List<RexNode> projects = new ArrayList<>();
            for (int i = 0; i < leftCount; i++) {
                projects.add(rex.makeInputRef(keyed, i));
            }
            if (visited.getJoinType().projectsRight()) {
                for (int i = 0; i < rightCount; i++) {
                    projects.add(rex.makeInputRef(keyed, leftCount + shift + i));
                }
            }
            return LogicalProject.create(keyed, List.of(), projects, visited.getRowType(), Set.of());
        }

        private static boolean isStructEquality(RexCall call) {
            return (call.getKind() == SqlKind.EQUALS || call.getKind() == SqlKind.IS_NOT_DISTINCT_FROM)
                    && call.getOperands().stream().allMatch(o -> o instanceof RexInputRef && needsKey(o.getType()));
        }
    }

    /// The functions [#KEY], [#ROW] and [#LIST] call.
    public static final class Functions {

        private Functions() {
        }

        /// The value-equal key of a struct or list value: a struct (`Object[]`) becomes a [Row], a list a
        /// list of its elements' keys, anything else stays as it is.
        ///
        /// @param value a struct or list value, or `null`
        /// @return its key
        public static Object key(Object value) {
            return switch (value) {
                case Object[] fields -> new Row(java.util.Arrays.stream(fields).map(Functions::key).toList());
                case List<?> list -> list.stream().map(Functions::key).toList();
                // -0.0 equals 0.0 in SQL here (FloatOrder), not in Double.equals; every NaN already does
                case Double d when d == 0.0 -> 0.0;
                case Float f when f == 0.0f -> 0.0f;
                case null, default -> value;
            };
        }

        /// The struct a key of a struct stands for.
        ///
        /// @param key a [#key(Object)] of a struct, or `null`
        /// @return the struct, `null` for `null`
        public static Object[] row(Object key) {
            return (Object[]) value(key);
        }

        /// The list a key of a list stands for.
        ///
        /// @param key a [#key(Object)] of a list, or `null`
        /// @return the list, `null` for `null`
        public static List<?> list(Object key) {
            return (List<?>) value(key);
        }

        private static Object value(Object key) {
            return switch (key) {
                case Row row -> row.fields().stream().map(Functions::value).toArray();
                // an ArrayList, which, unlike List.of, holds a null element
                case List<?> list -> new ArrayList<>(list.stream().map(Functions::value).toList());
                case null, default -> key;
            };
        }
    }

    /// A struct compared by value: its fields' keys.
    private record Row(List<Object> fields) {
    }
}

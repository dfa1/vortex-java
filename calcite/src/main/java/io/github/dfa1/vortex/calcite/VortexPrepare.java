package io.github.dfa1.vortex.calcite;

import org.apache.calcite.adapter.enumerable.EnumerableConvention;
import org.apache.calcite.interpreter.BindableConvention;
import org.apache.calcite.adapter.enumerable.EnumerableRel;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.prepare.CalciteCatalogReader;
import org.apache.calcite.prepare.CalcitePrepareImpl;
import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql2rel.SqlRexConvertlet;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;
import org.apache.calcite.sql2rel.StandardConvertletTable;

import java.lang.reflect.Type;

/// Calcite's statement preparation, with each comparison of two floats turned into one of their
/// DuckDB keys ([FloatOrder]) as the SQL becomes a plan (#896). Rewriting there, before any planning,
/// reaches every place Calcite evaluates a comparison: a filter it does not push into the scan, a
/// join, `CASE`, `HAVING`, a select-list comparison. A pushed filter on a keyed comparison is read
/// back to its float by [RexFilterTranslator]. Struct values are compared by value through [StructKey].
final class VortexPrepare extends CalcitePrepareImpl {

    /// Creates the preparation a Vortex connection uses.
    VortexPrepare() {
    }

    @Override
    protected CalcitePreparingStmt getPreparingStmt(Context context, Type elementType,
            CalciteCatalogReader catalogReader, RelOptPlanner planner) {
        EnumerableRel.Prefer prefer = EnumerableRel.Prefer.CUSTOM;
        if (elementType == Object[].class) {
            prefer = EnumerableRel.Prefer.ARRAY;
        }
        // as Calcite's own, but with struct keys (StructKey) given to the plan before it is planned:
        // after the subqueries become joins, so that a join on a struct is keyed too
        // (StructKey.PROGRAM decorrelates first)
        return new CalcitePreparingStmt(this, context, catalogReader, context.getTypeFactory(),
                context.getRootSchema(), prefer, createCluster(planner, new RexBuilder(context.getTypeFactory())),
                enableBindable ? BindableConvention.INSTANCE : EnumerableConvention.INSTANCE,
                createConvertletTable()) {
            @Override
            protected Program getProgram() {
                return Programs.sequence(Programs.subQuery(DefaultRelMetadataProvider.INSTANCE), StructKey.PROGRAM,
                        super.getProgram());
            }
        };
    }

    @Override
    protected SqlRexConvertletTable createConvertletTable() {
        return VortexPrepare::convertlet;
    }

    private static SqlRexConvertlet convertlet(SqlCall call) {
        SqlRexConvertlet standard = StandardConvertletTable.INSTANCE.get(call);
        SqlKind kind = call.getKind();
        if (standard == null || !(FloatOrder.COMPARISONS.contains(kind) || kind == SqlKind.IN || kind == SqlKind.BETWEEN)) {
            return standard;
        }
        // IN and BETWEEN convert to comparisons, so the result is rewritten rather than the call
        return (cx, c) -> FloatOrder.keyComparisons(cx.getRexBuilder(), standard.convertCall(cx, c));
    }
}

package io.github.dfa1.vortex.calcite;

import org.apache.calcite.prepare.CalcitePrepareImpl;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql2rel.SqlRexConvertlet;
import org.apache.calcite.sql2rel.SqlRexConvertletTable;
import org.apache.calcite.sql2rel.StandardConvertletTable;

/// Calcite's statement preparation, with each comparison of two floats turned into one of their
/// DuckDB keys ([FloatOrder]) as the SQL becomes a plan (#896). Rewriting there, before any planning,
/// reaches every place Calcite evaluates a comparison: a filter it does not push into the scan, a
/// join, `CASE`, `HAVING`, a select-list comparison. A pushed filter on a keyed comparison is read
/// back to its float by [RexFilterTranslator].
final class VortexPrepare extends CalcitePrepareImpl {

    /// Creates the preparation a Vortex connection uses.
    VortexPrepare() {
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

package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.DTypes;

import java.util.ArrayList;
import java.util.List;

/// DuckDB's struct literals, `{'name': 'alice', 'info': {'age': 30}}`, as Calcite reads them: a
/// positional `ROW('alice', ROW(30))`. Calcite's `ROW` drops the field names, so each literal's
/// Vortex type, names included, is kept for the import to declare (`JdbcImportOptions.withColumnType`).
/// A value is a nested literal, a quoted string (`utf8`) or an integer (`i32`, Calcite's `INTEGER`).
///
/// @param sql   the SQL with every struct literal a `ROW`
/// @param types each literal's type, in the order the literals appear
record StructLiterals(String sql, List<DType.Struct> types) {

    /// Rewrites every struct literal of `sql`.
    ///
    /// @param sql DuckDB SQL
    /// @return the Calcite SQL and the literals' types
    static StructLiterals rewrite(String sql) {
        StringBuilder out = new StringBuilder();
        List<DType.Struct> types = new ArrayList<>();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\'') {
                int end = stringEnd(sql, i);
                out.append(sql, i, end);
                i = end;
            } else if (c == '{') {
                // parenthesized: Calcite's parser reads `(ROW(...), 100)` in a VALUES list as a broken
                // row constructor, `((ROW(...)), 100)` as a ROW column
                Parser parser = new Parser(sql, i);
                out.append('(');
                types.add(parser.struct(out));
                out.append(')');
                i = parser.pos;
            } else {
                out.append(c);
                i++;
            }
        }
        return new StructLiterals(out.toString(), types);
    }

    /// The index just past the quoted string starting at `start`, `''` an escaped quote.
    ///
    /// @param sql   the SQL
    /// @param start the index of the opening quote
    /// @return the index just past the closing quote
    static int stringEnd(String sql, int start) {
        int i = start + 1;
        while (i < sql.length()) {
            if (sql.charAt(i) == '\'') {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        throw new IllegalArgumentException("unterminated string in " + sql);
    }

    /// A recursive-descent reader of one literal, writing its `ROW` as it goes.
    private static final class Parser {

        private final String sql;
        private int pos;

        Parser(String sql, int pos) {
            this.sql = sql;
            this.pos = pos;
        }

        DType.Struct struct(StringBuilder out) {
            expect('{');
            List<ColumnName> names = new ArrayList<>();
            List<DType> types = new ArrayList<>();
            out.append("ROW(");
            skipSpaces();
            while (sql.charAt(pos) != '}') {
                if (!names.isEmpty()) {
                    expect(',');
                    out.append(", ");
                    skipSpaces();
                }
                int keyEnd = stringEnd(sql, pos);
                names.add(ColumnName.of(sql.substring(pos + 1, keyEnd - 1).replace("''", "'")));
                pos = keyEnd;
                skipSpaces();
                expect(':');
                skipSpaces();
                types.add(value(out));
                skipSpaces();
            }
            pos++;
            out.append(')');
            return new DType.Struct(names, types, false);
        }

        private DType value(StringBuilder out) {
            char c = sql.charAt(pos);
            if (c == '{') {
                return struct(out);
            }
            if (c == '\'') {
                int end = stringEnd(sql, pos);
                out.append(sql, pos, end);
                pos = end;
                return DTypes.UTF8;
            }
            int start = pos;
            while (pos < sql.length() && (Character.isDigit(sql.charAt(pos)) || sql.charAt(pos) == '-')) {
                pos++;
            }
            if (start == pos) {
                throw new IllegalArgumentException("unsupported struct field value at " + sql.substring(start));
            }
            out.append(sql, start, pos);
            return DTypes.I32;
        }

        private void expect(char c) {
            if (sql.charAt(pos) != c) {
                throw new IllegalArgumentException("expected '" + c + "' at " + sql.substring(pos));
            }
            pos++;
        }

        private void skipSpaces() {
            while (Character.isWhitespace(sql.charAt(pos))) {
                pos++;
            }
        }
    }
}

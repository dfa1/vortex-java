package io.github.dfa1.vortex.integration;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// DuckDB reads `person.info.age` as field `info.age` of column `person`; Calcite reads `person` as a
/// table, so a struct column's reference is qualified with its table: the alias the `FROM` gives it,
/// else its name (`"nested_structs".person.info.age`). Only SQL outside quoted strings is rewritten,
/// and a reference already qualified (`p.person.name`) is left as it is.
final class StructQualifier {

    /// Words that may follow a table in a `FROM` without being its alias.
    private static final Set<String> NOT_ALIASES = Set.of("WHERE", "GROUP", "ORDER", "LIMIT", "OFFSET", "FETCH",
            "HAVING", "WINDOW", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "ON", "USING", "UNION",
            "EXCEPT", "INTERSECT", "QUALIFY");

    private StructQualifier() {
    }

    /// Qualifies each struct column reference of `sql`.
    ///
    /// @param sql           the SQL, its tables written `"vtx"."name"`
    /// @param structColumns each table's struct columns, by table name
    /// @return the SQL with each struct column reference qualified
    static String qualify(String sql, Map<String, List<String>> structColumns) {
        String qualified = sql;
        for (Map.Entry<String, List<String>> table : structColumns.entrySet()) {
            String qualifier = qualifier(sql, table.getKey());
            for (String column : table.getValue()) {
                Pattern reference = Pattern.compile("(?<![\\w.\"])\\b(" + Pattern.quote(column) + ")\\.");
                qualified = outsideStrings(qualified, segment -> reference.matcher(segment)
                        .replaceAll(Matcher.quoteReplacement(qualifier + ".") + "$1."));
            }
        }
        return qualified;
    }

    /// The alias `sql` gives table `name` in its `FROM`, or the quoted table name when it gives none.
    private static String qualifier(String sql, String name) {
        Matcher from = Pattern.compile("\"vtx\"\\.\"" + Pattern.quote(name) + "\"\\s+(?:(?i:AS)\\s+)?(\\w+|\"[^\"]+\")")
                .matcher(sql);
        if (from.find() && !NOT_ALIASES.contains(from.group(1).toUpperCase(Locale.ROOT))) {
            return from.group(1);
        }
        return "\"" + name + "\"";
    }

    /// `sql` with `rewrite` applied to each stretch between its quoted strings, the strings as they are.
    private static String outsideStrings(String sql, UnaryOperator<String> rewrite) {
        StringBuilder out = new StringBuilder();
        int start = 0;
        int i = sql.indexOf('\'');
        while (i >= 0) {
            out.append(rewrite.apply(sql.substring(start, i)));
            int end = StructLiterals.stringEnd(sql, i);
            out.append(sql, i, end);
            start = end;
            i = sql.indexOf('\'', end);
        }
        return out.append(rewrite.apply(sql.substring(start))).toString();
    }
}

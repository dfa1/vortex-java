package io.github.dfa1.vortex.integration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/// The records of a [sqllogictest](https://sqlite.org/sqllogictest/doc/trunk/about.wiki) file, as
/// `sqllogictest-rs` (Rust's runner) reads them: a record is a header line (`statement ok`,
/// `statement error`, `query <types> [sort]`) and its SQL, then for a query `----` and the expected
/// rows, up to a blank line. `onlyif <label>` / `skipif <label>` lines condition the next record;
/// `#` lines are comments; `halt` ends the file (whatever condition precedes it).
final class SqlLogicTestFile {

    private SqlLogicTestFile() {
    }

    /// How a query's rows are compared: as returned, sorted row by row, or every value sorted.
    enum Sort {
        NOSORT, ROWSORT, VALUESORT
    }

    /// One record.
    sealed interface Record {
        /// @return the 1-based line of the record's header
        int line();

        /// @return the `onlyif`/`skipif` conditions on it
        List<Condition> conditions();

        /// Whether a runner labelled `labels` runs this record: no `onlyif` names a label it does
        /// not have, and no `skipif` one it has, as `sqllogictest-rs` decides.
        ///
        /// @param labels the runner's labels
        /// @return `true` to run it
        default boolean runsOn(Set<String> labels) {
            for (Condition condition : conditions()) {
                if (condition.only() != labels.contains(condition.label())) {
                    return false;
                }
            }
            return true;
        }
    }

    /// `onlyif label` (`only`) or `skipif label`.
    ///
    /// @param only  `true` for `onlyif`
    /// @param label the engine label
    record Condition(boolean only, String label) {
    }

    /// `statement ok` / `statement error`.
    ///
    /// @param line        the header line
    /// @param conditions  its conditions
    /// @param sql         the statement
    /// @param expectError `true` for `statement error`
    record Statement(int line, List<Condition> conditions, String sql, boolean expectError) implements Record {
    }

    /// `query <types> [sort]` with its expected rows, or `query error`.
    ///
    /// @param line        the header line
    /// @param conditions  its conditions
    /// @param types       one letter per column (`I`, `R`, `T`, `B`, `D`, `P`, `?`), empty for an error
    /// @param sort        how rows are compared
    /// @param sql         the query
    /// @param expected    the expected rows, one line each, cells separated by spaces
    /// @param expectError `true` for `query error`
    record Query(int line, List<Condition> conditions, String types, Sort sort, String sql, List<String> expected,
                 boolean expectError) implements Record {
    }

    /// Parses `text`.
    ///
    /// @param text the file's contents
    /// @return its records, in order
    static List<Record> parse(String text) {
        List<String> lines = text.lines().toList();
        List<Record> records = new ArrayList<>();
        List<Condition> conditions = new ArrayList<>();
        int i = 0;
        while (i < lines.size()) {
            String line = lines.get(i).strip();
            int lineNo = i + 1;
            i++;
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] words = line.split("\\s+");
            switch (words[0]) {
                case "onlyif", "skipif" -> conditions.add(new Condition(words[0].equals("onlyif"), words[1]));
                case "hash-threshold" -> {
                    // results are always compared in full
                }
                case "halt" -> {
                    return records;
                }
                case "statement" -> {
                    List<String> sql = new ArrayList<>();
                    i = block(lines, i, sql, true);
                    if (i < lines.size() && lines.get(i).strip().equals("----")) {
                        i = block(lines, i + 1, new ArrayList<>(), false); // an expected error message
                    }
                    records.add(new Statement(lineNo, List.copyOf(conditions), String.join("\n", sql),
                            words[1].equals("error")));
                    conditions.clear();
                }
                case "query" -> {
                    List<String> sql = new ArrayList<>();
                    i = block(lines, i, sql, true);
                    List<String> expected = new ArrayList<>();
                    if (i < lines.size() && lines.get(i).strip().equals("----")) {
                        i = block(lines, i + 1, expected, false);
                    }
                    boolean error = words[1].equals("error");
                    Sort sort = Sort.NOSORT;
                    if (!error && words.length > 2) {
                        sort = Sort.valueOf(words[2].toUpperCase(Locale.ROOT));
                    }
                    records.add(new Query(lineNo, List.copyOf(conditions), error ? "" : words[1], sort,
                            String.join("\n", sql), List.copyOf(expected), error));
                    conditions.clear();
                }
                default -> throw new IllegalArgumentException("line " + lineNo + ": unknown record " + words[0]);
            }
        }
        return records;
    }

    /// Collects the lines from `start` into `out` up to a blank line (or, for SQL, `----`), and
    /// returns the index it stopped at.
    private static int block(List<String> lines, int start, List<String> out, boolean sql) {
        int i = start;
        while (i < lines.size() && !lines.get(i).isBlank() && !(sql && lines.get(i).strip().equals("----"))) {
            out.add(lines.get(i));
            i++;
        }
        return i;
    }
}

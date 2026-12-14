package io.github.dfa1.vortex.jdbc;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.writer.WriteOptions;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/// Options controlling JDBC → Vortex import.
public final class JdbcImportOptions {
    private final int fetchSize;
    private final int chunkSize;
    private final WriteOptions writeOptions;
    private final ProgressListener progressListener;
    private final Map<String, DType> columnTypes;

    private JdbcImportOptions(int fetchSize, int chunkSize, WriteOptions writeOptions, ProgressListener progressListener,
                              Map<String, DType> columnTypes) {
        this.fetchSize = fetchSize;
        this.chunkSize = chunkSize;
        this.writeOptions = writeOptions;
        this.progressListener = progressListener;
        this.columnTypes = columnTypes;
    }

    /// The number of rows the JDBC driver fetches per round-trip.
    ///
    /// @return the fetch size
    public int fetchSize() {
        return fetchSize;
    }

    /// The number of rows per Vortex chunk written to disk.
    ///
    /// @return the chunk size
    public int chunkSize() {
        return chunkSize;
    }

    /// The encoding and compression settings passed to [io.github.dfa1.vortex.writer.VortexWriter].
    ///
    /// @return the write options
    public WriteOptions writeOptions() {
        return writeOptions;
    }

    /// The callback invoked after each full chunk is written.
    ///
    /// @return the listener, or `null` when progress reporting is disabled
    public ProgressListener progressListener() {
        return progressListener;
    }

    /// The types declared for columns by label, which take the place of the type the result-set
    /// metadata would give.
    ///
    /// @return column label to declared type, empty when none is declared
    public Map<String, DType> columnTypes() {
        return columnTypes;
    }

    /// Returns a default configuration: fetch size 10 000, chunk size 65 536, cascading compression at level 3, no progress listener.
    ///
    /// @return default import options
    public static JdbcImportOptions defaults() {
        return new JdbcImportOptions(10_000, 65_536, WriteOptions.cascading(3), null, Map.of());
    }

    /// Returns a copy with the JDBC fetch size set to `size`.
    ///
    /// @param size number of rows fetched per driver round-trip
    /// @return updated options
    public JdbcImportOptions withFetchSize(int size) {
        return new JdbcImportOptions(size, chunkSize, writeOptions, progressListener, columnTypes);
    }

    /// Returns a copy with the Vortex chunk size set to `size`.
    ///
    /// @param size number of rows per written chunk
    /// @return updated options
    public JdbcImportOptions withChunkSize(int size) {
        return new JdbcImportOptions(fetchSize, size, writeOptions, progressListener, columnTypes);
    }

    /// Returns a copy with the given write options.
    ///
    /// @param opts encoding and compression settings
    /// @return updated options
    public JdbcImportOptions withWriteOptions(WriteOptions opts) {
        return new JdbcImportOptions(fetchSize, chunkSize, opts, progressListener, columnTypes);
    }

    /// Returns a copy with the given progress listener.
    ///
    /// @param listener callback invoked after each full chunk; pass `null` to disable
    /// @return updated options
    public JdbcImportOptions withProgressListener(ProgressListener listener) {
        return new JdbcImportOptions(fetchSize, chunkSize, writeOptions, listener, columnTypes);
    }

    /// Returns a copy declaring the type of the column labelled `column`. A `STRUCT` column must be
    /// declared: JDBC metadata names neither its fields nor their types. Any other column may be,
    /// to override the type its metadata maps to.
    ///
    /// @param column the column's label, as the result set names it
    /// @param type   the Vortex type to import it as
    /// @return updated options
    public JdbcImportOptions withColumnType(String column, DType type) {
        Map<String, DType> types = new HashMap<>(columnTypes);
        types.put(Objects.requireNonNull(column, "column"), Objects.requireNonNull(type, "type"));
        return new JdbcImportOptions(fetchSize, chunkSize, writeOptions, progressListener, Map.copyOf(types));
    }
}

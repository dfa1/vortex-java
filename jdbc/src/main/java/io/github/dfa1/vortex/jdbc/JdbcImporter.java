package io.github.dfa1.vortex.jdbc;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.writer.VortexWriter;
import io.github.dfa1.vortex.writer.WriteSummary;
import io.github.dfa1.vortex.writer.encode.ListData;
import io.github.dfa1.vortex.writer.encode.NullableData;

import io.github.dfa1.vortex.core.model.ExtensionId;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/// Reads rows from a JDBC [ResultSet] and writes a Vortex file.
///
/// The schema is derived from [ResultSetMetaData] — no type inference is needed. An `ARRAY` column
/// becomes a list, its element type read off the column's type name (`INTEGER ARRAY`, as Calcite
/// writes it). A SQL `NULL` is a null row of a nullable column, an array's `NULL` element a null element.
/// Use [JdbcImportOptions#withFetchSize] to control driver-side streaming for large tables.
public final class JdbcImporter {

    private JdbcImporter() {
    }

    /// Imports all rows from `tableName` via `SELECT * FROM <tableName>` using default options.
    ///
    /// @param conn       open JDBC connection
    /// @param tableName  name of the table to export
    /// @param vortexPath destination path; created or truncated
    /// @return the [WriteSummary] of the written file: its size, row count and per-column sizes and statistics
    /// @throws SQLException if the query fails
    /// @throws IOException  if writing the Vortex file fails
    public static WriteSummary importTable(Connection conn, String tableName, Path vortexPath) throws SQLException, IOException {
        return importQuery(conn, "SELECT * FROM " + tableName, vortexPath);
    }

    /// Imports all rows returned by `sql` using default options.
    ///
    /// @param conn       open JDBC connection
    /// @param sql        SELECT statement to execute
    /// @param vortexPath destination path; created or truncated
    /// @return the [WriteSummary] of the written file: its size, row count and per-column sizes and statistics
    /// @throws SQLException if the query fails
    /// @throws IOException  if writing the Vortex file fails
    public static WriteSummary importQuery(Connection conn, String sql, Path vortexPath) throws SQLException, IOException {
        return importQuery(conn, sql, vortexPath, JdbcImportOptions.defaults());
    }

    /// Imports all rows returned by `sql` with the given options.
    ///
    /// @param conn       open JDBC connection
    /// @param sql        SELECT statement to execute
    /// @param vortexPath destination path; created or truncated
    /// @param options    fetch size, chunk size, write options, and optional progress listener
    /// @return the [WriteSummary] of the written file: its size, row count and per-column sizes and statistics
    /// @throws SQLException if the query fails
    /// @throws IOException  if writing the Vortex file fails
    public static WriteSummary importQuery(Connection conn, String sql, Path vortexPath, JdbcImportOptions options)
            throws SQLException, IOException {
        try (PreparedStatement stmt = conn.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            stmt.setFetchSize(options.fetchSize());
            try (ResultSet rs = stmt.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int colCount = meta.getColumnCount();
                DType.Struct schema = buildSchema(meta, colCount);
                try (FileChannel channel = FileChannel.open(vortexPath,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                     VortexWriter writer = VortexWriter.create(channel, schema, options.writeOptions())) {
                    importRows(rs, writer, schema, colCount, options);
                    return writer.finish();
                }
            }
        }
    }

    private static DType.Struct buildSchema(ResultSetMetaData meta, int colCount) throws SQLException {
        List<ColumnName> names = new ArrayList<>(colCount);
        List<DType> types = new ArrayList<>(colCount);
        for (int c = 1; c <= colCount; c++) {
            boolean nullable = meta.isNullable(c) != ResultSetMetaData.columnNoNulls;
            names.add(ColumnName.of(meta.getColumnLabel(c)));
            types.add(SqlTypeToDType.map(meta.getColumnType(c), meta.getColumnTypeName(c), nullable));
        }
        return new DType.Struct(names, types, false);
    }

    private static void importRows(ResultSet rs, VortexWriter writer, DType.Struct schema,
            int colCount, JdbcImportOptions options) throws SQLException, IOException {
        int chunkSize = options.chunkSize();
        Object[] buffers = allocateBuffers(schema, colCount, chunkSize);
        // Per-column validity tracker. Non-null entry means the column is maskable
        // (nullable Primitive/Bool/Utf8); null entry means extension (self-tracking) or
        // non-nullable (no validity needed).
        boolean[][] validity = allocateValidity(schema, colCount, chunkSize);
        boolean[] anyNull = new boolean[colCount];
        int rowsInBuffer = 0;
        long totalRows = 0;

        while (rs.next()) {
            for (int c = 0; c < colCount; c++) {
                boolean wasNull = fillCell(buffers[c], rowsInBuffer, rs, c + 1, schema.fieldTypes().get(c));
                if (validity[c] != null) {
                    validity[c][rowsInBuffer] = !wasNull;
                    if (wasNull) {
                        anyNull[c] = true;
                    }
                }
            }
            rowsInBuffer++;
            if (rowsInBuffer == chunkSize) {
                writer.writeChunk(toChunkMap(schema, buffers, validity, anyNull, rowsInBuffer));
                totalRows += rowsInBuffer;
                rowsInBuffer = 0;
                buffers = allocateBuffers(schema, colCount, chunkSize);
                validity = allocateValidity(schema, colCount, chunkSize);
                Arrays.fill(anyNull, false);
                if (options.progressListener() != null) {
                    options.progressListener().onProgress(totalRows, -1);
                }
            }
        }

        if (rowsInBuffer > 0) {
            writer.writeChunk(toChunkMap(schema, buffers, validity, anyNull, rowsInBuffer));
        }
    }

    private static boolean[][] allocateValidity(DType.Struct schema, int colCount, int size) {
        boolean[][] out = new boolean[colCount][];
        for (int c = 0; c < colCount; c++) {
            DType dt = schema.fieldTypes().get(c);
            if (isMaskable(dt)) {
                out[c] = new boolean[size];
            }
        }
        return out;
    }

    private static boolean isMaskable(DType dt) {
        // Extensions self-track via the null-tolerant Collection buffer + Extension.encodeAll.
        // Bool nullable not yet wired (no Bool inner encoding on MaskedEncoding fallback).
        return switch (dt) {
            case DType.Primitive p -> p.nullable();
            case DType.Utf8(var nullable) -> nullable;
            case DType.List l -> l.nullable();
            default -> false;
        };
    }

    private static Object[] allocateBuffers(DType.Struct schema, int colCount, int size) {
        Object[] buffers = new Object[colCount];
        for (int c = 0; c < colCount; c++) {
            buffers[c] = allocateBuffer(schema.fieldTypes().get(c), size);
        }
        return buffers;
    }

    private static Object allocateBuffer(DType dtype, int size) {
        return switch (dtype) {
            case DType.Primitive p when p.ptype() == PType.I64 -> new long[size];
            case DType.Primitive p when p.ptype() == PType.I32 -> new int[size];
            case DType.Primitive p when p.ptype() == PType.I16 -> new short[size];
            case DType.Primitive p when p.ptype() == PType.I8 -> new byte[size];
            case DType.Primitive p when p.ptype() == PType.F64 -> new double[size];
            case DType.Primitive p when p.ptype() == PType.F32 -> new float[size];
            case DType.Bool _ -> new boolean[size];
            case DType.Utf8 _ -> new String[size];
            // Extension columns buffer as domain-typed lists; VortexWriter.writeChunk
            // auto-routes Collection<DomainT> through the matching extension impl.
            case DType.Extension _ -> new ArrayList<>(size);
            // a list column buffers each row's elements, boxed, until the chunk becomes ListData
            case DType.List _ -> new ArrayList<Object[]>(size);
            default -> throw new UnsupportedOperationException("unsupported dtype: " + dtype);
        };
    }

    @SuppressWarnings("unchecked") // buffer's element type is fixed by dtype at allocation; the cast is checked by construction
    private static boolean fillCell(Object buffer, int rowIdx, ResultSet rs, int colIdx, DType dtype)
            throws SQLException {
        if (dtype instanceof DType.Primitive p) {
            switch (p.ptype()) {
                case I64 -> ((long[]) buffer)[rowIdx] = rs.getLong(colIdx);
                case I32 -> ((int[]) buffer)[rowIdx] = rs.getInt(colIdx);
                case I16 -> ((short[]) buffer)[rowIdx] = rs.getShort(colIdx);
                case I8 -> ((byte[]) buffer)[rowIdx] = rs.getByte(colIdx);
                case F64 -> ((double[]) buffer)[rowIdx] = rs.getDouble(colIdx);
                case F32 -> ((float[]) buffer)[rowIdx] = rs.getFloat(colIdx);
                default -> throw new UnsupportedOperationException("unsupported primitive type: " + p.ptype());
            }
            // rs.wasNull must be called after the typed getter; primitive getters return 0
            // for SQL NULL, so the storage already carries the zero placeholder required by
            // the MaskedArray invariant.
            return rs.wasNull();
        } else if (dtype instanceof DType.Bool) {
            ((boolean[]) buffer)[rowIdx] = rs.getBoolean(colIdx);
            return rs.wasNull();
        } else if (dtype instanceof DType.Utf8) {
            String val = rs.getString(colIdx);
            // NULL → empty string placeholder; validity bit records the actual null
            ((String[]) buffer)[rowIdx] = val != null ? val : "";
            return val == null;
        } else if (dtype instanceof DType.List) {
            java.sql.Array array = rs.getArray(colIdx);
            ((List<Object[]>) buffer).add(array == null ? new Object[0] : elements(array.getArray()));
            return array == null;
        } else if (dtype instanceof DType.Extension ext) {
            fillExtensionCell((List<Object>) buffer, rs, colIdx, ext);
            // Extensions track their own nulls in the Collection buffer.
            return false;
        } else {
            throw new UnsupportedOperationException("unsupported dtype: " + dtype);
        }
    }

    @SuppressWarnings("unchecked")
    private static void fillExtensionCell(List<Object> buffer, ResultSet rs, int colIdx,
            DType.Extension ext) throws SQLException {
        if (!(ext.extensionId() instanceof ExtensionId.WellKnown id)) {
            throw new UnsupportedOperationException("unsupported extension: " + ext.extensionId());
        }
        // SQL NULL → null in the buffer. Nullable extension columns round-trip through the
        // writer's ExtEncoding → MaskedEncoding → primitive layout (validity child preserved);
        // NOT NULL columns reject any null element with VortexException during encode.
        switch (id) {
            case VORTEX_DATE -> {
                Date d = rs.getDate(colIdx);
                buffer.add(rs.wasNull() ? null : d.toLocalDate());
            }
            case VORTEX_TIME -> {
                Time t = rs.getTime(colIdx);
                buffer.add(rs.wasNull() ? null : t.toLocalTime());
            }
            case VORTEX_TIMESTAMP -> {
                Timestamp ts = rs.getTimestamp(colIdx);
                buffer.add(rs.wasNull() ? null : ts.toInstant());
            }
            case VORTEX_UUID -> {
                Object raw = rs.getObject(colIdx);
                buffer.add(rs.wasNull() ? null : toUuid(raw));
            }
            // SqlTypeToDType never maps a SQL type to the JSON or geometry ids
            default -> throw new UnsupportedOperationException("unsupported extension: " + ext.extensionId());
        }
    }

    /// An array's elements, boxed: a driver may hand back a primitive array (`int[]`) or an `Object[]`.
    private static Object[] elements(Object array) {
        if (array instanceof Object[] objects) {
            return objects;
        }
        Object[] boxed = new Object[java.lang.reflect.Array.getLength(array)];
        for (int i = 0; i < boxed.length; i++) {
            boxed[i] = java.lang.reflect.Array.get(array, i);
        }
        return boxed;
    }

    /// A chunk of list rows as [ListData]: their elements concatenated, and each row's range of them.
    private static ListData listData(DType.List dtype, List<Object[]> rows) {
        long[] offsets = new long[rows.size() + 1];
        List<Object> flat = new ArrayList<>();
        for (int r = 0; r < rows.size(); r++) {
            flat.addAll(Arrays.asList(rows.get(r)));
            offsets[r + 1] = flat.size();
        }
        return new ListData(elementData(dtype.elementType(), flat), offsets, rows.size());
    }

    /// Boxed elements as the carrier of their dtype, a `NULL` element a null in its validity.
    private static Object elementData(DType element, List<Object> values) {
        int n = values.size();
        boolean[] validity = new boolean[n];
        boolean anyNull = false;
        Object data = allocateBuffer(element, n);
        for (int i = 0; i < n; i++) {
            Object v = values.get(i);
            validity[i] = v != null;
            anyNull |= v == null;
            switch (data) {
                case long[] a -> a[i] = v == null ? 0L : ((Number) v).longValue();
                case int[] a -> a[i] = v == null ? 0 : ((Number) v).intValue();
                case short[] a -> a[i] = v == null ? 0 : ((Number) v).shortValue();
                case byte[] a -> a[i] = v == null ? 0 : ((Number) v).byteValue();
                case double[] a -> a[i] = v == null ? 0.0 : ((Number) v).doubleValue();
                case float[] a -> a[i] = v == null ? 0.0f : ((Number) v).floatValue();
                case boolean[] a -> a[i] = v != null && (Boolean) v;
                case String[] a -> a[i] = v == null ? "" : v.toString();
                default -> throw new UnsupportedOperationException("unsupported SQL array element type: " + element);
            }
        }
        return anyNull ? new NullableData(data, validity) : data;
    }

    private static UUID toUuid(Object raw) {
        // Driver representations vary: PostgreSQL returns java.util.UUID, H2 returns
        // UUID for native UUID columns but byte[16] for BINARY(16), other drivers fall
        // back to the 36-char canonical string. Handle the three observed shapes.
        if (raw instanceof UUID u) {
            return u;
        }
        if (raw instanceof byte[] bytes) {
            if (bytes.length != 16) {
                throw new IllegalArgumentException("UUID byte[] must be length 16, got " + bytes.length);
            }
            long msb = 0L;
            long lsb = 0L;
            for (int k = 0; k < 8; k++) {
                msb = (msb << 8) | (bytes[k] & 0xffL);
                lsb = (lsb << 8) | (bytes[8 + k] & 0xffL);
            }
            return new UUID(msb, lsb);
        }
        if (raw instanceof String s) {
            return UUID.fromString(s);
        }
        throw new UnsupportedOperationException(
                "unsupported JDBC UUID representation: " + (raw == null ? "null" : raw.getClass().getName()));
    }

    @SuppressWarnings("unchecked") // a list column's buffer holds Object[] rows, by allocateBuffer
    private static Map<ColumnName, Object> toChunkMap(DType.Struct schema, Object[] buffers,
            boolean[][] validity, boolean[] anyNull, int rows) {
        List<ColumnName> names = schema.fieldNames();
        Map<ColumnName, Object> chunk = new LinkedHashMap<>();
        for (int c = 0; c < names.size(); c++) {
            Object trimmed = trimBuffer(buffers[c], rows);
            if (schema.fieldTypes().get(c) instanceof DType.List list) {
                trimmed = listData(list, (List<Object[]>) trimmed);
            }
            if (validity[c] != null && anyNull[c]) {
                boolean[] trimmedValidity = rows == validity[c].length
                        ? validity[c]
                        : Arrays.copyOf(validity[c], rows);
                chunk.put(names.get(c), new NullableData(trimmed, trimmedValidity));
            } else {
                chunk.put(names.get(c), trimmed);
            }
        }
        return chunk;
    }

    private static Object trimBuffer(Object buffer, int rows) {
        return switch (buffer) {
            case long[] arr -> rows == arr.length ? arr : Arrays.copyOf(arr, rows);
            case int[] arr -> rows == arr.length ? arr : Arrays.copyOf(arr, rows);
            case short[] arr -> rows == arr.length ? arr : Arrays.copyOf(arr, rows);
            case byte[] arr -> rows == arr.length ? arr : Arrays.copyOf(arr, rows);
            case double[] arr -> rows == arr.length ? arr : Arrays.copyOf(arr, rows);
            case float[] arr -> rows == arr.length ? arr : Arrays.copyOf(arr, rows);
            case boolean[] arr -> rows == arr.length ? arr : Arrays.copyOf(arr, rows);
            case String[] arr -> rows == arr.length ? arr : Arrays.copyOf(arr, rows);
            case List<?> list -> rows == list.size() ? list : list.subList(0, rows);
            default -> throw new UnsupportedOperationException("unsupported buffer type: " + buffer.getClass());
        };
    }
}

package io.github.dfa1.vortex.jdbc;

import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.core.model.PType;
import io.github.dfa1.vortex.writer.encode.DateExtensionEncoder;
import io.github.dfa1.vortex.writer.encode.TimeExtensionEncoder;
import io.github.dfa1.vortex.writer.encode.TimestampExtensionEncoder;
import io.github.dfa1.vortex.writer.encode.UuidExtensionEncoder;

import java.sql.JDBCType;
import java.sql.Types;
import java.util.Locale;

final class SqlTypeToDType {

    private SqlTypeToDType() {
    }

    static DType map(int sqlType, String typeName, boolean nullable) {
        // JDBC has no Types.UUID constant; drivers expose UUID columns under varying
        // sqlType values (PostgreSQL Types.OTHER, H2 Types.BINARY or a driver-private
        // value). The vendor type name is "uuid" / "UUID" across both — detect on that.
        if (typeName != null && typeName.equalsIgnoreCase("uuid")) {
            return UuidExtensionEncoder.INSTANCE.dtype(nullable);
        }
        return switch (sqlType) {
            case Types.BIGINT -> new DType.Primitive(PType.I64, nullable);
            case Types.INTEGER -> new DType.Primitive(PType.I32, nullable);
            case Types.SMALLINT -> new DType.Primitive(PType.I16, nullable);
            case Types.TINYINT -> new DType.Primitive(PType.I8, nullable);
            case Types.DOUBLE, Types.DECIMAL, Types.NUMERIC -> new DType.Primitive(PType.F64, nullable);
            case Types.REAL, Types.FLOAT -> new DType.Primitive(PType.F32, nullable);
            case Types.BOOLEAN, Types.BIT -> new DType.Bool(nullable);
            case Types.VARCHAR, Types.CHAR, Types.LONGVARCHAR,
                 Types.NVARCHAR, Types.NCHAR, Types.LONGNVARCHAR, Types.CLOB -> new DType.Utf8(nullable);
            case Types.DATE -> DateExtensionEncoder.INSTANCE.dtype(nullable);
            case Types.TIME -> TimeExtensionEncoder.INSTANCE.dtype(nullable);
            case Types.TIMESTAMP -> TimestampExtensionEncoder.INSTANCE.dtype(nullable);
            case Types.ARRAY -> new DType.List(element(typeName), nullable);
            default -> throw new UnsupportedOperationException("unsupported SQL type: " + sqlType + " (" + typeName + ")");
        };
    }

    /// The element type of an array column, read off its type name as Calcite and Avatica write it
    /// (`INTEGER ARRAY`), since result-set metadata names no element type. An element may be `NULL`.
    private static DType element(String typeName) {
        String suffix = " ARRAY";
        if (typeName == null || !typeName.toUpperCase(Locale.ROOT).endsWith(suffix)) {
            throw new UnsupportedOperationException("unsupported SQL array type: " + typeName);
        }
        String name = typeName.substring(0, typeName.length() - suffix.length()).strip();
        if (name.toUpperCase(Locale.ROOT).endsWith(suffix)) {
            // Avatica reads a nested array back as its outer array's element type, which fails
            throw new UnsupportedOperationException("unsupported nested SQL array type: " + typeName);
        }
        // the SQL standard's spellings, as H2 writes them, for the names JDBCType knows
        // a precision or length (`DECIMAL(2, 1)`, `CHAR(1)`) is not part of the type's name
        String jdbcName = switch (name.replaceAll("\\(.*\\)", "").strip().toUpperCase(Locale.ROOT)) {
            case "CHARACTER VARYING" -> "VARCHAR";
            case "CHARACTER" -> "CHAR";
            case "DOUBLE PRECISION" -> "DOUBLE";
            case String other -> other;
        };
        int sqlType;
        try {
            sqlType = JDBCType.valueOf(jdbcName).getVendorTypeNumber();
        } catch (IllegalArgumentException e) {
            throw new UnsupportedOperationException("unsupported SQL array element type: " + typeName, e);
        }
        return map(sqlType, name, true);
    }
}

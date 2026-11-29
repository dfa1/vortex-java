package io.github.dfa1.vortex.core.proto;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import javax.annotation.processing.Generated;

/// Generated from proto3 message {@code vortex.encodings.WidenMetadata}.
/// Do not edit by hand — regenerate via {@code ./mvnw generate-sources -pl core -P regenerate-sources}.
/// @param integer field tag 1
/// @param decimal_precision field tag 2
@Generated("io.github.dfa1.vortex.protogen.CodeGen")
public record ProtoWidenMetadata(
        Integer integer,
        Integer decimal_precision
) {

    /// Decodes a {@code vortex.encodings.WidenMetadata} from a slice of a memory segment.
    /// @param __seg backing segment
    /// @param __off start offset in bytes
    /// @param __len payload length in bytes
    /// @return decoded record
    /// @throws IOException if the slice is malformed or truncated
    public static ProtoWidenMetadata decode(MemorySegment __seg, long __off, long __len) throws IOException {
        ProtoReader r = new ProtoReader(__seg, __off, __len);
        Integer integer = null;
        Integer decimal_precision = null;
        while (r.hasMore()) {
            int tag = r.readVarint32();
            switch (tag >>> 3) {
                case 1 -> {
                    integer = r.readVarint32();
                }
                case 2 -> {
                    decimal_precision = r.readVarint32();
                }
                default -> r.skipField(tag & 7);
            }
        }
        return new ProtoWidenMetadata(integer, decimal_precision);
    }

    /// Encodes this record to a proto3-wire-format byte array.
    /// @return encoded bytes
    public byte[] encode() {
        ProtoWriter w = new ProtoWriter();
        encodeTo(w);
        return w.toByteArray();
    }

    void encodeTo(ProtoWriter w) {
        if (integer != null) {
            w.writeTag(1, 0);
            w.writeVarint32(integer);
        }
        if (decimal_precision != null) {
            w.writeTag(2, 0);
            w.writeVarint32(decimal_precision);
        }
    }

    /// Factory for oneof case {@code integer} (field tag 1).
    /// @param value the value to set
    /// @return a record with only the {@code integer} component set
    public static ProtoWidenMetadata ofInteger(Integer value) {
        return new ProtoWidenMetadata(value, null);
    }

    /// Factory for oneof case {@code decimal_precision} (field tag 2).
    /// @param value the value to set
    /// @return a record with only the {@code decimal_precision} component set
    public static ProtoWidenMetadata ofDecimalPrecision(Integer value) {
        return new ProtoWidenMetadata(null, value);
    }
}

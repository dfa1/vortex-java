package io.github.dfa1.vortex.core.proto;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import javax.annotation.processing.Generated;

/// Generated from proto3 message {@code vortex.encodings.UnaryMetadata}.
/// Do not edit by hand — regenerate via {@code ./mvnw generate-sources -pl core -P regenerate-sources}.
/// @param num_ones field tag 1
/// @param offset field tag 2
@Generated("io.github.dfa1.vortex.protogen.CodeGen")
public record ProtoUnaryMetadata(
        long num_ones,
        int offset
) {

    /// Decodes a {@code vortex.encodings.UnaryMetadata} from a slice of a memory segment.
    /// @param __seg backing segment
    /// @param __off start offset in bytes
    /// @param __len payload length in bytes
    /// @return decoded record
    /// @throws IOException if the slice is malformed or truncated
    public static ProtoUnaryMetadata decode(MemorySegment __seg, long __off, long __len) throws IOException {
        ProtoReader r = new ProtoReader(__seg, __off, __len);
        long num_ones = 0;
        int offset = 0;
        while (r.hasMore()) {
            int tag = r.readVarint32();
            switch (tag >>> 3) {
                case 1 -> {
                    num_ones = r.readVarint64();
                }
                case 2 -> {
                    offset = r.readVarint32();
                }
                default -> r.skipField(tag & 7);
            }
        }
        return new ProtoUnaryMetadata(num_ones, offset);
    }

    /// Encodes this record to a proto3-wire-format byte array.
    /// @return encoded bytes
    public byte[] encode() {
        ProtoWriter w = new ProtoWriter();
        encodeTo(w);
        return w.toByteArray();
    }

    void encodeTo(ProtoWriter w) {
        if (num_ones != 0L) {
            w.writeTag(1, 0);
            w.writeVarint64(num_ones);
        }
        if (offset != 0) {
            w.writeTag(2, 0);
            w.writeVarint32(offset);
        }
    }
}

package io.github.dfa1.vortex.core.proto;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import javax.annotation.processing.Generated;

/// Generated from proto3 message {@code vortex.encodings.EliasFanoMetadata}.
/// Do not edit by hand — regenerate via {@code ./mvnw generate-sources -pl core -P regenerate-sources}.
/// @param lower_bits field tag 1
/// @param num_buckets field tag 2
@Generated("io.github.dfa1.vortex.protogen.CodeGen")
public record ProtoEliasFanoMetadata(
        int lower_bits,
        long num_buckets
) {

    /// Decodes a {@code vortex.encodings.EliasFanoMetadata} from a slice of a memory segment.
    /// @param __seg backing segment
    /// @param __off start offset in bytes
    /// @param __len payload length in bytes
    /// @return decoded record
    /// @throws IOException if the slice is malformed or truncated
    public static ProtoEliasFanoMetadata decode(MemorySegment __seg, long __off, long __len) throws IOException {
        ProtoReader r = new ProtoReader(__seg, __off, __len);
        int lower_bits = 0;
        long num_buckets = 0;
        while (r.hasMore()) {
            int tag = r.readVarint32();
            switch (tag >>> 3) {
                case 1 -> {
                    lower_bits = r.readVarint32();
                }
                case 2 -> {
                    num_buckets = r.readVarint64();
                }
                default -> r.skipField(tag & 7);
            }
        }
        return new ProtoEliasFanoMetadata(lower_bits, num_buckets);
    }

    /// Encodes this record to a proto3-wire-format byte array.
    /// @return encoded bytes
    public byte[] encode() {
        ProtoWriter w = new ProtoWriter();
        encodeTo(w);
        return w.toByteArray();
    }

    void encodeTo(ProtoWriter w) {
        if (lower_bits != 0) {
            w.writeTag(1, 0);
            w.writeVarint32(lower_bits);
        }
        if (num_buckets != 0L) {
            w.writeTag(2, 0);
            w.writeVarint64(num_buckets);
        }
    }
}

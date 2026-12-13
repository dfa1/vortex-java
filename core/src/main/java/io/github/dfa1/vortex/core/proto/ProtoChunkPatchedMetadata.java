package io.github.dfa1.vortex.core.proto;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import javax.annotation.processing.Generated;

/// Generated from proto3 message {@code vortex.encodings.ChunkPatchedMetadata}.
/// Do not edit by hand — regenerate via {@code ./mvnw generate-sources -pl core -P regenerate-sources}.
/// @param chunk_relative field tag 1
/// @param operation field tag 2
@Generated("io.github.dfa1.vortex.protogen.CodeGen")
public record ProtoChunkPatchedMetadata(
        ProtoPatchesMetadata chunk_relative,
        Integer operation
) {

    /// Decodes a {@code vortex.encodings.ChunkPatchedMetadata} from a slice of a memory segment.
    /// @param __seg backing segment
    /// @param __off start offset in bytes
    /// @param __len payload length in bytes
    /// @return decoded record
    /// @throws IOException if the slice is malformed or truncated
    public static ProtoChunkPatchedMetadata decode(MemorySegment __seg, long __off, long __len) throws IOException {
        ProtoReader r = new ProtoReader(__seg, __off, __len);
        ProtoPatchesMetadata chunk_relative = null;
        Integer operation = null;
        while (r.hasMore()) {
            int tag = r.readVarint32();
            switch (tag >>> 3) {
                case 1 -> {
                    MemorySegment __slice = r.readLenDelimSegment();
                    chunk_relative = ProtoPatchesMetadata.decode(__slice, 0, __slice.byteSize());
                }
                case 2 -> {
                    operation = r.readVarint32();
                }
                default -> r.skipField(tag & 7);
            }
        }
        return new ProtoChunkPatchedMetadata(chunk_relative, operation);
    }

    /// Encodes this record to a proto3-wire-format byte array.
    /// @return encoded bytes
    public byte[] encode() {
        ProtoWriter w = new ProtoWriter();
        encodeTo(w);
        return w.toByteArray();
    }

    void encodeTo(ProtoWriter w) {
        if (chunk_relative != null) {
            w.writeTag(1, 2);
            int __mark = w.beginLenDelim();
            chunk_relative.encodeTo(w);
            w.endLenDelim(__mark);
        }
        if (operation != null) {
            w.writeTag(2, 0);
            w.writeVarint32(operation);
        }
    }

    /// Factory for oneof case {@code chunk_relative} (field tag 1).
    /// @param value the value to set
    /// @return a record with only the {@code chunk_relative} component set
    public static ProtoChunkPatchedMetadata ofChunkRelative(ProtoPatchesMetadata value) {
        return new ProtoChunkPatchedMetadata(value, null);
    }
}

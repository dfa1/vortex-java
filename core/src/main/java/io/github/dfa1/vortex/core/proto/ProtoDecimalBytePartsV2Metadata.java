package io.github.dfa1.vortex.core.proto;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import javax.annotation.processing.Generated;

/// Generated from proto3 message {@code vortex.encodings.DecimalBytePartsV2Metadata}.
/// Do not edit by hand — regenerate via {@code ./mvnw generate-sources -pl core -P regenerate-sources}.
/// @param msp_ptype field tag 1
/// @param lower_part_ptypes field tag 2
@Generated("io.github.dfa1.vortex.protogen.CodeGen")
public record ProtoDecimalBytePartsV2Metadata(
        ProtoPType msp_ptype,
        java.util.List<Integer> lower_part_ptypes
) {

    /// Decodes a {@code vortex.encodings.DecimalBytePartsV2Metadata} from a slice of a memory segment.
    /// @param __seg backing segment
    /// @param __off start offset in bytes
    /// @param __len payload length in bytes
    /// @return decoded record
    /// @throws IOException if the slice is malformed or truncated
    public static ProtoDecimalBytePartsV2Metadata decode(MemorySegment __seg, long __off, long __len) throws IOException {
        ProtoReader r = new ProtoReader(__seg, __off, __len);
        ProtoPType msp_ptype = ProtoPType.U8;
        java.util.List<Integer> lower_part_ptypes = new java.util.ArrayList<>();
        while (r.hasMore()) {
            int tag = r.readVarint32();
            switch (tag >>> 3) {
                case 1 -> {
                    int __ev = r.readVarint32();
                    try {
                        msp_ptype = ProtoPType.fromValue(__ev);
                    } catch (IllegalArgumentException __iae) {
                        throw new IOException("unknown ProtoPType value: " + __ev);
                    }
                }
                case 2 -> {
                    int wt = tag & 7;
                    if (wt == 2) {
                        int len = r.readVarint32();
                        java.util.List<Integer> __target = lower_part_ptypes;
                        r.readPacked(len, reader -> __target.add(reader.readVarint32()));
                    } else {
                        lower_part_ptypes.add(r.readVarint32());
                    }
                }
                default -> r.skipField(tag & 7);
            }
        }
        return new ProtoDecimalBytePartsV2Metadata(msp_ptype, lower_part_ptypes);
    }

    /// Encodes this record to a proto3-wire-format byte array.
    /// @return encoded bytes
    public byte[] encode() {
        ProtoWriter w = new ProtoWriter();
        encodeTo(w);
        return w.toByteArray();
    }

    void encodeTo(ProtoWriter w) {
        if (msp_ptype.value() != 0) {
            w.writeTag(1, 0);
            w.writeVarint32(msp_ptype.value());
        }
        if (!lower_part_ptypes.isEmpty()) {
            w.writeTag(2, 2);
            int __mark = w.beginLenDelim();
            for (Integer __v : lower_part_ptypes) {
                w.writeVarint32(__v);
            }
            w.endLenDelim(__mark);
        }
    }
}

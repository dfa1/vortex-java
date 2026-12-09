package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.core.fbs.FbsArray;
import io.github.dfa1.vortex.core.fbs.FbsArrayNode;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.reader.SegmentSpec;
import io.github.dfa1.vortex.reader.VortexReader;

import java.lang.foreign.MemorySegment;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/// The encodings a file's segments use: the footer's encoding list holds every id the editions
/// allow, as Rust seeds it (#853), so it no longer tells which ones a write picked.
final class UsedEncodings {

    private UsedEncodings() {
    }

    /// Every encoding id the array nodes of `reader`'s segments reference.
    static Set<EncodingId> of(VortexReader reader) {
        Set<EncodingId> used = new LinkedHashSet<>();
        List<EncodingId> specs = reader.footer().arraySpecs();
        for (SegmentSpec spec : reader.footer().segmentSpecs()) {
            MemorySegment seg = reader.rawSegment(spec);
            int fbLen = seg.get(VortexFormat.LE_INT, seg.byteSize() - 4L);
            FbsArray array = FbsArray.getRootAsFbsArray(seg.asSlice(seg.byteSize() - 4L - fbLen, fbLen));
            collect(array.root(), specs, used);
        }
        return used;
    }

    private static void collect(FbsArrayNode node, List<EncodingId> specs, Set<EncodingId> used) {
        used.add(specs.get(node.encoding()));
        for (int i = 0; i < node.childrenLength(); i++) {
            collect(node.children(i), specs, used);
        }
    }
}

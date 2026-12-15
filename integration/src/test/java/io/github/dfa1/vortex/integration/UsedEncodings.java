package io.github.dfa1.vortex.integration;

import io.github.dfa1.vortex.core.fbs.FbsArray;
import io.github.dfa1.vortex.core.fbs.FbsArrayNode;
import io.github.dfa1.vortex.core.io.VortexFormat;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.inspect.InspectorTree;
import io.github.dfa1.vortex.reader.SegmentSpec;
import io.github.dfa1.vortex.reader.VortexReader;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// The encodings a file's segments use: the footer's encoding list holds every id the editions
/// allow, as Rust seeds it (#853), so it no longer tells which ones a write picked.
final class UsedEncodings {

    private UsedEncodings() {
    }

    /// The encoding ids each top-level column of `file` uses, by column name, as the inspector tree
    /// reports them: what a test pins to show its columns hit the encoding it is about.
    static Map<String, Set<String>> byColumn(Path file) throws IOException {
        Map<String, Set<String>> byColumn = new HashMap<>();
        try (VortexReader reader = VortexReader.open(file)) {
            for (InspectorTree.Node column : InspectorTree.build(reader).root().children()) {
                column.fieldName().ifPresent(name -> byColumn.put(name, column.usedEncodings()));
            }
        }
        return byColumn;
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

package io.github.dfa1.vortex.performance;

import io.github.dfa1.vortex.core.error.VortexException;
import io.github.dfa1.vortex.core.model.EncodingId;
import io.github.dfa1.vortex.inspect.InspectorTree;
import io.github.dfa1.vortex.reader.ReadRegistry;
import io.github.dfa1.vortex.reader.VortexReader;

import java.io.IOException;
import java.nio.file.Path;

/// Setup-time guard for the per-encoding `JavaVsJni*Benchmark`s: fails the trial when a file does
/// not hold the encoding the benchmark claims to measure, so a compressor change on either side
/// cannot silently turn it into a benchmark of some other encoding.
///
/// Each benchmark checks both its vortex-java and its vortex-jni file: the two writers keep their
/// defaults, so the files hold what each compressor really picks, and the guard proves both picked
/// the encoding under test.
final class EncodingGuard {

    private EncodingGuard() {
    }

    /// Fails unless `encoding` is used anywhere in the file's array trees.
    ///
    /// @param path     the file to inspect
    /// @param registry the registry to open it with
    /// @param encoding the encoding the benchmark measures
    /// @throws IOException if the file cannot be read
    static void requireEncoding(Path path, ReadRegistry registry, EncodingId encoding) throws IOException {
        try (VortexReader vf = VortexReader.open(path, registry)) {
            InspectorTree tree = InspectorTree.build(vf);
            if (!tree.usedEncodings().contains(encoding.id())) {
                throw new VortexException("expected " + encoding.id() + " in " + path.getFileName()
                        + ", but used encodings were " + tree.usedEncodings());
            }
        }
    }

    /// Fails unless the file holds a dictionary, as a `vortex.dict` layout (Rust's choice for a
    /// low-cardinality column, one dictionary shared across chunks) or a `vortex.dict` encoding
    /// inside a chunk.
    ///
    /// @param path     the file to inspect
    /// @param registry the registry to open it with
    /// @throws IOException if the file cannot be read
    static void requireDict(Path path, ReadRegistry registry) throws IOException {
        try (VortexReader vf = VortexReader.open(path, registry)) {
            InspectorTree tree = InspectorTree.build(vf);
            if (!hasDictLayout(tree.root()) && !tree.usedEncodings().contains(EncodingId.VORTEX_DICT.id())) {
                throw new VortexException("expected a vortex.dict layout or encoding in " + path.getFileName()
                        + ", but used encodings were " + tree.usedEncodings());
            }
        }
    }

    private static boolean hasDictLayout(InspectorTree.Node node) {
        if (node.layout().isDict()) {
            return true;
        }
        for (InspectorTree.Node child : node.children()) {
            if (hasDictLayout(child)) {
                return true;
            }
        }
        return false;
    }
}

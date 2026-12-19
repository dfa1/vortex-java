package io.github.dfa1.vortex.reader.decode;

import io.github.dfa1.vortex.core.model.EncodingId;

/// Whether a decoder may write into the buffer its first child decodes to.
///
/// Rust's decompress kernels map a buffer in place when they own it uniquely
/// (`into_buffer_mut`, `try_into_buffer_mut`): FoR adds its reference, ZigZag and ALP decode
/// their values, each into the buffer the child handed back. Java has no reference count, so
/// ownership is read off the encoding tree instead. A bit-packed node always unpacks into a
/// buffer allocated by that very decode and referenced nowhere else; FoR and ZigZag over such a
/// child map it in place and hand the same buffer on. A child of that shape therefore returns
/// a buffer the parent owns, as long as its array exposes a segment at all: the paths that do
/// not map in place (a broadcast, a buffer too small) return no segment, and the parent falls
/// back to allocating.
final class OwnedChild {

    private OwnedChild() {
    }

    /// Returns whether the first child of the node being decoded hands back a buffer this
    /// decode allocated and nothing else references.
    ///
    /// @param ctx the parent's decode context
    /// @return `true` when the parent may map the child's segment in place
    static boolean firstChildOwned(DecodeContext ctx) {
        ArrayNode[] children = ctx.node().children();
        return children.length > 0 && owned(children[0]);
    }

    private static boolean owned(ArrayNode node) {
        EncodingId id = node.encodingId();
        if (EncodingId.FASTLANES_BITPACKED.equals(id)) {
            return true;
        }
        if (EncodingId.FASTLANES_FOR.equals(id) || EncodingId.VORTEX_ZIGZAG.equals(id)) {
            return node.children().length > 0 && owned(node.children()[0]);
        }
        return false;
    }
}

package io.github.dfa1.vortex.calcite;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;

/// Files in the legacy `vortex.stats` shape that vortex-java up to 0.22 wrote for an edition before
/// `core2026.08.0`: one zone per `writeChunk` batch, with a per-zone sum. The zone-sum push-down
/// reads those sums; today's writer, as Rust 0.96, writes none, so the tests read these checked-in
/// files (`src/test/resources/fixtures/legacy-stats`).
///
/// Each one is written by the lambda next to its use. With `VORTEX_LEGACY_FIXTURES` set to a
/// directory, the lambda runs and writes the file there instead: run against vortex-java 0.22 (a
/// worktree of `ed7715ff0`), that regenerates the fixtures.
final class LegacyFiles {

    /// Writes one fixture file.
    @FunctionalInterface
    interface Writer {
        void write(Path file) throws Exception;
    }

    private LegacyFiles() {
    }

    /// The legacy fixture `name`, or, when regenerating, the file `writer` writes.
    ///
    /// @param name   the fixture's file name
    /// @param writer how the file was written, with the legacy edition
    /// @return its path
    static Path file(String name, Writer writer) throws Exception {
        String regenerate = System.getenv("VORTEX_LEGACY_FIXTURES");
        if (regenerate != null) {
            Path out = Path.of(regenerate).resolve(name);
            Files.createDirectories(out.getParent());
            Files.deleteIfExists(out);
            writer.write(out);
            return out;
        }
        URL url = LegacyFiles.class.getResource("/fixtures/legacy-stats/" + name);
        if (url == null) {
            throw new IOException("no legacy-stats fixture " + name);
        }
        try {
            return Path.of(url.toURI());
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }
}

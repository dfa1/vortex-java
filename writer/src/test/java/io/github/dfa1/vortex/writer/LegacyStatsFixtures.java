package io.github.dfa1.vortex.writer;

import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;

/// Files in the legacy `vortex.stats` shape older writers wrote, one zone per batch with a per-zone
/// sum (`src/test/resources/fixtures/legacy-stats`, its README lists them). The writer now writes
/// Rust 0.96's legacy table, so reader tests of the older shape, and pruning tests that need small,
/// separately zoned batches, read these.
final class LegacyStatsFixtures {

    private LegacyStatsFixtures() {
    }

    /// The fixture called `name`.
    ///
    /// @param name the file name, e.g. `i64-three-batches.vortex`
    /// @return its path
    static Path path(String name) {
        URL url = LegacyStatsFixtures.class.getResource("/fixtures/legacy-stats/" + name);
        if (url == null) {
            throw new IllegalArgumentException("no legacy-stats fixture " + name);
        }
        try {
            return Path.of(url.toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}

package io.github.dfa1.vortex.integration;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

/// Single source of truth for the `vortex-compat-fixtures` S3 bucket: the pinned snapshot
/// version, the derived array-fixture base URL, and the shared download/cache wrapper every
/// fixture-based integration test needs.
///
/// Update [#VERSION] here — not per test class — when the Rust reference bumps, and append it to
/// [#RELEASES]. Before this class existed, three test classes each hardcoded their own copy of the
/// version and the bucket host, which meant a version bump had to be found-and-replaced three
/// times with no compiler check that all three agreed.
final class RustFixtures {

    /// The `vortex-compat-fixtures` S3 snapshot these tests pull from. Keep in sync with
    /// `vortex-jni.version` in the root POM: a skew between the two means the live JNI
    /// writer/reader and the static Rust fixtures are exercising different wire formats, so a
    /// wire-format change in between would go uncaught by the fixture-based tests.
    static final String VERSION = "v0.97.0";

    /// Every release the bucket holds a snapshot of, oldest first, up to [#VERSION]: files written
    /// by any of them must keep reading.
    static final List<String> RELEASES = List.of(
            "v0.64.0", "v0.68.0", "v0.69.0", "v0.70.0", "v0.71.0", "v0.72.0", "v0.73.0", "v0.74.0",
            "v0.75.0", "v0.76.0", "v0.77.0", "v0.78.0", "v0.79.0", "v0.80.0", "v0.81.0", "v0.82.0",
            "v0.83.0", "v0.84.0", "v0.85.0", "v0.86.0", "v0.86.1", "v0.87.0", "v0.88.0", "v0.89.0",
            "v0.90.0", "v0.91.0", "v0.92.0", "v0.93.0", "v0.94.0", "v0.95.0", "v0.96.0", VERSION);

    private static final String BUCKET_HOST = "https://vortex-compat-fixtures.s3.amazonaws.com";
    private static final Path CACHE_ROOT = LocalHttpCache.ROOT.resolve("vortex-compat-fixtures");

    private RustFixtures() {
    }

    /// The download URL for a fixture file under the pinned snapshot's `arrays/` prefix.
    ///
    /// @param name fixture file name (e.g. `"primitives.vortex"`)
    /// @return the fixture's S3 URL
    static URI arrayUri(String name) {
        return arrayUri(VERSION, name);
    }

    private static URI arrayUri(String release, String name) {
        return URI.create(BUCKET_HOST + "/" + release + "/arrays/" + name);
    }

    /// Downloads a fixture of the pinned snapshot into `tmp` if not already present in the shared
    /// local cache.
    ///
    /// @param tmp  the test's `@TempDir`, used as the download destination on a cache miss
    /// @param name fixture file name
    /// @return the local path to the fixture: the cached copy, or the freshly downloaded one
    /// @throws Exception if the download fails for a reason other than a transient 5xx
    static Path downloadArray(Path tmp, String name) throws Exception {
        return downloadArray(tmp, VERSION, name);
    }

    /// Downloads a fixture of `release`'s snapshot, as [#downloadArray(Path, String)] does.
    ///
    /// @param tmp     the test's `@TempDir`
    /// @param release one of [#RELEASES]
    /// @param name    fixture file name
    /// @return the local path to the fixture
    /// @throws Exception if the download fails for a reason other than a transient 5xx
    static Path downloadArray(Path tmp, String release, String name) throws Exception {
        return LocalHttpCache.downloadIfMissing(tmp, CACHE_ROOT.resolve(release), arrayUri(release, name), name);
    }

    /// Skips the running test (via `assumeTrue`) if the fixture bucket cannot be reached at all.
    static void assumeNetworkAvailable() {
        LocalHttpCache.assumeNetworkAvailable(URI.create(BUCKET_HOST));
    }
}

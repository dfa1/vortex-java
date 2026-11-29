package io.github.dfa1.vortex.integration;

import dev.vortex.api.ImmutableScanOptions;
import dev.vortex.api.ScanOptions;

/// vortex-jni's scan is unordered by default (`ScanOptions#ordered()` is `false`): when the CPU is
/// busy, as with test classes running concurrently, its partitions come back out of row order. Every
/// test that compares vortex-jni output row by row scans with [#ordered(ScanOptions)].
final class JniScans {

    private JniScans() {
    }

    /// The same options, with the scan returning rows in file order.
    ///
    /// @param options the options to copy
    /// @return a copy of `options` with `ordered` set
    static ScanOptions ordered(ScanOptions options) {
        return ImmutableScanOptions.copyOf(options).withOrdered(true);
    }
}

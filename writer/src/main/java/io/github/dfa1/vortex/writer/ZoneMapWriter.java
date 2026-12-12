package io.github.dfa1.vortex.writer;

import io.github.dfa1.vortex.core.model.ColumnName;
import io.github.dfa1.vortex.core.model.DType;
import io.github.dfa1.vortex.writer.encode.RowCount;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/// The per-column zone maps of one [VortexWriter], written at close when
/// [WriteOptions#enableZoneMaps()] is set.
///
/// Each column's stats accumulate over fixed 8192-row zones fed from the raw batches, independent of
/// chunking, as Rust's `ZonedStrategy` does. They are written as Rust's `vortex.zoned` table (edition
/// `core2026.08.0` on), or for an earlier edition as the legacy `vortex.stats` table Rust 0.96 writes
/// over the same zones.
final class ZoneMapWriter {

    private final WriteOptions options;
    private final boolean zonedLayout;
    private final SegmentEncoder encoder;
    private final SegmentSink sink;
    // Per-column zone-maps, populated by flush() in close().
    private final Map<ColumnName, ZoneMapRef> zoneMaps;
    private final Map<ColumnName, ZoneAccumulator> zoneAccumulators;
    // Each column's zone stats accumulate on the executor, chained so a column's batches still
    // arrive in order; flush waits for every chain.
    private final Map<ColumnName, CompletableFuture<Void>> zoneTails;

    ZoneMapWriter(WriteOptions options, boolean zonedLayout, SegmentEncoder encoder, SegmentSink sink) {
        this.options = options;
        this.zonedLayout = zonedLayout;
        this.encoder = encoder;
        this.sink = sink;
        this.zoneMaps = new LinkedHashMap<>();
        this.zoneAccumulators = new LinkedHashMap<>();
        this.zoneTails = new LinkedHashMap<>();
    }

    /// Feeds one batch of a column to its zone accumulator, on the executor.
    void add(ColumnName colName, DType colDtype, Object batch) {
        if (!options.enableZoneMaps()) {
            return;
        }
        ZoneAccumulator acc = zoneAccumulators.computeIfAbsent(colName, _ -> new ZoneAccumulator(colDtype));
        zoneTails.put(colName, zoneTails.getOrDefault(colName, CompletableFuture.completedFuture(null))
                .thenRunAsync(() -> acc.add(batch, RowCount.of(batch)), options.executor()));
    }

    /// Writes every column's zone map: Rust's `vortex.zoned` table, or for an edition before it the
    /// legacy `vortex.stats` one, which Rust 0.96 writes over the same 8192-row zones. Must run before
    /// the sink finishes, so the stats-table segments are present in `segment_specs`.
    void flush() throws IOException {
        if (!options.enableZoneMaps()) {
            return;
        }
        joinZoneTails();
        for (Map.Entry<ColumnName, ZoneAccumulator> e : zoneAccumulators.entrySet()) {
            ZoneAccumulator acc = e.getValue();
            acc.finish();
            if (acc.zoneCount() == 0) {
                continue;
            }
            if (zonedLayout) {
                int zonesSegIdx = sink.write(e.getKey(), acc.tableDtype(), acc.tableData(), encoder.zoneTableEncoder(),
                        Set.of());
                zoneMaps.put(e.getKey(), new ZoneMapRef(zonesSegIdx, acc.zoneCount(), acc.metadata()));
            } else {
                int zonesSegIdx = sink.write(e.getKey(), acc.legacyTableDtype(), acc.legacyTableData(),
                        encoder.zoneTableEncoder(), Set.of());
                zoneMaps.put(e.getKey(), new ZoneMapRef(zonesSegIdx, acc.zoneCount(), acc.legacyMetadata()));
            }
        }
    }

    /// The zone maps [#flush] wrote, per column.
    Map<ColumnName, ZoneMapRef> written() {
        return Collections.unmodifiableMap(zoneMaps);
    }

    private void joinZoneTails() throws IOException {
        try {
            CompletableFuture.allOf(zoneTails.values().toArray(CompletableFuture[]::new)).join();
        } catch (CompletionException e) {
            throw SegmentSink.rethrowCause(e);
        }
    }

    /// Per-column zone-map: the flat segment holding the per-zone stats table, the zone count, and
    /// the zoned layout's metadata.
    @SuppressWarnings("java:S6218") // internal data carrier; record components are arrays of immutable primitives or refs that flow through pipelines without ever being compared.
    record ZoneMapRef(int zonesSegIdx, long nZones, byte[] metadata) {
    }
}

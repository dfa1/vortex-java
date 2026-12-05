package io.github.dfa1.vortex.demo.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LogStoreTest {

    @TempDir
    Path dir;

    private final List<LogStore> opened = new ArrayList<>();

    @Test
    void searchFiltersRowsAndSkipsFilesOutsideTheTimeRange() throws Exception {
        // Given: two sealed files, [0, 19_999] and [100_000, 119_999]; 20k rows each span
        // several 8192-row zones, so the row filter runs on chunks the zone maps kept
        LogStore sut = open();
        sut.append(events(0));
        sut.flush();
        sut.append(events(100_000));
        sut.flush();
        List<LogEvent> out = new ArrayList<>();

        // When
        LogStore.Pruning result = sut.search(5_000, 15_000, "ERROR", "payments", 1_000, out);

        // Then: only the first file is opened, and every line honors all three predicates
        assertThat(result).isEqualTo(new LogStore.Pruning(1, 1));
        assertThat(out).isNotEmpty().allSatisfy(e -> {
            assertThat(e.ts()).isBetween(5_000L, 15_000L);
            assertThat(e.level()).isEqualTo("ERROR");
            assertThat(e.service()).isEqualTo("payments");
        });
        assertThat(out).hasSize((int) events(0).stream()
                .filter(e -> e.ts() >= 5_000 && e.ts() <= 15_000)
                .filter(e -> e.level().equals("ERROR") && e.service().equals("payments"))
                .count());
    }

    @Test
    void bucketSplitAcrossFilesMergesIntoOne() throws Exception {
        // Given: one 10-second bucket whose rows sit in two files; buckets now accumulate per run
        // of rows and must merge back together when the next file continues the same bucket
        LogStore sut = open();
        sut.append(List.of(new LogEvent(1_000, "auth", "INFO", "a", 200, 10, "ok"),
                new LogEvent(2_000, "auth", "ERROR", "b", 503, 70, "boom")));
        sut.flush();
        sut.append(List.of(new LogEvent(3_000, "auth", "INFO", "c", 200, 20, "ok"),
                new LogEvent(12_000, "auth", "INFO", "d", 200, 5, "ok")));
        sut.flush();
        Map<Long, LogStore.Bucket> result = new TreeMap<>();

        // When
        sut.metrics(0, 19_999, 10_000, null, result);

        // Then
        assertThat(result).containsExactly(
                Map.entry(0L, new LogStore.Bucket(0, 3, 1, 100, 70)),
                Map.entry(10_000L, new LogStore.Bucket(10_000, 1, 0, 5, 5)));
    }

    @Test
    void metricsBucketsRequestsAndErrors() throws Exception {
        // Given
        LogStore sut = open();
        sut.append(events(0));
        sut.flush();
        Map<Long, LogStore.Bucket> out = new TreeMap<>();

        // When
        sut.metrics(0, 19_999, 10_000, null, out);

        // Then: rows 0, 7, ..., 9996 of the first bucket are 500s: 1_429 of them
        assertThat(out.keySet()).containsExactly(0L, 10_000L);
        assertThat(out.get(0L).requests()).isEqualTo(10_000);
        assertThat(out.get(0L).errors()).isEqualTo(1_429);
        assertThat(out.get(10_000L).latencyMax()).isEqualTo(999);
    }

    @Test
    void compactionMergesSmallFilesWithoutLosingOrDuplicatingRows() throws Exception {
        // Given: five tiny files, as a quiet service's 10-second rolls leave behind, appended
        // newest first so the merge has to re-sort across inputs
        LogStore sut = open();
        for (int f = 4; f >= 0; f--) {
            sut.append(List.of(event(f * 10), event(f * 10 + 5)));
            sut.flush();
        }

        // When
        List<Path> result = sut.compact();

        // Then: one file, holding every row once, in time order
        assertThat(result).hasSize(1);
        assertThat(files()).containsExactly(result.getFirst().getFileName().toString());
        List<LogEvent> out = new ArrayList<>();
        assertThat(sut.search(0, 100, null, null, 100, out)).isEqualTo(new LogStore.Pruning(1, 0));
        assertThat(out).extracting(LogEvent::ts).containsExactly(0L, 5L, 10L, 15L, 20L, 25L, 30L, 35L, 40L, 45L);
    }

    @Test
    void compactionNeverMergesAcrossABigFile() throws Exception {
        // Given: three small files, a big one, four small ones. Merging all seven small files
        // would give one file over [0, 75], overlapping the big file's range and defeating the
        // time skip. The big file's messages are random, so they compress past SMALL_FILE_BYTES
        LogStore sut = open();
        for (int f = 0; f < 8; f++) {
            sut.append(f == 3 ? incompressible(30, 35) : List.of(event(f * 10), event(f * 10 + 5)));
            sut.flush();
        }

        // When
        List<Path> result = sut.compact();

        // Then: the three before it are too few to merge; the four after it merge into [40, 75]
        assertThat(result).hasSize(1);
        assertThat(files()).hasSize(5);
        List<LogEvent> out = new ArrayList<>();
        assertThat(sut.search(40, 75, null, null, 100, out)).isEqualTo(new LogStore.Pruning(1, 4));
        assertThat(out).hasSize(8);
    }

    @Test
    void compactionLeavesFewerThanTheMinimumAlone() throws Exception {
        // Given
        LogStore sut = open();
        for (int f = 0; f < LogStore.COMPACT_MIN_FILES - 1; f++) {
            sut.append(List.of(event(f * 10)));
            sut.flush();
        }

        // When
        List<Path> result = sut.compact();

        // Then
        assertThat(result).isEmpty();
        assertThat(files()).hasSize(LogStore.COMPACT_MIN_FILES - 1);
    }

    @Test
    void flushOfAnEmptyBufferWritesNothing() throws Exception {
        // Given
        LogStore sut = open();

        // When
        Path result = sut.flush();

        // Then
        assertThat(result).isNull();
    }

    @Test
    void bufferedEventsSurviveACrash() throws Exception {
        // Given: acknowledged appends, then the process dies before any flush; reopening the
        // directory while the first store is still open is the crash, nothing is closed first
        LogStore crashed = open();
        crashed.append(List.of(event(1), event(2)));
        crashed.append(List.of(event(3)));

        // When
        LogStore sut = open();

        // Then: replayed into the buffer, and sealing them makes them queryable
        assertThat(sut.buffered()).isEqualTo(3);
        sut.flush();
        List<LogEvent> out = new ArrayList<>();
        sut.search(0, 10, null, null, 10, out);
        assertThat(out).containsExactly(event(1), event(2), event(3));
    }

    @Test
    void flushDeletesTheSealedSegmentsSoARestartReplaysNothing() throws Exception {
        // Given
        LogStore first = open();
        first.append(List.of(event(1)));
        first.flush();
        first.append(List.of(event(2)));

        // When
        LogStore sut = open();

        // Then: event 1 is in a .vortex file only; event 2, never sealed, is replayed once, and
        // its segment stays beside the new one until a flush seals it
        assertThat(sut.buffered()).isEqualTo(1);
        assertThat(walSegments()).hasSize(2);
    }

    @Test
    void multiLineMessageSurvivesACrashAsOneEvent() throws Exception {
        // Given: a stack trace body, acknowledged, then the process dies before any flush
        LogEvent stackTrace = new LogEvent(1, "my svc", "ERROR", "", 500, 3, "boom\n\tat A.b(A.java:1)\nstatus=abc");
        open().append(List.of(stackTrace));

        // When
        LogStore sut = open();

        // Then
        sut.flush();
        List<LogEvent> result = new ArrayList<>();
        sut.search(0, 10, null, null, 10, result);
        assertThat(result).containsExactly(stackTrace);
    }

    @Test
    void failedWalRotationKeepsTheBufferedRows() throws Exception {
        // Given: a flush that cannot create the next WAL segment (a read-only directory stands in
        // for EMFILE or ENOSPC). It used to swap the buffer out first, so those rows were lost,
        // and to leave the closed segment current, so every later append failed
        assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        LogStore sut = open();
        sut.append(List.of(event(1)));
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(dir);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
        try {
            assertThatThrownBy(sut::flush).isInstanceOf(IOException.class);
        } finally {
            Files.setPosixFilePermissions(dir, permissions);
        }

        // When
        sut.append(List.of(event(2)));
        sut.flush();

        // Then
        List<LogEvent> result = new ArrayList<>();
        sut.search(0, 10, null, null, 10, result);
        assertThat(result).containsExactly(event(1), event(2));
    }

    @Test
    void interruptedAppendDoesNotWedgeTheWal() throws Exception {
        // Given: an interrupt during a FileChannel write closes the channel; the segment stayed
        // current and closed, so every later append failed until a restart
        LogStore sut = open();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> sut.append(List.of(event(1)))).isInstanceOf(ClosedByInterruptException.class);
        } finally {
            Thread.interrupted();
        }

        // When
        sut.append(List.of(event(2)));

        // Then
        assertThat(sut.buffered()).isEqualTo(1);
        assertThat(open().buffered()).isEqualTo(1);
    }

    @Test
    void crashBetweenSealAndWalDeleteReplaysNothing() throws Exception {
        // Given: the flush sealed event 1, then "crashed" before deleting its segment; putting
        // the segment back after the flush is that crash. Replaying it would store event 1 twice
        LogStore crashed = open();
        crashed.append(List.of(event(1)));
        Path segment = dir.resolve(walSegments().getFirst());
        String text = Files.readString(segment);
        crashed.flush();
        Files.writeString(segment, text);

        // When
        LogStore sut = open();

        // Then: the manifest's log number says the segment is sealed, so it is deleted, not replayed
        assertThat(sut.buffered()).isZero();
        assertThat(segment).doesNotExist();
        List<LogEvent> out = new ArrayList<>();
        sut.search(0, 10, null, null, 10, out);
        assertThat(out).containsExactly(event(1));
    }

    @Test
    void filesTheManifestDoesNotListAreDeletedOnOpen() throws Exception {
        // Given: a sealed file whose manifest edit a crash cut off, as a flush or a compaction
        // leaves it; a directory listing would serve its rows, twice for a compaction's output
        LogStore crashed = open();
        crashed.append(List.of(event(1)));
        crashed.flush();
        Path orphan = dir.resolve("000099.vortex");
        Files.copy(dir.resolve(files().getFirst()), orphan);

        // When
        LogStore sut = open();

        // Then: gone, and its number is never handed out again
        assertThat(orphan).doesNotExist();
        sut.append(List.of(event(2)));
        Path result = sut.flush();
        assertThat(Manifest.number(result)).isGreaterThan(99);
        List<LogEvent> out = new ArrayList<>();
        sut.search(0, 10, null, null, 10, out);
        assertThat(out).containsExactly(event(1), event(2));
    }

    @Test
    void sealedFilesWithoutCurrentRefuseToOpen() throws Exception {
        // Given: power loss undid the CURRENT rename. Taken for a new store, recovery deleted
        // every sealed file as an orphan, and their WAL segments were gone already
        LogStore crashed = open();
        crashed.append(List.of(event(1)));
        crashed.flush();
        Files.delete(dir.resolve("CURRENT"));

        // When / Then
        assertThatThrownBy(this::open).isInstanceOf(IOException.class).hasMessageContaining("no CURRENT");
        assertThat(files()).hasSize(1);
    }

    @Test
    void tornLastManifestEditIsDropped() throws Exception {
        // Given: a crash cut an edit short; it was never fsynced, so nothing relied on it
        LogStore crashed = open();
        crashed.append(List.of(event(1)));
        crashed.flush();
        Path manifest = dir.resolve(Files.readString(dir.resolve("CURRENT")).strip());
        Files.writeString(manifest, "log=9 delete=", StandardOpenOption.APPEND);

        // When
        LogStore sut = open();

        // Then
        List<LogEvent> out = new ArrayList<>();
        sut.search(0, 10, null, null, 10, out);
        assertThat(out).containsExactly(event(1));
    }

    @Test
    void concurrentAppendsAndFlushesLoseAndDuplicateNothing() throws Exception {
        // Given: group commit lets an append return on another append's fsync, and a flush can
        // switch WAL segments between an append's write and its sync; every acknowledged event
        // must end up either sealed or replayable from the WAL, exactly once
        LogStore sut = open();
        int writers = 4;
        int appends = 100;
        int perAppend = 10;
        AtomicBoolean writing = new AtomicBoolean(true);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> flusher = threads.submit(() -> {
                while (writing.get()) {
                    sut.flush();
                }
                return null;
            });
            List<Future<?>> appenders = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                int writer = w;
                appenders.add(threads.submit(() -> {
                    for (int a = 0; a < appends; a++) {
                        List<LogEvent> batch = new ArrayList<>();
                        for (int e = 0; e < perAppend; e++) {
                            batch.add(event(((long) writer * appends + a) * perAppend + e));
                        }
                        sut.append(batch);
                    }
                    return null;
                }));
            }
            for (Future<?> appender : appenders) {
                appender.get();
            }
            writing.set(false);
            flusher.get();
        }

        // When: the process "crashes" here and the directory is reopened
        LogStore reopened = open();

        // Then
        int total = writers * appends * perAppend;
        reopened.flush();
        List<LogEvent> all = new ArrayList<>();
        reopened.search(0, total, null, null, Integer.MAX_VALUE, all);
        assertThat(all).extracting(LogEvent::ts).doesNotHaveDuplicates().hasSize(total);
    }

    @Test
    void tornLastWalLineIsDropped() throws Exception {
        // Given: the crash cut the last write short, mid-line; that append never returned, so the
        // client was never told it was accepted, and parsing the stub would invent an event
        Files.writeString(dir.resolve("000001.log"), event(1).format() + "\nts=2 service=au");

        // When
        LogStore sut = open();

        // Then
        assertThat(sut.buffered()).isEqualTo(1);
    }

    @Test
    void expireDeletesFilesWhoseNewestEventIsPastRetention() throws Exception {
        // Given: files ending at 1_000 and 5_000, and one spanning the cutoff at 3_000
        LogStore sut = open();
        sut.append(List.of(event(500), event(1_000)));
        sut.flush();
        sut.append(List.of(event(2_000), event(4_000)));
        sut.flush();
        sut.append(List.of(event(5_000)));
        sut.flush();

        // When
        List<Path> result = sut.expire(Instant.ofEpochMilli(13_000), Duration.ofSeconds(10));

        // Then: a file goes only once all of it is old, so the spanning one stays
        assertThat(result).hasSize(1);
        assertThat(files()).hasSize(2);
        List<LogEvent> out = new ArrayList<>();
        assertThat(sut.search(0, 1_000, null, null, 10, out)).isEqualTo(new LogStore.Pruning(0, 2));
    }

    @Test
    void statsCountSealedRowsAndBufferedEventsSeparately() throws Exception {
        // Given: 20k sealed rows across two files, plus one event only in the buffer and WAL
        LogStore sut = open();
        sut.append(events(0).subList(0, 10_000));
        sut.flush();
        sut.append(events(0).subList(10_000, 20_000));
        sut.flush();
        sut.append(List.of(event(1)));

        // When
        LogStore.Stats result = sut.stats();

        // Then
        assertThat(result.files()).isEqualTo(2);
        assertThat(result.rows()).isEqualTo(20_000);
        assertThat(result.bytes()).isEqualTo(Files.size(dir.resolve(files().get(0))) + Files.size(dir.resolve(files().get(1))));
        assertThat(result.walBytes()).isEqualTo(event(1).format().length() + 1);
        assertThat(result.buffered()).isEqualTo(1);
    }

    private LogStore open() throws IOException {
        LogStore store = LogStore.open(dir);
        opened.add(store);
        return store;
    }

    @AfterEach
    void closeStores() throws IOException {
        for (LogStore store : opened) {
            store.close();
        }
    }

    private List<String> files() throws IOException {
        return names(".vortex");
    }

    private List<String> walSegments() throws IOException {
        return names(".log");
    }

    private List<String> names(String suffix) throws IOException {
        try (Stream<Path> listing = Files.list(dir)) {
            return listing.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(suffix)).sorted().toList();
        }
    }

    private static LogEvent event(long ts) {
        return new LogEvent(ts, "auth", "INFO", "t" + ts, 200, 1, "ok");
    }

    // 8k rows in [from, to] with 200 random characters of message each: about 1.2 MB sealed
    private static List<LogEvent> incompressible(long from, long to) {
        Random random = new Random(42);
        List<LogEvent> events = new ArrayList<>();
        for (int i = 0; i < 8_000; i++) {
            StringBuilder msg = new StringBuilder();
            random.ints(200, 'a', 'z' + 1).forEach(c -> msg.append((char) c));
            events.add(new LogEvent(random.nextLong(from, to + 1), "auth", "INFO", "t" + i, 200, 1, msg.toString()));
        }
        return events;
    }

    // 20k rows from `base`, one per ms; services and levels cycle at co-prime periods so every
    // combination occurs, and appended in reverse to prove the store sorts by ts before sealing
    private static List<LogEvent> events(long base) {
        String[] services = {"auth", "checkout", "payments"};
        List<LogEvent> events = new ArrayList<>();
        for (int i = 19_999; i >= 0; i--) {
            boolean error = i % 7 == 0;
            events.add(new LogEvent(base + i, services[i % 3], error ? "ERROR" : "INFO", "t" + i,
                    error ? 500 : 200, i % 1_000, error ? "boom" : "ok"));
        }
        return events;
    }
}

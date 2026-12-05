package io.github.dfa1.vortex.demo.telemetry;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/// RocksDB's MANIFEST: the one record of which sealed files are live, what time range each
/// covers, and below which number the WAL is already sealed.
///
/// Every file in the directory takes its number from one increasing counter: WAL segments
/// `000007.log`, sealed files `000008.vortex`, manifests `MANIFEST-000009`. The manifest is an
/// append-only log of edits, one line each (`log=7 next=10 add=8:0:45 delete=3`); appending and
/// fsyncing that line is the commit, so a flush's new file and its WAL floor, or a compaction's
/// output and its deleted inputs, take effect together or not at all. `CURRENT` names the live
/// manifest and is switched by an atomic rename.
///
/// [#recover(Path)] replays the edits, starts a new manifest holding a snapshot of them, and
/// deletes every file they do not account for: a sealed file whose edit a crash cut off, the
/// inputs a crashed compaction had not deleted yet, WAL segments already sealed, old manifests.
final class Manifest implements Closeable {

    /// A live sealed file and the time range of its rows.
    record FileMeta(long number, long minTs, long maxTs) {
    }

    private static final Pattern NUMBERED = Pattern.compile("(MANIFEST-)?(\\d+)(\\.log|\\.vortex)?");
    private static final String CURRENT = "CURRENT";
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    private final Path dir;
    private final FileChannel log;
    private final Map<Long, FileMeta> live;
    private long logNumber;
    private long nextFile;
    /// The commit failure that stopped further edits; `null` while healthy.
    private IOException failed;

    private Manifest(Path dir, FileChannel log, Map<Long, FileMeta> live, long logNumber, long nextFile) {
        this.dir = dir;
        this.log = log;
        this.live = live;
        this.logNumber = logNumber;
        this.nextFile = nextFile;
        this.failed = null;
    }

    /// Replays the manifest `CURRENT` names (none in a new directory), then rolls over to a new
    /// one and deletes the files it does not account for.
    static Manifest recover(Path dir) throws IOException {
        Map<Long, FileMeta> live = new TreeMap<>();
        long logNumber = 0;
        long next = 1;
        Path current = dir.resolve(CURRENT);
        List<Path> listing = list(dir);
        boolean hasData = listing.stream().map(f -> f.getFileName().toString())
                .anyMatch(name -> name.startsWith("MANIFEST-") || name.endsWith(".vortex"));
        if (!Files.exists(current) && hasData) {
            // As RocksDB refuses it: taken for a new store, every sealed file would look orphaned
            // and be deleted, and the WAL behind them is gone already.
            throw new IOException("no CURRENT in " + dir + ", but sealed files or manifests: refusing to open");
        }
        if (Files.exists(current)) {
            String text = Files.readString(dir.resolve(Files.readString(current).strip()));
            // a torn last edit was never committed: dropped, as RocksDB drops a corrupt tail
            for (String line : text.substring(0, text.lastIndexOf('\n') + 1).lines().toList()) {
                try {
                    for (String field : line.split(" ")) {
                        String[] kv = field.split("=", 2);
                        switch (kv[0]) {
                            case "log" -> logNumber = Long.parseLong(kv[1]);
                            case "next" -> next = Long.parseLong(kv[1]);
                            case "add" -> {
                                String[] parts = kv[1].split(":");
                                FileMeta file = new FileMeta(Long.parseLong(parts[0]), Long.parseLong(parts[1]),
                                        Long.parseLong(parts[2]));
                                live.put(file.number(), file);
                            }
                            case "delete" -> live.remove(Long.parseLong(kv[1]));
                            default -> throw new IllegalArgumentException("unknown field " + field);
                        }
                    }
                } catch (RuntimeException e) {
                    throw new IOException("corrupt manifest edit: " + line, e);
                }
            }
        }
        // numbers handed out after the last edit (the WAL opened since, a sealed file the crash
        // orphaned) are taken too; skipping past every file on disk never reuses one
        for (Path file : listing) {
            next = Math.max(next, number(file) + 1);
        }
        long manifestNumber = next++;
        String name = "MANIFEST-" + String.format("%06d", manifestNumber);
        FileChannel channel = FileChannel.open(dir.resolve(name), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        Manifest manifest = new Manifest(dir, channel, live, logNumber, next);
        manifest.commit(List.copyOf(live.values()), List.of(), logNumber);
        Path tmp = dir.resolve(CURRENT + ".tmp");
        Files.writeString(tmp, name + "\n");
        try (FileChannel sync = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
            sync.force(true);
        }
        // the new manifest's entry must be durable before CURRENT names it
        syncDirectory(dir);
        Files.move(tmp, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        // and the rename before the old manifest goes
        syncDirectory(dir);
        for (Path file : listing) {
            String fileName = file.getFileName().toString();
            boolean orphan = fileName.endsWith(".vortex") && !live.containsKey(number(file));
            boolean sealedWal = fileName.endsWith(".log") && number(file) < logNumber;
            boolean oldManifest = fileName.startsWith("MANIFEST-");
            if (orphan || sealedWal || oldManifest || fileName.endsWith(".tmp")) {
                Files.delete(file);
            }
        }
        return manifest;
    }

    /// Hands out the next file number.
    synchronized long newFileNumber() {
        return nextFile++;
    }

    /// The live files, oldest time range first.
    synchronized List<FileMeta> live() {
        List<FileMeta> files = new ArrayList<>(live.values());
        files.sort(Comparator.comparingLong(FileMeta::minTs));
        return files;
    }

    /// Commits one edit: `added` become live, `deleted` stop being live, and the WAL below
    /// `sealedBelow` counts as sealed. Durable once this returns; deleting the files it dropped
    /// is the caller's job, and a crash before that leaves it to [#recover(Path)].
    ///
    /// The log number only rises, so a compaction (passing `0`) committing after a flush never
    /// takes back the WAL that flush sealed.
    synchronized void commit(List<FileMeta> added, List<FileMeta> deleted, long sealedBelow) throws IOException {
        long newLogNumber = Math.max(logNumber, sealedBelow);
        StringBuilder line = new StringBuilder("log=").append(newLogNumber).append(" next=").append(nextFile);
        for (FileMeta file : added) {
            line.append(" add=").append(file.number()).append(':').append(file.minTs()).append(':').append(file.maxTs());
        }
        for (FileMeta file : deleted) {
            line.append(" delete=").append(file.number());
        }
        if (failed != null) {
            throw new IOException("manifest write failed earlier, reopen the store", failed);
        }
        ByteBuffer bytes = ByteBuffer.wrap(line.append('\n').toString().getBytes(StandardCharsets.UTF_8));
        try {
            while (bytes.hasRemaining()) {
                log.write(bytes);
            }
            log.force(false);
        } catch (IOException e) {
            // RocksDB's background error: the edit may be torn, which the next edit would glue
            // onto, or durable though `live` never saw it, so a retried flush would seal the same
            // rows twice. Only recover() can tell; until then, no more edits.
            failed = e;
            throw e;
        }
        // ponytail: rolls over to a fresh snapshot only at recover(); RocksDB also rolls past
        // max_manifest_file_size, worth it once edits pile up between restarts
        for (FileMeta file : deleted) {
            live.remove(file.number());
        }
        for (FileMeta file : added) {
            live.put(file.number(), file);
        }
        logNumber = newLogNumber;
    }

    /// `dir/000042.vortex` for a sealed file, `dir/000042.log` for a WAL segment.
    static Path path(Path dir, long number, String suffix) {
        return dir.resolve(String.format("%06d", number) + suffix);
    }

    /// The number in a WAL segment's, sealed file's or manifest's name; `-1` for other files.
    static long number(Path file) {
        Matcher m = NUMBERED.matcher(file.getFileName().toString());
        if (!m.matches()) {
            return -1;
        }
        return Long.parseLong(m.group(2));
    }

    /// Fsyncs `dir` itself: a new file's or a rename's directory entry is not durable before,
    /// even when the file's own bytes are, so power loss could drop a fsynced WAL segment or a
    /// sealed file the manifest lists.
    static void syncDirectory(Path dir) throws IOException {
        if (WINDOWS) {
            // Windows cannot open a directory as a channel and has no directory fsync; NTFS
            // journals the entry itself
            return;
        }
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static List<Path> list(Path dir) throws IOException {
        try (Stream<Path> listing = Files.list(dir)) {
            return listing.toList();
        }
    }

    @Override
    public synchronized void close() throws IOException {
        log.close();
    }

    /// The live sealed file's path in `dir`.
    Path path(FileMeta file) {
        return path(dir, file.number(), ".vortex");
    }
}

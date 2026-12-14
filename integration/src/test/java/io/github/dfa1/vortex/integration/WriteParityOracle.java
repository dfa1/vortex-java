package io.github.dfa1.vortex.integration;

import dev.vortex.api.Session;
import dev.vortex.api.VortexWriter;
import dev.vortex.arrow.ArrowAllocation;
import dev.vortex.jni.NativeLoader;
import io.github.dfa1.vortex.arrow.ArrowExport;
import io.github.dfa1.vortex.arrow.ArrowImport;
import io.github.dfa1.vortex.reader.ScanOptions;
import io.github.dfa1.vortex.reader.VortexReader;
import io.github.dfa1.vortex.writer.WriteOptions;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Schema;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// The write-side mirror of [ArrowOracle] (#840): the same Arrow batches go through vortex-jni's
/// writer and through vortex-java's (via [ArrowImport]), and the two files must agree. Equal
/// input on both sides is the point: a test that builds its data once as Java arrays and once as
/// Arrow vectors checks its two builders as much as the writers.
///
/// What it compares: the encoding tree of every flat (the compressor's choices, Rust parity), both
/// files' data as vortex-java reads them ([ArrowOracle#assertSameContent]), and vortex-jni's read of
/// vortex-java's file against vortex-java's ([ArrowOracle#assertSameRead]), which is what checks the
/// data independently of vortex-java's reader. File sizes are returned, not asserted: vortex-jni's footer lists
/// every encoding its session can write, vortex-java's only those the file uses, so equal trees
/// still differ by about 900 bytes.
///
/// Feed it Arrow layouts both sides start from the same array: a dictionary or run-end encoded
/// vector reaches vortex-jni's compressor still encoded, and vortex-java's expanded.
final class WriteParityOracle {

    private static final ThreadLocal<Session> SESSIONS = ThreadLocal.withInitial(Session::create);
    private static final BufferAllocator ALLOCATOR = ArrowAllocation.rootAllocator();

    static {
        NativeLoader.loadJni();
    }

    private WriteParityOracle() {
    }

    /// The two files and their sizes.
    ///
    /// @param jni      the file vortex-jni wrote
    /// @param java     the file vortex-java wrote
    /// @param jniSize  its size in bytes
    /// @param javaSize its size in bytes
    record WrittenFiles(Path jni, Path java, long jniSize, long javaSize) {
    }

    /// Writes `batches` with both writers into `dir`.
    ///
    /// @param dir     where the two files go
    /// @param batches the input, one write call per batch; the caller owns and closes them
    /// @param options vortex-java's write options (vortex-jni writes with its defaults)
    /// @return the two files
    /// @throws IOException if a write fails
    static WrittenFiles write(Path dir, List<VectorSchemaRoot> batches, WriteOptions options) throws IOException {
        Path jni = dir.resolve("jni.vortex");
        Path java = dir.resolve("java.vortex");
        writeWithJni(jni, batches);
        writeWithJava(java, batches, options);
        return new WrittenFiles(jni, java, Files.size(jni), Files.size(java));
    }

    /// Asserts the two files agree: the data, the encoding tree of every flat, then the footer's
    /// encoding list (#853).
    ///
    /// @param files the two files [#write] wrote
    /// @throws IOException if a read fails
    static void assertSameWrite(WrittenFiles files) throws IOException {
        assertSameData(files);
        assertThat(EncodingTrees.of(files.java())).as("encoding trees: vortex-java vs vortex-jni")
                .isEqualTo(EncodingTrees.of(files.jni()));
        try (VortexReader java = VortexReader.open(files.java()); VortexReader jni = VortexReader.open(files.jni())) {
            assertThat(java.footer().arraySpecs()).as("footer encoding list: vortex-java vs vortex-jni")
                .isEqualTo(jni.footer().arraySpecs());
        }
    }

    /// Asserts every segment of the two files has the same offset, length and alignment: the
    /// segments are laid out byte for byte as vortex-jni lays them out, the leading magic, each
    /// segment's alignment and its FlatBuffer included (#853).
    ///
    /// @param files the two files [#write] wrote
    /// @throws IOException if a read fails
    static void assertSameSegments(WrittenFiles files) throws IOException {
        try (VortexReader java = VortexReader.open(files.java()); VortexReader jni = VortexReader.open(files.jni())) {
            assertThat(java.footer().segmentSpecs()).as("segment specs: vortex-java vs vortex-jni")
                .isEqualTo(jni.footer().segmentSpecs());
        }
    }

    /// Asserts the two files hold the same data, and that vortex-jni reads vortex-java's file as
    /// vortex-java does; the encoding trees may differ. For input whose trees are known to diverge,
    /// so its data stays checked meanwhile.
    ///
    /// @param files the two files [#write] wrote
    /// @throws IOException if a read fails
    static void assertSameData(WrittenFiles files) throws IOException {
        // the data first: a wrong value matters more than a different encoding of the right one
        ArrowOracle.assertSameContent(files.jni(), files.java());
        ArrowOracle.assertSameRead(files.java(), ScanOptions.all());
    }

    /// Writes `batches` with both writers targeting `edition`: vortex-jni on a session with that edition
    /// enabled, vortex-java with [WriteOptions#withEdition(io.github.dfa1.vortex.core.model.Edition)].
    ///
    /// @param dir     where the two files go
    /// @param batches the input, one write call per batch; the caller owns and closes them
    /// @param edition the core edition both writers target
    /// @return the two files
    /// @throws IOException if a write fails
    static WrittenFiles write(Path dir, List<VectorSchemaRoot> batches, io.github.dfa1.vortex.core.model.Edition edition)
            throws IOException {
        Path jni = dir.resolve("jni.vortex");
        Path java = dir.resolve("java.vortex");
        Session session = Session.create();
        session.enableEdition(edition.id().toString());
        writeWithJni(jni, batches, session);
        writeWithJava(java, batches, WriteOptions.defaults().withEdition(edition));
        return new WrittenFiles(jni, java, Files.size(jni), Files.size(java));
    }

    /// Writes `batches` with vortex-jni's writer, its default options.
    ///
    /// @param path    the file to write
    /// @param batches the input, one `writeBatch` per batch; the caller owns and closes them
    /// @throws IOException if the write fails
    static void writeWithJni(Path path, List<VectorSchemaRoot> batches) throws IOException {
        writeWithJni(path, batches, SESSIONS.get());
    }

    private static void writeWithJni(Path path, List<VectorSchemaRoot> batches, Session session) throws IOException {
        Schema schema = batches.getFirst().getSchema();
        try (VortexWriter writer = VortexWriter.builder(session, path.toAbsolutePath().toUri().toString(),
                schema, ALLOCATOR).build()) {
            for (VectorSchemaRoot batch : batches) {
                writeBatch(writer, batch);
            }
        }
    }

    /// Writes with vortex-jni the rows of `javaFile`, as vortex-java reads them through the Arrow
    /// export, to `jniFile`: the same data from the other writer, for a test whose input is a file.
    ///
    /// @param javaFile the file to read
    /// @param jniFile  the file vortex-jni writes
    /// @throws IOException if the read or the write fails
    static void rewriteWithJni(Path javaFile, Path jniFile) throws IOException {
        try (VortexReader reader = VortexReader.open(javaFile);
             ArrowReader batches = ArrowExport.reader(reader, ScanOptions.all(), ALLOCATOR);
             VortexWriter writer = VortexWriter.builder(SESSIONS.get(), jniFile.toAbsolutePath().toUri().toString(),
                     batches.getVectorSchemaRoot().getSchema(), ALLOCATOR).build()) {
            while (batches.loadNextBatch()) {
                writeBatch(writer, batches.getVectorSchemaRoot());
            }
        }
    }

    private static void writeBatch(VortexWriter writer, VectorSchemaRoot batch) throws IOException {
        try (ArrowArray array = ArrowArray.allocateNew(ALLOCATOR);
             ArrowSchema arrowSchema = ArrowSchema.allocateNew(ALLOCATOR)) {
            Data.exportVectorSchemaRoot(ALLOCATOR, batch, null, array, arrowSchema);
            writer.writeBatch(array.memoryAddress(), arrowSchema.memoryAddress());
        }
    }

    /// Writes `batches` with vortex-java through [ArrowImport] under `options`.
    ///
    /// @param path    the file to write
    /// @param batches the input, one `write` per batch; the caller owns and closes them
    /// @param options the write options
    /// @throws IOException if the write fails
    static void writeWithJava(Path path, List<VectorSchemaRoot> batches, WriteOptions options)
            throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = io.github.dfa1.vortex.writer.VortexWriter.create(channel,
                     ArrowImport.dtype(batches.getFirst().getSchema()), options)) {
            for (VectorSchemaRoot batch : batches) {
                ArrowImport.write(writer, batch);
            }
        }
    }
}

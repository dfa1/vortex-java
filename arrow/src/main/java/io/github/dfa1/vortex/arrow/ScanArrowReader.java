package io.github.dfa1.vortex.arrow;

import io.github.dfa1.vortex.reader.Chunk;
import io.github.dfa1.vortex.reader.ScanIterator;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Schema;

import java.io.IOException;

/// An Arrow stream over a Vortex scan: each [#loadNextBatch()] exports the next chunk and moves its
/// vectors into the stream's root, and with a target schema its dictionaries into the stream's
/// dictionaries, replacing the batch before's.
final class ScanArrowReader extends ArrowReader {

    private final ScanIterator chunks;
    private final Schema schema;
    private final boolean targeted;

    ScanArrowReader(ScanIterator chunks, Schema schema, boolean targeted, BufferAllocator allocator) {
        super(allocator);
        this.chunks = chunks;
        this.schema = schema;
        this.targeted = targeted;
    }

    @Override
    public boolean loadNextBatch() throws IOException {
        prepareLoadNextBatch();
        if (!chunks.hasNext()) {
            return false;
        }
        VectorSchemaRoot root = getVectorSchemaRoot();
        try (Chunk chunk = chunks.next();
             DictionaryProvider.MapDictionaryProvider dictionaries = new DictionaryProvider.MapDictionaryProvider();
             VectorSchemaRoot batch = export(chunk, dictionaries)) {
            for (FieldVector vector : batch.getFieldVectors()) {
                vector.makeTransferPair(root.getVector(vector.getName())).transfer();
            }
            for (long id : dictionaries.getDictionaryIds()) {
                dictionaries.lookup(id).getVector().makeTransferPair(getDictionaryVectors().get(id).getVector())
                        .transfer();
            }
            root.setRowCount(batch.getRowCount());
        }
        return true;
    }

    private VectorSchemaRoot export(Chunk chunk, DictionaryProvider.MapDictionaryProvider dictionaries) {
        if (targeted) {
            return ArrowExport.export(chunk, schema, allocator, dictionaries);
        }
        return ArrowExport.export(chunk, allocator);
    }

    /// The scan reads a memory-mapped file, so there is no byte count to report.
    ///
    /// @return always `0`
    @Override
    public long bytesRead() {
        return 0;
    }

    @Override
    protected void closeReadSource() {
        chunks.close();
    }

    @Override
    protected Schema readSchema() {
        return schema;
    }
}

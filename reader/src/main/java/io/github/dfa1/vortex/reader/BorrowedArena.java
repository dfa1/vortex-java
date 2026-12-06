package io.github.dfa1.vortex.reader;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/// An arena the caller owns, lent to a reader or a scan: allocations go to it, but closing it here
/// does nothing, so code that closes the arena it was given ([VortexReader#close()],
/// [Chunk#close()], a cached flat's eviction) leaves the caller's memory alive until the caller
/// closes its own arena (#769).
///
/// @param owner the caller's arena
record BorrowedArena(Arena owner) implements Arena {

    @Override
    public MemorySegment allocate(long byteSize, long byteAlignment) {
        return owner.allocate(byteSize, byteAlignment);
    }

    @Override
    public MemorySegment.Scope scope() {
        return owner.scope();
    }

    @Override
    public void close() {
        // the caller closes its own arena
    }
}

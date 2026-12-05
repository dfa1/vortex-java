package io.github.dfa1.vortex.demo.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ManifestTest {

    @TempDir
    Path dir;

    @Test
    void failedCommitRefusesEveryLaterOne() throws Exception {
        // Given: a commit whose write fails (a closed channel stands in for ENOSPC); the edit may
        // be torn or durable, and a later edit would glue onto the tear or seal rows twice
        Manifest sut = Manifest.recover(dir);
        Manifest.FileMeta file = new Manifest.FileMeta(sut.newFileNumber(), 0, 9);
        sut.close();
        assertThatThrownBy(() -> sut.commit(List.of(file), List.of(), 0)).isInstanceOf(IOException.class);

        // When / Then
        assertThatThrownBy(() -> sut.commit(List.of(file), List.of(), 0))
                .isInstanceOf(IOException.class).hasMessageContaining("failed earlier");
        assertThat(sut.live()).isEmpty();
    }

    @Test
    void corruptEditIsAnIOException() throws Exception {
        // Given: a torn edit with another glued onto it, no longer the last line; it used to
        // escape as a NumberFormatException
        Files.writeString(dir.resolve("MANIFEST-000001"), "log=0 next=2 add=8:0:4log=6 next=9\nlog=7 next=10\n");
        Files.writeString(dir.resolve("CURRENT"), "MANIFEST-000001\n");

        // When / Then
        assertThatThrownBy(() -> Manifest.recover(dir))
                .isInstanceOf(IOException.class).hasMessageContaining("corrupt manifest edit");
    }
}

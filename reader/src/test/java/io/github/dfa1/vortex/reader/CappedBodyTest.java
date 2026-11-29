package io.github.dfa1.vortex.reader;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.Flow;

import static org.assertj.core.api.Assertions.assertThat;

/// A range response body is read no further than one byte past the range: a hostile server's
/// gigabyte answer to a 64 KiB request is cut there, the stream cancelled, and the caller's length
/// check fails it, where the body used to be buffered whole.
class CappedBodyTest {

    @Test
    void bodyPastTheRange_isCutOneBytePastItAndTheStreamCancelled() {
        // Given
        var sut = new VortexHttpReader.CappedBody(4);
        var subscription = new RecordingSubscription();
        sut.onSubscribe(subscription);

        // When — ten bytes in two buffers for a four-byte range
        sut.onNext(List.of(ByteBuffer.wrap(new byte[]{1, 2, 3}), ByteBuffer.wrap(new byte[]{4, 5, 6, 7})));
        sut.onNext(List.of(ByteBuffer.wrap(new byte[]{8, 9, 10})));
        byte[] result = sut.getBody().toCompletableFuture().join();

        // Then
        assertThat(result).containsExactly(1, 2, 3, 4, 5);
        assertThat(subscription.cancelled).isTrue();
    }

    @Test
    void bodyOfTheRange_isReadWhole() {
        // Given
        var sut = new VortexHttpReader.CappedBody(4);
        var subscription = new RecordingSubscription();
        sut.onSubscribe(subscription);

        // When
        sut.onNext(List.of(ByteBuffer.wrap(new byte[]{1, 2}), ByteBuffer.wrap(new byte[]{3, 4})));
        sut.onComplete();
        byte[] result = sut.getBody().toCompletableFuture().join();

        // Then
        assertThat(result).containsExactly(1, 2, 3, 4);
        assertThat(subscription.cancelled).isFalse();
    }

    private static final class RecordingSubscription implements Flow.Subscription {

        private boolean cancelled;

        RecordingSubscription() {
            this.cancelled = false;
        }

        @Override
        public void request(long n) {
            // the body is pushed by the test
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }
}

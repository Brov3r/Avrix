package com.avrix.logger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that {@link LineReadingOutputStream} has no maximum line length and keeps the grown buffer.
 * <p>
 * The checks characterize the current memory behavior: a long delimiter-free line allocates a larger backing array,
 * and the array is never shrunk after the line is emitted.
 */
@DisplayName("LineReadingOutputStream unbounded buffer verification")
class LineReadingOutputStreamBufferTest {

    private static final int INITIAL_CAPACITY = 256;
    private static final int LINE_BYTES = 10 * 1024 * 1024;
    private static final int CHUNK_BYTES = 64 * 1024;
    private static final int MAX_RETAINED_CAPACITY = 1024 * 1024;

    @Test
    @DisplayName("A long line does not retain the grown buffer after it is emitted")
    void longLineDoesNotRetainGrownBuffer() throws Exception {
        List<String> lines = new ArrayList<>();
        LineReadingOutputStream stream = new LineReadingOutputStream(lines::add, StandardCharsets.UTF_8);

        assertThat(capacity(stream)).isEqualTo(INITIAL_CAPACITY);

        byte[] chunk = new byte[CHUNK_BYTES];
        Arrays.fill(chunk, (byte) 'a');
        for (int written = 0; written < LINE_BYTES; written += CHUNK_BYTES) {
            stream.write(chunk, 0, Math.min(CHUNK_BYTES, LINE_BYTES - written));
        }

        int peakCapacity = capacity(stream);
        assertThat(count(stream)).isEqualTo(LINE_BYTES);
        assertThat(peakCapacity).isGreaterThanOrEqualTo(LINE_BYTES);
        assertThat(lines).isEmpty();

        stream.write('\n');

        assertThat(lines).singleElement().satisfies(line -> assertThat(line).hasSize(LINE_BYTES));
        assertThat(count(stream)).isZero();
        assertThat(capacity(stream))
                .as("buffer capacity retained after the line was emitted")
                .isLessThanOrEqualTo(MAX_RETAINED_CAPACITY);

        lines.clear();
        stream.write("tiny".getBytes(StandardCharsets.UTF_8));
        stream.write('\n');

        assertThat(lines).containsExactly("tiny");
        assertThat(capacity(stream)).isLessThanOrEqualTo(MAX_RETAINED_CAPACITY);
    }

    private static int capacity(LineReadingOutputStream stream) throws Exception {
        Field field = LineReadingOutputStream.class.getDeclaredField("buf");
        field.setAccessible(true);
        return ((byte[]) field.get(stream)).length;
    }

    private static int count(LineReadingOutputStream stream) throws Exception {
        Field field = LineReadingOutputStream.class.getDeclaredField("count");
        field.setAccessible(true);
        return field.getInt(stream);
    }
}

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
 * Verifies bounded accumulation and lossless chunk delivery before a long line reaches its delimiter.
 */
@DisplayName("LineReadingOutputStream bounded buffer verification")
class LineReadingOutputStreamBufferTest {

    private static final int INITIAL_CAPACITY = 256;
    private static final int LINE_BYTES = 10 * 1024 * 1024;
    private static final int CHUNK_BYTES = 64 * 1024;
    private static final int MAX_BUFFERED_CHARACTERS = 512 * 1024;
    private static final int MAX_BUFFERED_BYTES = 1024 * 1024;

    @Test
    @DisplayName("A long line is emitted losslessly in bounded chunks before its delimiter")
    void longLineIsEmittedInBoundedChunks() throws Exception {
        List<String> lines = new ArrayList<>();
        LineReadingOutputStream stream = new LineReadingOutputStream(lines::add, StandardCharsets.UTF_8, false);

        assertThat(capacity(stream)).isEqualTo(INITIAL_CAPACITY);

        byte[] chunk = new byte[CHUNK_BYTES];
        Arrays.fill(chunk, (byte) 'a');
        for (int written = 0; written < LINE_BYTES; written += CHUNK_BYTES) {
            stream.write(chunk, 0, Math.min(CHUNK_BYTES, LINE_BYTES - written));
            assertThat(count(stream)).isLessThan(MAX_BUFFERED_BYTES);
            assertThat(capacity(stream)).isLessThanOrEqualTo(MAX_BUFFERED_BYTES + 2);
        }

        assertThat(lines.size()).isGreaterThan(1);
        assertThat(lines).allSatisfy(line -> assertThat(line).isNotEmpty()
                .hasSizeLessThanOrEqualTo(MAX_BUFFERED_CHARACTERS));
        assertThat(String.join("", lines)).isEqualTo("a".repeat(LINE_BYTES));
        int chunks = lines.size();

        stream.write('\n');

        assertThat(lines).hasSize(chunks);
        assertThat(count(stream)).isZero();
        assertThat(capacity(stream)).isEqualTo(INITIAL_CAPACITY);

        lines.clear();
        stream.write("tiny".getBytes(StandardCharsets.UTF_8));
        stream.write('\n');
        stream.close();

        assertThat(lines).containsExactly("tiny");
        assertThat(capacity(stream)).isEqualTo(INITIAL_CAPACITY);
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

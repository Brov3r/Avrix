package com.avrix.logger;

import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies incremental decoding, encoded delimiters, and Unicode-safe long-line boundaries.
 */
class LineReadingOutputStreamDecodingTest {

    @Test
    void shouldDecodeSplitUtf16AndStatefulEncodedLines() {
        for (Charset charset : List.of(StandardCharsets.UTF_8, StandardCharsets.UTF_16LE,
                StandardCharsets.UTF_16BE, StandardCharsets.UTF_16, Charset.forName("ISO-2022-JP"))) {
            List<String> lines = new ArrayList<>();
            try (var stream = new LineReadingOutputStream(lines::add, charset, false)) {
                for (byte value : "日本語\r\n次\r最後\n".getBytes(charset)) {
                    stream.write(value & 0xff);
                    stream.flush();
                }
                assertThat(lines).as(charset.name()).containsExactly("日本語", "次", "最後");
            }
        }
    }

    @Test
    void shouldKeepSurrogatePairsTogetherAtChunkBoundary() {
        String text = "x".repeat(512 * 1024 - 1) + "🌍" + "Ж".repeat(17);
        List<String> lines = new ArrayList<>();
        try (var stream = new LineReadingOutputStream(lines::add, StandardCharsets.UTF_8, false)) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            for (int offset = 0; offset < bytes.length; offset += 7) {
                stream.write(bytes, offset, Math.min(7, bytes.length - offset));
            }
            stream.write('\n');
        }
        assertThat(lines.size()).isGreaterThan(1);
        assertThat(String.join("", lines)).isEqualTo(text);
        assertThat(lines).allSatisfy(line -> {
            assertThat(line).isNotEmpty();
            assertThat(Character.isLowSurrogate(line.charAt(0))).isFalse();
            assertThat(Character.isHighSurrogate(line.charAt(line.length() - 1))).isFalse();
        });
    }

    @Test
    void shouldNotFinalizeAnIncompleteCharacterOnFlush() {
        List<String> lines = new ArrayList<>();
        try (var stream = new LineReadingOutputStream(lines::add, StandardCharsets.UTF_8)) {
            byte[] bytes = "🌍".getBytes(StandardCharsets.UTF_8);
            stream.write(bytes, 0, 2);
            stream.flush();
            assertThat(lines).isEmpty();
            stream.write(bytes, 2, bytes.length - 2);
            stream.flush();
            stream.write('\n');
            assertThat(lines).containsExactly("🌍");
        }
    }
}

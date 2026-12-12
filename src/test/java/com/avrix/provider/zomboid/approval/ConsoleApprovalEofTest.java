package com.avrix.provider.zomboid.approval;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;

/**
 * Verifies proven EOF and final unterminated answers on finite injected inputs.
 */
@Timeout(8)
class ConsoleApprovalEofTest {
    @TempDir
    private Path directory;

    @Test
    void shouldFinishImmediatelyAtKnownEmptyEof() {
        var frontend = frontend(new ByteArrayInputStream(new byte[0]));

        assertTimeout(Duration.ofSeconds(2), () -> {
            assertThat(frontend.request(List.of(entry())).decisions()).isEmpty();
        });
    }

    @Test
    void shouldKeepFinalUnterminatedRememberAnswer() {
        var input = new ByteArrayInputStream("y\ny".getBytes(StandardCharsets.UTF_8));

        var response = assertTimeout(Duration.ofSeconds(2), () -> frontend(input).request(List.of(entry())));

        assertThat(response.persist()).isTrue();
        assertThat(response.decisions()).containsExactly(new ZomboidApprovalDecision("a".repeat(64), true));
    }

    @Test
    void shouldKeepUnterminatedAllowAndNotInventRememberInput() throws Exception {
        Path answers = Files.writeString(directory.resolve("answers.txt"), "yes", StandardCharsets.UTF_8);
        try (var input = new FileInputStream(answers.toFile())) {
            var frontend = new ZomboidConsoleApprovalFrontend(
                    input, StandardCharsets.UTF_8, new PrintWriter(new StringWriter()), 5);

            var response = assertTimeout(Duration.ofSeconds(2), () -> frontend.request(List.of(entry())));

            assertThat(response.persist()).isFalse();
            assertThat(response.decisions()).containsExactly(new ZomboidApprovalDecision("a".repeat(64), true));
            assertThat(input.getChannel().isOpen()).isTrue();
        }
    }

    private ZomboidConsoleApprovalFrontend frontend(ByteArrayInputStream input) {
        return new ZomboidConsoleApprovalFrontend(
                input, StandardCharsets.UTF_8, new PrintWriter(new StringWriter()), 5);
    }

    private ZomboidApprovalEntry entry() {
        return new ZomboidApprovalEntry("mod", "plugin", "Author", "Plugin", "mod", "Mod", "",
                directory.resolve("plugin.jar"), "a".repeat(64), 0L, 0L, "", List.of());
    }
}

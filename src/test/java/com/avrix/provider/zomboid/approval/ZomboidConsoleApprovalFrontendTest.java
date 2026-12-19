package com.avrix.provider.zomboid.approval;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the console approval frontend with scripted input.
 */
@DisplayName("Console approval frontend tests")
@Timeout(10)
class ZomboidConsoleApprovalFrontendTest {

    @Test
    @DisplayName("Should render sanitized display fields without control characters")
    void shouldRenderSanitizedDisplayFields() {
        StringWriter output = new StringWriter();
        ZomboidConsoleApprovalFrontend frontend = frontend("n\nn\n", output);
        ZomboidApprovalEntry entry = new ZomboidApprovalEntry(
                "test-mod",
                "test-plugin",
                "Auth\u001B\r\nor",
                "Dis\u0000play\nName\u202E",
                "mod",
                "Sou\u001Brce\nName",
                "",
                Path.of("plugin.jar"),
                "a".repeat(64),
                1024L,
                0L,
                "",
                List.of()
        );

        frontend.request(List.of(entry));

        String rendered = output.toString();
        assertThat(rendered).contains("Dis play Name", "Auth or", "Sou rce Name");
        assertThat(rendered).doesNotContain("\u0000", "\u001B", "\u202E");
    }

    @Test
    @DisplayName("Should allow, deny, and remember individual decisions")
    void shouldAllowDenyAndRemember() {
        StringWriter output = new StringWriter();
        ZomboidConsoleApprovalFrontend frontend = frontend("y\nn\ny\n", output);

        ZomboidApprovalResponse response = frontend.request(List.of(entry("a", "First"), entry("b", "Second")));

        assertThat(response.persist()).isTrue();
        assertThat(response.decisions()).containsExactly(
                new ZomboidApprovalDecision("a".repeat(64), true),
                new ZomboidApprovalDecision("b".repeat(64), false)
        );
        assertThat(output.toString()).contains("First", "Second", "allowed", "denied");
    }

    @Test
    @DisplayName("Should allow all remaining plugins")
    void shouldAllowAll() {
        StringWriter output = new StringWriter();
        ZomboidConsoleApprovalFrontend frontend = frontend("a\nn\n", output);

        ZomboidApprovalResponse response = frontend.request(List.of(entry("a", "First"), entry("b", "Second")));

        assertThat(response.persist()).isFalse();
        assertThat(response.decisions()).containsExactly(
                new ZomboidApprovalDecision("a".repeat(64), true),
                new ZomboidApprovalDecision("b".repeat(64), true)
        );
    }

    @Test
    @DisplayName("Should deny all remaining plugins")
    void shouldDenyAll() {
        StringWriter output = new StringWriter();
        ZomboidConsoleApprovalFrontend frontend = frontend("d\ny\n", output);

        ZomboidApprovalResponse response = frontend.request(List.of(entry("a", "First"), entry("b", "Second")));

        assertThat(response.persist()).isTrue();
        assertThat(response.decisions()).containsExactly(
                new ZomboidApprovalDecision("a".repeat(64), false),
                new ZomboidApprovalDecision("b".repeat(64), false)
        );
    }

    @Test
    @DisplayName("Should print a sanitized mod ID without control characters")
    void shouldPrintSanitizedModId() {
        StringWriter output = new StringWriter();
        ZomboidConsoleApprovalFrontend frontend = frontend("n\nn\n", output);
        ZomboidApprovalEntry entry = new ZomboidApprovalEntry(
                "mod\u0000\r\nID\u001B\u202E",
                "plugin",
                "Author",
                "Plugin",
                "mod",
                "Mod",
                "",
                Path.of("plugin.jar"),
                "a".repeat(64),
                0L,
                0L,
                "",
                List.of()
        );

        frontend.request(List.of(entry));

        String consoleText = output.toString().replace("\r\n", "\n");
        assertThat(consoleText).contains("Mod ID: mod ID");
        assertThat(consoleText).doesNotContain("\u0000", "\u001B", "\u202E", "\r");
        assertThat(entry.modId()).isEqualTo("mod\u0000\r\nID\u001B\u202E");
    }

    @Test
    @DisplayName("Should return an empty response when the user cancels")
    void shouldCancel() {
        StringWriter output = new StringWriter();
        ZomboidConsoleApprovalFrontend frontend = frontend("q\n", output);

        ZomboidApprovalResponse response = frontend.request(List.of(entry("a", "First")));

        assertThat(response.persist()).isFalse();
        assertThat(response.decisions()).isEmpty();
        assertThat(output.toString()).contains("cancelled");
    }

    @Test
    @DisplayName("Should return an empty response when input is closed")
    void shouldReturnEmptyOnEof() {
        StringWriter output = new StringWriter();
        ZomboidConsoleApprovalFrontend frontend = frontend("", output);

        ZomboidApprovalResponse response = frontend.request(List.of(entry("a", "First")));

        assertThat(response.persist()).isFalse();
        assertThat(response.decisions()).isEmpty();
        assertThat(output.toString()).contains("No approval input");
    }

    @Test
    @ResourceLock("System.in")
    @ResourceLock("System.out")
    @DisplayName("Should keep the prompt writer captured before System.out redirection")
    void shouldKeepPromptWriterCapturedBeforeRedirection() throws Exception {
        Assumptions.assumeTrue(
                System.console() == null,
                "The default constructor uses the real console when one is attached"
        );

        InputStream originalIn = System.in;
        PrintStream originalOut = System.out;
        ByteArrayOutputStream prompts = new ByteArrayOutputStream();
        try (var promptStream = new PrintStream(prompts, true, StandardCharsets.UTF_8);
                var redirectedStream = new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8)) {
            System.setIn(new ByteArrayInputStream("n\nn\n".getBytes(StandardCharsets.UTF_8)));
            System.setOut(promptStream);

            ZomboidConsoleApprovalFrontend frontend = new ZomboidConsoleApprovalFrontend();

            // Simulate Main redirecting System.out before plugins (and approval) are processed.
            System.setOut(redirectedStream);

            ZomboidApprovalResponse response = frontend.request(List.of(entry("a", "First")));

            assertThat(response.decisions())
                    .containsExactly(new ZomboidApprovalDecision("a".repeat(64), false));
        } finally {
            System.setIn(originalIn);
            System.setOut(originalOut);
        }

        String output = prompts.toString(StandardCharsets.UTF_8);
        assertThat(output).contains("Allow this plugin?");
        assertThat(output).contains("Remember these decisions");
    }

    private static ZomboidConsoleApprovalFrontend frontend(String input, StringWriter output) {
        return new ZomboidConsoleApprovalFrontend(
                new BufferedReader(new StringReader(input)),
                new PrintWriter(output, true),
                5
        );
    }

    private static ZomboidApprovalEntry entry(String hash, String name) {
        return new ZomboidApprovalEntry(
                "test-mod",
                "test-plugin-" + hash,
                "Test Author",
                name,
                "mod",
                "Test Mod",
                "",
                Path.of("plugin-" + hash + ".jar"),
                hash.repeat(64),
                1024L,
                0L,
                "",
                List.of()
        );
    }
}

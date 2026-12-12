package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalLanguages;
import com.avrix.provider.zomboid.approval.ApprovalMessages;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies every shipped inspection translation and compatibility with canonical English diagnostics.
 */
class ApprovalInspectionLocalizationTest {
    @Test
    void shouldShipAndFormatEveryInspectionMessageInEveryLanguage() throws Exception {
        var keys = List.of("detail.section.targets.pending", "detail.targets.unavailable",
                "inspection.mixin.missing", "inspection.mixin.oversized", "inspection.archive.unreadable",
                "inspection.failed", "inspection.mixin.unreadable", "inspection.reason.notMixin",
                "inspection.reason.noTargets", "inspection.reason.invalidClass");
        for (var language : ApprovalLanguages.available()) {
            String suffix = "en".equals(language.code()) ? "" : "_" + language.code();
            String resource = "/com/avrix/provider/zomboid/approval/translations/messages" + suffix + ".properties";
            var properties = new Properties();
            try (var input = getClass().getResourceAsStream(resource)) {
                assertThat(input).as(resource).isNotNull();
                properties.load(new InputStreamReader(input, StandardCharsets.UTF_8));
            }
            var messages = new ApprovalMessages(language);
            for (String key : keys) {
                assertThat(properties.getProperty(key)).as("%s / %s", language.code(), key).isNotBlank();
                assertThat(ApprovalInspectionText.get(messages, key, "example.Mixin", "reason"))
                        .doesNotContain("{0}", "{1}");
                if (key.startsWith("inspection.") && !key.startsWith("inspection.reason.")) {
                    assertThat(ApprovalInspectionText.get(messages, key, "mixin-sentinel", "reason-sentinel"))
                            .as("%s / %s must preserve diagnostic arguments", language.code(), key)
                            .contains("mixin-sentinel");
                }
                if ("inspection.mixin.unreadable".equals(key)) {
                    assertThat(ApprovalInspectionText.get(messages, key, "mixin-sentinel", "reason-sentinel"))
                            .as(language.code()).contains("reason-sentinel");
                }
            }
            assertThat(ApprovalInspectionText.note("Mixin class not found: example.{1}Mixin", messages))
                    .isEqualTo(ApprovalInspectionText.get(messages, "inspection.mixin.missing", "example.{1}Mixin"));
            assertThat(ApprovalInspectionText.note(
                    "Mixin class exceeds inspection byte limit: example.Mixin", messages))
                    .isEqualTo(ApprovalInspectionText.get(messages, "inspection.mixin.oversized", "example.Mixin"));
            assertThat(ApprovalInspectionText.note("Cannot read plugin archive: denied", messages))
                    .isEqualTo(ApprovalInspectionText.get(messages, "inspection.archive.unreadable", "denied"));
            assertThat(ApprovalInspectionText.note("Cannot inspect archive: custom error", messages))
                    .isEqualTo(ApprovalInspectionText.get(messages, "inspection.failed", "custom error"));
            for (var reason : List.of(
                    new Reason("Class is not annotated with @Mixin", "inspection.reason.notMixin"),
                    new Reason("Mixin declares no target classes", "inspection.reason.noTargets"),
                    new Reason("Class file could not be parsed", "inspection.reason.invalidClass"))) {
                assertThat(ApprovalInspectionText.note("Cannot read mixin class example.Mixin: " + reason.text(),
                        messages)).isEqualTo(ApprovalInspectionText.get(messages, "inspection.mixin.unreadable",
                                "example.Mixin", ApprovalInspectionText.get(messages, reason.key())));
            }
        }
    }

    @Test
    void shouldKeepUnknownInspectorDetailsAsSafeLiteralText() {
        var messages = new ApprovalMessages();

        assertThat(ApprovalInspectionText.note("Custom\u202E\nerror {0}", messages))
                .isEqualTo("Custom error {0}");
    }

    private record Reason(String text, String key) {
    }
}

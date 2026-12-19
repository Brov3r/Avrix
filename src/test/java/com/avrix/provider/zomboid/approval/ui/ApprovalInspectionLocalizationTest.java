package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalLanguages;
import com.avrix.provider.zomboid.approval.ApprovalMessage;
import com.avrix.provider.zomboid.approval.ApprovalMessages;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies every shipped inspection translation and compatibility with canonical English diagnostics.
 */
class ApprovalInspectionLocalizationTest {
    @Test
    void shouldShipAndFormatEveryInspectionMessageInEveryLanguage() throws Exception {
        var keys = List.of(ApprovalMessage.DETAIL_SECTION_TARGETS_PENDING, ApprovalMessage.DETAIL_TARGETS_UNAVAILABLE,
                ApprovalMessage.INSPECTION_MIXIN_MISSING, ApprovalMessage.INSPECTION_MIXIN_OVERSIZED,
                ApprovalMessage.INSPECTION_ARCHIVE_UNREADABLE, ApprovalMessage.INSPECTION_FAILED,
                ApprovalMessage.INSPECTION_MIXIN_UNREADABLE, ApprovalMessage.INSPECTION_REASON_NOT_MIXIN,
                ApprovalMessage.INSPECTION_REASON_NO_TARGETS, ApprovalMessage.INSPECTION_REASON_INVALID_CLASS);
        for (var language : ApprovalLanguages.available()) {
            String suffix = "en".equals(language.code()) ? "" : "_" + language.code();
            String resource = "/com/avrix/provider/zomboid/approval/translations/messages" + suffix + ".properties";
            var properties = new Properties();
            try (var input = getClass().getResourceAsStream(resource)) {
                assertThat(input).as(resource).isNotNull();
                properties.load(new InputStreamReader(input, StandardCharsets.UTF_8));
            }
            var messages = new ApprovalMessages(language);
            Object[] arguments = {"mixin-sentinel", "reason-sentinel"};
            for (ApprovalMessage message : keys) {
                String pattern = properties.getProperty(message.key());
                assertThat(pattern).as("%s / %s", language.code(), message).isNotBlank();
                assertThat(messages.format(message, arguments)).as("%s / %s", language.code(), message)
                        .isEqualTo(new MessageFormat(pattern, language.locale()).format(arguments))
                        .doesNotContain("{0}", "{1}");
            }
            assertThat(ApprovalFormatting.inspectionNote("Mixin class not found: example.{1}Mixin", messages))
                    .isEqualTo(messages.format(ApprovalMessage.INSPECTION_MIXIN_MISSING, "example.{1}Mixin"))
                    .contains("example.{1}Mixin");
            assertThat(ApprovalFormatting.inspectionNote(
                    "Mixin class exceeds inspection byte limit: example.Mixin", messages))
                    .isEqualTo(messages.format(ApprovalMessage.INSPECTION_MIXIN_OVERSIZED, "example.Mixin"))
                    .contains("example.Mixin");
            assertThat(ApprovalFormatting.inspectionNote("Cannot read plugin archive: denied", messages))
                    .isEqualTo(messages.format(ApprovalMessage.INSPECTION_ARCHIVE_UNREADABLE, "denied"))
                    .contains("denied");
            assertThat(ApprovalFormatting.inspectionNote("Cannot inspect archive: custom error", messages))
                    .isEqualTo(messages.format(ApprovalMessage.INSPECTION_FAILED, "custom error"))
                    .contains("custom error");
            for (var reason : List.of(
                    new Reason("Class is not annotated with @Mixin", ApprovalMessage.INSPECTION_REASON_NOT_MIXIN),
                    new Reason("Mixin declares no target classes", ApprovalMessage.INSPECTION_REASON_NO_TARGETS),
                    new Reason("Class file could not be parsed", ApprovalMessage.INSPECTION_REASON_INVALID_CLASS))) {
                String issue = "Cannot read mixin class example.Mixin: " + reason.text();
                assertThat(ApprovalFormatting.inspectionNote(issue, messages))
                        .isEqualTo(messages.format(ApprovalMessage.INSPECTION_MIXIN_UNREADABLE,
                                "example.Mixin", messages.get(reason.key())))
                        .contains("example.Mixin", messages.get(reason.key()));
            }
        }
    }

    @Test
    void shouldKeepUnknownInspectorDetailsAsSafeLiteralText() {
        var messages = new ApprovalMessages();

        assertThat(ApprovalFormatting.inspectionNote("Custom\u202E\nerror {0}", messages))
                .isEqualTo("Custom error {0}");
    }

    private record Reason(String text, ApprovalMessage key) {
    }
}

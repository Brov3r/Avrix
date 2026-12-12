package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalMessages;
import com.avrix.utils.DisplayText;

import java.text.MessageFormat;
import java.util.ResourceBundle;

/**
 * Localizes the inspector's existing English diagnostics without changing its public result contract.
 */
final class ApprovalInspectionText {
    private static final String BUNDLE_NAME = "com.avrix.provider.zomboid.approval.translations.messages";
    private static final ResourceBundle.Control CONTROL =
            ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES);

    private ApprovalInspectionText() {
        throw new UnsupportedOperationException("Inspection text utility cannot be instantiated");
    }

    static String get(ApprovalMessages messages, String key, Object... arguments) {
        var locale = messages.language().locale();
        var bundle = ResourceBundle.getBundle(BUNDLE_NAME, locale, CONTROL);
        return new MessageFormat(bundle.getString(key), locale).format(arguments);
    }

    static String note(String issue, ApprovalMessages messages) {
        String text = DisplayText.sanitizeSingleLine(issue);
        String missing = "Mixin class not found: ";
        String oversized = "Mixin class exceeds inspection byte limit: ";
        String archive = "Cannot read plugin archive: ";
        String inspection = "Cannot inspect archive: ";
        String mixin = "Cannot read mixin class ";
        if (text.startsWith(missing)) {
            return get(messages, "inspection.mixin.missing", text.substring(missing.length()));
        }
        if (text.startsWith(oversized)) {
            return get(messages, "inspection.mixin.oversized", text.substring(oversized.length()));
        }
        if (text.startsWith(archive)) {
            return get(messages, "inspection.archive.unreadable", reason(text.substring(archive.length()), messages));
        }
        if (text.startsWith(inspection)) {
            return get(messages, "inspection.failed", reason(text.substring(inspection.length()), messages));
        }
        if (text.startsWith(mixin)) {
            int separator = text.indexOf(": ", mixin.length());
            if (separator >= 0) {
                return get(messages, "inspection.mixin.unreadable", text.substring(mixin.length(), separator),
                        reason(text.substring(separator + 2), messages));
            }
        }
        // Third-party inspector diagnostics and OS error details are not translation keys.
        return text;
    }

    private static String reason(String text, ApprovalMessages messages) {
        return switch (text) {
            case "Class is not annotated with @Mixin" -> get(messages, "inspection.reason.notMixin");
            case "Mixin declares no target classes" -> get(messages, "inspection.reason.noTargets");
            case "Class file could not be parsed" -> get(messages, "inspection.reason.invalidClass");
            default -> text;
        };
    }
}

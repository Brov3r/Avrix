package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalMessage;
import com.avrix.provider.zomboid.approval.ApprovalMessages;

import javax.swing.JLabel;
import java.awt.FontMetrics;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Formats values and builds HTML text for the approval window.
 */
final class ApprovalFormatting {

    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private ApprovalFormatting() {
        throw new UnsupportedOperationException("ApprovalFormatting utility class cannot be instantiated");
    }

    /**
     * Formats a last-modified timestamp.
     *
     * @param epochMillis epoch milliseconds, or a non-positive value when unavailable
     * @param messages    localized messages
     * @return formatted date or a localized unknown marker
     */
    static String formatDate(long epochMillis, ApprovalMessages messages) {
        return epochMillis <= 0L
                ? messages.get(ApprovalMessage.DATE_UNKNOWN)
                : DATE_FORMAT.format(Instant.ofEpochMilli(epochMillis));
    }

    /**
     * Escapes text for embedding in HTML.
     *
     * @param value source value
     * @return escaped text
     */
    static String escapeHtml(String value) {
        return value == null ? "" : value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    /**
     * Wraps text into explicit HTML lines so {@link JLabel} renders multiple lines at the pixel width.
     *
     * @param value   source text
     * @param metrics font metrics used to measure wrapped lines
     * @param width   available width in pixels
     * @return HTML text with escaped lines joined by explicit line breaks
     */
    static String htmlText(String value, FontMetrics metrics, int width) {
        List<String> lines = wrapLines(value == null ? "" : value, metrics, width);
        StringBuilder html = new StringBuilder("<html>");
        for (int index = 0; index < lines.size(); index++) {
            if (index > 0) {
                html.append("<br>");
            }
            html.append(escapeHtml(lines.get(index)));
        }
        return html.append("</html>").toString();
    }

    /**
     * Wraps text to the available pixel width.
     *
     * @param text    source text
     * @param metrics font metrics
     * @param width   available width
     * @return wrapped lines
     */
    static List<String> wrapLines(String text, FontMetrics metrics, int width) {
        int maxWidth = Math.max(80, width - 8);
        List<String> result = new ArrayList<>();
        for (String paragraph : text.split("\\R", -1)) {
            if (paragraph.isEmpty()) {
                result.add("");
                continue;
            }

            StringBuilder current = new StringBuilder();
            int currentWidth = 0;
            for (String word : paragraph.split(" ")) {
                int wordWidth = metrics.stringWidth(word);
                int spaceWidth = current.length() == 0 ? 0 : metrics.charWidth(' ');
                if (currentWidth + spaceWidth + wordWidth <= maxWidth) {
                    if (current.length() > 0) {
                        current.append(' ');
                        currentWidth += spaceWidth;
                    }
                    current.append(word);
                    currentWidth += wordWidth;
                    continue;
                }

                if (current.length() > 0) {
                    result.add(current.toString());
                    current.setLength(0);
                    currentWidth = 0;
                }

                if (wordWidth <= maxWidth) {
                    current.append(word);
                    currentWidth = wordWidth;
                    continue;
                }

                int wordStart = 0;
                while (wordStart < word.length()) {
                    int wordEnd = wordStart;
                    int chunkWidth = 0;
                    while (wordEnd < word.length()) {
                        int codePoint = word.codePointAt(wordEnd);
                        int codePointWidth = metrics.charWidth(codePoint);
                        if (chunkWidth + codePointWidth > maxWidth && wordEnd > wordStart) {
                            break;
                        }
                        chunkWidth += codePointWidth;
                        wordEnd += Character.charCount(codePoint);
                    }
                    if (wordEnd == wordStart) {
                        int codePoint = word.codePointAt(wordStart);
                        wordEnd = wordStart + Character.charCount(codePoint);
                        chunkWidth = metrics.charWidth(codePoint);
                    }

                    if (wordEnd < word.length()) {
                        result.add(word.substring(wordStart, wordEnd));
                        wordStart = wordEnd;
                    } else {
                        current.append(word, wordStart, wordEnd);
                        currentWidth = chunkWidth;
                        wordStart = wordEnd;
                    }
                }
            }

            if (current.length() > 0) {
                result.add(current.toString());
            }
        }
        return result;
    }

    /**
     * Truncates text with an ellipsis when it exceeds the available width.
     *
     * @param text     source text
     * @param metrics  font metrics
     * @param maxWidth maximum width
     * @return truncated text
     */
    static String ellipsize(String text, FontMetrics metrics, int maxWidth) {
        if (metrics.stringWidth(text) <= maxWidth) {
            return text;
        }
        String suffix = "…";
        int suffixWidth = metrics.stringWidth(suffix);
        int width = 0;
        int end = 0;
        while (end < text.length()) {
            int codePoint = text.codePointAt(end);
            int codePointWidth = metrics.charWidth(codePoint);
            if (width + codePointWidth + suffixWidth > maxWidth) {
                break;
            }
            width += codePointWidth;
            end += Character.charCount(codePoint);
        }
        return text.substring(0, end) + suffix;
    }
}

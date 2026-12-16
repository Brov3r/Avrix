package com.avrix.provider.zomboid.approval.ui;

import org.junit.jupiter.api.Test;

import javax.swing.JLabel;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that long unbroken tokens are split without losing characters or exceeding the available width.
 */
class ApprovalFormattingLongTokenTest {
    private static final int WIDTH = 120;
    private static final int MAX_TEXT_WIDTH = WIDTH - 8;

    /**
     * Splits a long unbroken token and verifies every produced line fits the width.
     */
    @Test
    void shouldSplitLongTokenWithinWidth() {
        FontMetrics metrics = fontMetrics();
        String token = "A".repeat(2000);

        List<String> lines = ApprovalFormatting.wrapLines(token, metrics, WIDTH);

        assertThat(lines).hasSizeGreaterThan(1);
        assertThat(String.join("", lines)).isEqualTo(token);
        assertThat(lines).allSatisfy(line -> assertThat(metrics.stringWidth(line)).isLessThanOrEqualTo(MAX_TEXT_WIDTH));
    }

    /**
     * Truncates a long token and verifies the ellipsis result fits the width.
     */
    @Test
    void shouldEllipsizeLongTokenWithinWidth() {
        FontMetrics metrics = fontMetrics();
        String result = ApprovalFormatting.ellipsize("A".repeat(2000), metrics, WIDTH);

        assertThat(result).endsWith("…");
        assertThat(metrics.stringWidth(result)).isLessThanOrEqualTo(WIDTH);
    }

    /**
     * Verifies that wrapping a long unbroken token measures it linearly rather than rescanning the remainder.
     */
    @Test
    void shouldMeasureLongTokenLinearlyInWrapLines() {
        String token = "A".repeat(2000);
        CountingFontMetrics metrics = new CountingFontMetrics(new Font(Font.SANS_SERIF, Font.PLAIN, 12));

        List<String> lines = ApprovalFormatting.wrapLines(token, metrics, WIDTH);

        assertThat(String.join("", lines)).isEqualTo(token);
        assertThat(metrics.measuredCharacters)
                .as("characters scanned by wrapLines")
                .isLessThan(50L * token.length());
    }

    /**
     * Verifies that ellipsizing a long token measures it linearly rather than rescanning prefixes.
     */
    @Test
    void shouldMeasureLongTokenLinearlyInEllipsize() {
        String token = "A".repeat(2000);
        CountingFontMetrics metrics = new CountingFontMetrics(new Font(Font.SANS_SERIF, Font.PLAIN, 12));

        String result = ApprovalFormatting.ellipsize(token, metrics, WIDTH);

        assertThat(result).endsWith("…");
        assertThat(metrics.measuredCharacters)
                .as("characters scanned by ellipsize")
                .isLessThan(50L * token.length());
    }

    /**
     * Verifies that HTML header text wraps at the requested pixel width and keeps the full text.
     */
    @Test
    void shouldWrapHtmlHeaderTextAtRequestedWidth() {
        int width = 240;
        String text = "Проверьте новые или изменённые архивы. "
                + "Разверните строку, чтобы увидеть цели миксинов. "
                + "Проверьте новые или изменённые архивы.";
        JLabel label = new JLabel();
        label.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        FontMetrics metrics = label.getFontMetrics(label.getFont());
        String html = ApprovalFormatting.htmlText(text, metrics, width);
        label.setText(html);

        var size = label.getPreferredSize();

        assertThat(size.width).isLessThanOrEqualTo(width);
        assertThat(size.height).isGreaterThan(metrics.getHeight());
        assertThat(html).doesNotContain("width:").contains("строку");
        String inner = html.substring("<html>".length(), html.length() - "</html>".length());
        List<String> lines = List.of(inner.split("<br>"));
        assertThat(lines).hasSizeGreaterThan(1);
        assertThat(lines).allSatisfy(line ->
                assertThat(metrics.stringWidth(line)).isLessThanOrEqualTo(width - 8));
        assertThat(String.join(" ", lines)).isEqualTo(text);
    }

    private static FontMetrics fontMetrics() {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
            return graphics.getFontMetrics();
        } finally {
            graphics.dispose();
        }
    }

    private static final class CountingFontMetrics extends FontMetrics {

        private final Font font;
        private long measuredCharacters;

        private CountingFontMetrics(Font font) {
            super(font);
            this.font = font;
        }

        /**
         * Returns the font associated with these deterministic metrics.
         *
         * @return the font supplied at construction
         */
        @Override
        public Font getFont() {
            return font;
        }

        /**
         * Returns the fixture's interline spacing.
         *
         * @return zero pixels
         */
        @Override
        public int getLeading() {
            return 0;
        }

        /**
         * Returns the fixture's ascent.
         *
         * @return zero pixels
         */
        @Override
        public int getAscent() {
            return 0;
        }

        /**
         * Returns the fixture's descent.
         *
         * @return zero pixels
         */
        @Override
        public int getDescent() {
            return 0;
        }

        /**
         * Counts one measured code point and returns its fixed width.
         *
         * @param codePoint code point to measure
         * @return six pixels
         */
        @Override
        public int charWidth(int codePoint) {
            measuredCharacters++;
            return 6;
        }

        /**
         * Counts one measured character and returns its fixed width.
         *
         * @param character character to measure
         * @return six pixels
         */
        @Override
        public int charWidth(char character) {
            measuredCharacters++;
            return 6;
        }

        /**
         * Counts the string's UTF-16 code units and returns their fixed total width.
         *
         * @param text string to measure
         * @return six pixels per UTF-16 code unit
         * @throws NullPointerException if {@code text} is {@code null}
         */
        @Override
        public int stringWidth(String text) {
            measuredCharacters += text.length();
            return text.length() * 6;
        }

        /**
         * Counts the requested character range without reading or validating the array.
         *
         * @param data character array, unused by this fixture
         * @param offset range start, unused by this fixture
         * @param length number of characters to count
         * @return six pixels per requested character
         */
        @Override
        public int charsWidth(char[] data, int offset, int length) {
            measuredCharacters += length;
            return length * 6;
        }

        /**
         * Counts the requested byte range without reading or validating the array.
         *
         * @param data byte array, unused by this fixture
         * @param offset range start, unused by this fixture
         * @param length number of bytes to count
         * @return six pixels per requested byte
         */
        @Override
        public int bytesWidth(byte[] data, int offset, int length) {
            measuredCharacters += length;
            return length * 6;
        }

        /**
         * Returns a fresh width table for the first 256 character values.
         *
         * @return 256 entries of six pixels each
         */
        @Override
        public int[] getWidths() {
            int[] widths = new int[256];
            Arrays.fill(widths, 6);
            return widths;
        }
    }
}

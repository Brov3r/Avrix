package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalMessage;
import com.avrix.provider.zomboid.approval.ApprovalMessages;
import com.avrix.provider.zomboid.approval.MixinTargetInspector;
import com.avrix.provider.zomboid.approval.ZomboidApprovalEntry;
import com.avrix.utils.DisplayText;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.List;

/**
 * Lays out and paints the detail content for one approval entry.
 */
final class ApprovalDetailContent {
    private static final int ELEMENT_GAP = 7;
    private static final int HEADER_HEIGHT = 34;
    private static final int DIVIDER_HEIGHT = 9;
    private static final int SECTION_HEIGHT = 22;
    private static final int TEXT_LINE_HEIGHT = 15;
    private static final int CHIP_HEIGHT = 24;
    private static final int CHIP_GAP = 6;

    private final List<Element> elements;
    private final int height;

    /**
     * Builds the detail elements for one entry and available content width.
     *
     * @param entry        approval entry
     * @param inspection   mixin inspection result
     * @param messages     localized messages
     * @param loading      whether mixin inspection is still pending
     * @param contentWidth available content width in pixels
     * @param smallMetrics metrics of the small font
     * @param monoMetrics  metrics of the monospace font
     */
    ApprovalDetailContent(
            ZomboidApprovalEntry entry,
            MixinTargetInspector.Result inspection,
            ApprovalMessages messages,
            boolean loading,
            int contentWidth,
            FontMetrics smallMetrics,
            FontMetrics monoMetrics
    ) {
        List<Element> built = new ArrayList<>();
        built.add(new Header(entry, messages));
        built.add(new Divider());

        built.add(new Section(
                messages.get(ApprovalMessage.DETAIL_SECTION_METADATA),
                "info",
                ZomboidApprovalTheme.ACCENT
        ));
        built.add(new TextBlock(List.of(
                messages.format(
                        ApprovalMessage.DETAIL_MOD_ID,
                        DisplayText.blankToDash(entry.displayModId())
                ),
                messages.format(
                        ApprovalMessage.DETAIL_PLUGIN_ID,
                        DisplayText.blankToDash(entry.pluginId())
                ),
                messages.format(
                        ApprovalMessage.DETAIL_AUTHOR,
                        DisplayText.blankToDash(entry.modAuthor())
                ),
                messages.format(ApprovalMessage.DETAIL_SOURCE, source(entry, messages)),
                messages.format(ApprovalMessage.DETAIL_SIZE, DisplayText.formatSize(entry.size())),
                messages.format(
                        ApprovalMessage.DETAIL_MODIFIED,
                        ApprovalFormatting.formatDate(entry.modifiedEpochMillis(), messages)
                )
        ), ZomboidApprovalTheme.SMALL_FONT, ZomboidApprovalTheme.TEXT, 8));

        built.add(new Section(
                messages.get(ApprovalMessage.DETAIL_SECTION_ARCHIVE),
                "document",
                ZomboidApprovalTheme.ACCENT
        ));
        built.add(new TextBlock(
                ApprovalFormatting.wrapLines(entry.jarPath().toString(), smallMetrics, contentWidth),
                ZomboidApprovalTheme.SMALL_FONT,
                ZomboidApprovalTheme.TEXT,
                0
        ));

        built.add(new Section(
                messages.get(ApprovalMessage.DETAIL_SECTION_INTEGRITY),
                "tag",
                ZomboidApprovalTheme.ACCENT
        ));
        built.add(new TextBlock(
                ApprovalFormatting.wrapLines(entry.sha256(), monoMetrics, contentWidth),
                ZomboidApprovalTheme.MONO_FONT,
                ZomboidApprovalTheme.TEXT,
                0
        ));
        if (!entry.previousSha256().isBlank()) {
            built.add(new Section(
                    messages.get(ApprovalMessage.DETAIL_SECTION_PREVIOUS),
                    "time",
                    ZomboidApprovalTheme.WARN
            ));
            built.add(new TextBlock(
                    ApprovalFormatting.wrapLines(entry.previousSha256(), monoMetrics, contentWidth),
                    ZomboidApprovalTheme.MONO_FONT,
                    ZomboidApprovalTheme.WARN,
                    0
            ));
        }

        built.add(new Section(
                messages.format(
                        ApprovalMessage.DETAIL_SECTION_MIXINS,
                        inspection.mixinClasses().size()
                ),
                "grid-add",
                ZomboidApprovalTheme.ACCENT
        ));
        if (inspection.mixinClasses().isEmpty()) {
            built.add(new TextBlock(
                    List.of(messages.get(ApprovalMessage.DETAIL_MIXINS_EMPTY)),
                    ZomboidApprovalTheme.SMALL_FONT,
                    ZomboidApprovalTheme.MUTED,
                    0
            ));
        } else {
            built.add(new Chips(
                    inspection.mixinClasses(),
                    ZomboidApprovalTheme.BADGE_NEW_BG,
                    ZomboidApprovalTheme.ACCENT,
                    contentWidth,
                    smallMetrics
            ));
        }

        boolean targetsUnknown = loading
                || inspection.targetClasses().isEmpty() && !inspection.issues().isEmpty();
        String targetHeading = targetsUnknown
                ? ApprovalInspectionText.get(messages, "detail.section.targets.pending")
                : messages.format(ApprovalMessage.DETAIL_SECTION_TARGETS, inspection.targetClasses().size());
        built.add(new Section(targetHeading, "target", ZomboidApprovalTheme.SECONDARY));
        if (loading) {
            built.add(new TextBlock(
                    List.of(messages.get(ApprovalMessage.DETAIL_INSPECTION_LOADING)),
                    ZomboidApprovalTheme.SMALL_FONT,
                    ZomboidApprovalTheme.MUTED,
                    0
            ));
        } else if (inspection.targetClasses().isEmpty()) {
            built.add(new TextBlock(
                    List.of(inspection.issues().isEmpty()
                            ? messages.get(ApprovalMessage.DETAIL_TARGETS_EMPTY)
                            : ApprovalInspectionText.get(messages, "detail.targets.unavailable")),
                    ZomboidApprovalTheme.SMALL_FONT,
                    ZomboidApprovalTheme.MUTED,
                    0
            ));
        } else {
            built.add(new Chips(
                    inspection.targetClasses(),
                    ZomboidApprovalTheme.BADGE_CHANGED_BG,
                    ZomboidApprovalTheme.SECONDARY,
                    contentWidth,
                    smallMetrics
            ));
        }

        if (!inspection.issues().isEmpty()) {
            built.add(new Section(
                    messages.get(ApprovalMessage.DETAIL_SECTION_NOTES),
                    "exclamation",
                    ZomboidApprovalTheme.DENY
            ));
            built.add(new TextBlock(
                    ApprovalFormatting.wrapLines(
                            String.join(" • ", inspection.issues().stream()
                                    .map(issue -> ApprovalInspectionText.note(issue, messages)).toList()),
                            smallMetrics,
                            contentWidth
                    ),
                    ZomboidApprovalTheme.SMALL_FONT,
                    ZomboidApprovalTheme.DENY,
                    0
            ));
        }
        this.elements = List.copyOf(built);
        this.height = computeHeight(this.elements);
    }

    /**
     * Returns the height of all elements including the gap after each element.
     *
     * @return content height in pixels
     */
    int height() {
        return height;
    }

    /**
     * Paints all elements from top to bottom.
     *
     * @param graphics target graphics
     * @param x        left edge
     * @param y        top edge
     * @param width    available width
     */
    void paint(Graphics2D graphics, int x, int y, int width) {
        int rowY = y;
        for (Element element : elements) {
            element.paint(graphics, x, rowY, width);
            rowY += element.height() + ELEMENT_GAP;
        }
    }

    /**
     * Returns the ordered text lines and section titles shown by this content.
     *
     * @return rendered text snapshot
     */
    List<String> textContents() {
        List<String> result = new ArrayList<>();
        for (Element element : elements) {
            element.collectText(result);
        }
        return result;
    }

    private static int computeHeight(List<Element> elements) {
        int total = 0;
        for (Element element : elements) {
            total += element.height() + ELEMENT_GAP;
        }
        return total;
    }

    private static String source(ZomboidApprovalEntry entry, ApprovalMessages messages) {
        if (!entry.workshopId().isBlank()) {
            return messages.format(ApprovalMessage.SOURCE_WORKSHOP, entry.workshopId());
        }
        if (!entry.sourceName().isBlank()) {
            return entry.sourceName();
        }
        return entry.sourceType().isBlank()
                ? messages.get(ApprovalMessage.SOURCE_LOCAL)
                : entry.sourceType();
    }

    /**
     * One painted detail element.
     */
    private abstract static class Element {
        abstract int height();

        abstract void paint(Graphics2D graphics, int x, int y, int width);

        void collectText(List<String> texts) {
            // Non-text elements contribute nothing to the snapshot.
        }
    }

    /**
     * Header with the plugin title and status badge.
     */
    private static final class Header extends Element {
        private final String title;
        private final ApprovalMessages messages;
        private final boolean changed;

        Header(ZomboidApprovalEntry entry, ApprovalMessages messages) {
            this.title = entry.displayName().isBlank() ? entry.pluginId() : entry.displayName();
            this.messages = messages;
            this.changed = !entry.previousSha256().isBlank();
        }

        @Override
        int height() {
            return HEADER_HEIGHT;
        }

        @Override
        void paint(Graphics2D graphics, int x, int y, int width) {
            String state = messages.get(changed
                    ? ApprovalMessage.STATE_CHANGED
                    : ApprovalMessage.STATE_NEW);
            Font titleFont = ZomboidApprovalTheme.BOLD_FONT.deriveFont(14.0f);
            FontMetrics badgeMetrics = graphics.getFontMetrics(ZomboidApprovalTheme.BADGE_FONT);
            int pillWidth = badgeMetrics.stringWidth(state) + 18;
            int pillHeight = 18;
            int pillX = x + width - pillWidth;

            graphics.setFont(titleFont);
            graphics.setColor(ZomboidApprovalTheme.TEXT);
            FontMetrics titleMetrics = graphics.getFontMetrics();
            graphics.drawString(
                    ApprovalFormatting.ellipsize(title, titleMetrics, Math.max(80, width - pillWidth - 12)),
                    x,
                    y + 18
            );

            graphics.setColor(changed
                    ? ZomboidApprovalTheme.BADGE_CHANGED_BG
                    : ZomboidApprovalTheme.BADGE_NEW_BG);
            graphics.fillRoundRect(pillX, y + 2, pillWidth, pillHeight, pillHeight, pillHeight);
            graphics.setFont(ZomboidApprovalTheme.BADGE_FONT);
            graphics.setColor(changed
                    ? ZomboidApprovalTheme.BADGE_CHANGED_FG
                    : ZomboidApprovalTheme.BADGE_NEW_FG);
            FontMetrics stateMetrics = graphics.getFontMetrics();
            graphics.drawString(
                    state,
                    pillX + 9,
                    y + 2 + (pillHeight - stateMetrics.getHeight()) / 2 + stateMetrics.getAscent()
            );
        }
    }

    /**
     * Divider line below the header.
     */
    private static final class Divider extends Element {
        @Override
        int height() {
            return DIVIDER_HEIGHT;
        }

        @Override
        void paint(Graphics2D graphics, int x, int y, int width) {
            graphics.setColor(ZomboidApprovalTheme.BORDER);
            graphics.drawLine(x, y + 4, x + width, y + 4);
        }
    }

    /**
     * Section header with a glyph, title, and separator line.
     */
    private static final class Section extends Element {
        private final String title;
        private final String icon;
        private final Color color;

        Section(String title, String icon, Color color) {
            this.title = title;
            this.icon = icon;
            this.color = color;
        }

        @Override
        int height() {
            return SECTION_HEIGHT;
        }

        @Override
        void paint(Graphics2D graphics, int x, int y, int width) {
            ZomboidApprovalIcons.paint(graphics, icon, x, y + 2, 18, color);
            graphics.setFont(ZomboidApprovalTheme.LABEL_FONT);
            graphics.setColor(ZomboidApprovalTheme.MUTED);
            FontMetrics metrics = graphics.getFontMetrics();
            graphics.drawString(title, x + 22, y + 3 + metrics.getAscent());

            int lineStart = x + 22 + metrics.stringWidth(title) + 8;
            if (lineStart < x + width) {
                graphics.setColor(ZomboidApprovalTheme.BORDER);
                graphics.drawLine(lineStart, y + 10, x + width, y + 10);
            }
        }

        @Override
        void collectText(List<String> texts) {
            texts.add(title);
        }
    }

    /**
     * Text block with one or more lines.
     */
    private static final class TextBlock extends Element {
        private final List<String> lines;
        private final Font font;
        private final Color color;
        private final int indent;
        private final int height;

        TextBlock(List<String> lines, Font font, Color color, int indent) {
            this.lines = List.copyOf(lines);
            this.font = font;
            this.color = color;
            this.indent = indent;
            this.height = Math.max(1, lines.size()) * TEXT_LINE_HEIGHT + 2;
        }

        @Override
        int height() {
            return height;
        }

        @Override
        void paint(Graphics2D graphics, int x, int y, int width) {
            graphics.setFont(font);
            graphics.setColor(color);
            FontMetrics metrics = graphics.getFontMetrics();
            int lineY = y;
            for (String line : lines) {
                graphics.drawString(line, x + indent, lineY + metrics.getAscent());
                lineY += TEXT_LINE_HEIGHT;
            }
        }

        @Override
        void collectText(List<String> texts) {
            texts.addAll(lines);
        }
    }

    /**
     * Wrapped chip block.
     */
    private static final class Chips extends Element {
        private final List<List<Chip>> rows;
        private final Color background;
        private final Color foreground;
        private final int height;

        Chips(List<String> values, Color background, Color foreground, int width, FontMetrics metrics) {
            this.background = background;
            this.foreground = foreground;
            this.rows = layoutRows(values, width, metrics);
            this.height = rows.size() * CHIP_HEIGHT + Math.max(0, rows.size() - 1) * CHIP_GAP;
        }

        @Override
        int height() {
            return height;
        }

        @Override
        void paint(Graphics2D graphics, int x, int y, int width) {
            graphics.setFont(ZomboidApprovalTheme.SMALL_FONT);
            FontMetrics metrics = graphics.getFontMetrics();
            int rowY = y;
            for (List<Chip> row : rows) {
                int chipX = x;
                for (Chip chip : row) {
                    graphics.setColor(background);
                    graphics.fillRoundRect(chipX, rowY, chip.width(), CHIP_HEIGHT, 12, 12);
                    graphics.setColor(foreground);
                    int baseline = rowY + (CHIP_HEIGHT - metrics.getHeight()) / 2 + metrics.getAscent();
                    graphics.drawString(chip.text(), chipX + 16, baseline);
                    chipX += chip.width() + CHIP_GAP;
                }
                rowY += CHIP_HEIGHT + CHIP_GAP;
            }
        }

        private static List<List<Chip>> layoutRows(List<String> values, int width, FontMetrics metrics) {
            List<List<Chip>> result = new ArrayList<>();
            List<Chip> current = new ArrayList<>();
            int used = 0;

            for (String value : values) {
                String text = ApprovalFormatting.ellipsize(value, metrics, Math.max(40, width - 32));
                int chipWidth = Math.min(width, metrics.stringWidth(text) + 32);
                if (!current.isEmpty() && used + chipWidth > width) {
                    result.add(List.copyOf(current));
                    current = new ArrayList<>();
                    used = 0;
                }
                current.add(new Chip(text, chipWidth));
                used += chipWidth + CHIP_GAP;
            }
            if (!current.isEmpty()) {
                result.add(List.copyOf(current));
            }
            return result;
        }
    }

    /**
     * One chip rendered in a chip block.
     *
     * @param text  chip text
     * @param width chip width in pixels
     */
    private record Chip(String text, int width) {
    }
}

package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalMessage;
import com.avrix.provider.zomboid.approval.ApprovalMessages;

import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JTable;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableCellRenderer;
import java.awt.Color;
import java.awt.Component;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;

/**
 * Table cell renderers for plain text, mod names, and status badges.
 */
final class ApprovalCellRenderer extends DefaultTableCellRenderer {

    /**
     * Creates a plain-text renderer that never interprets metadata as HTML.
     */
    ApprovalCellRenderer() {
        putClientProperty("html.disable", Boolean.TRUE);
        setOpaque(true);
        setBorder(BorderFactory.createEmptyBorder(0, 10, 0, 10));
    }

    /**
     * Creates a renderer for the merged mod name column.
     *
     * @return mod name renderer
     */
    static TableCellRenderer modNameRenderer() {
        return new ModNameRenderer();
    }

    /**
     * Creates a renderer for the status badge column.
     *
     * @param messages localized messages
     * @return status badge renderer
     */
    static TableCellRenderer statusBadgeRenderer(ApprovalMessages messages) {
        return new StatusBadgeRenderer(messages);
    }

    /**
     * Returns the alternating row background or the selection color.
     *
     * @param row      display row index
     * @param selected whether the row is selected
     * @return row background color
     */
    private static Color rowBackground(int row, boolean selected) {
        if (selected) {
            return ZomboidApprovalTheme.SELECTION;
        }
        return row % 2 == 0 ? ZomboidApprovalTheme.SURFACE : ZomboidApprovalTheme.SURFACE_ALT;
    }

    /**
     * Configures the renderer for one table cell.
     *
     * @param table      table being rendered
     * @param value      cell value
     * @param isSelected whether the cell is selected
     * @param hasFocus   whether the cell has focus
     * @param row        row index
     * @param column     column index
     * @return configured renderer component
     */
    @Override
    public Component getTableCellRendererComponent(
            JTable table,
            Object value,
            boolean isSelected,
            boolean hasFocus,
            int row,
            int column
    ) {
        super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
        setOpaque(true);
        setBorder(BorderFactory.createEmptyBorder(0, 10, 0, 10));
        setFont(ZomboidApprovalTheme.BASE_FONT);
        setBackground(rowBackground(row, isSelected));
        setForeground(isSelected ? ZomboidApprovalTheme.TEXT : foregroundFor(column, value));
        return this;
    }

    private Color foregroundFor(int column, Object value) {
        if (column == ApprovalTableModel.STATE) {
            return "CHANGED".equals(value) ? ZomboidApprovalTheme.ACCENT : ZomboidApprovalTheme.MUTED;
        }
        if (column == ApprovalTableModel.MOD) {
            return ZomboidApprovalTheme.TEXT;
        }
        return ZomboidApprovalTheme.MUTED;
    }

    /**
     * Renderer for the merged mod name column: expand chevron plus plugin name, or a detail block for detail rows.
     */
    private static final class ModNameRenderer extends JComponent implements TableCellRenderer {
        /**
         * Rendered mod name.
         */
        private String text = "";

        /**
         * Whether the row is expanded.
         */
        private boolean expanded;

        /**
         * Whether the row is selected.
         */
        private boolean selected;

        /**
         * Current display row index.
         */
        private int row;

        /**
         * Configures the mod name renderer for one cell.
         *
         * @param table      table being rendered
         * @param value      cell value
         * @param isSelected whether the cell is selected
         * @param hasFocus   whether the cell has focus
         * @param row        row index
         * @param column     column index
         * @return configured renderer component
         */
        @Override
        public Component getTableCellRendererComponent(
                JTable table,
                Object value,
                boolean isSelected,
                boolean hasFocus,
                int row,
                int column
        ) {
            if (!(value instanceof String)) {
                ApprovalTableModel model = (ApprovalTableModel) table.getModel();
                return ((ApprovalTable) table).detailPanel(model.entryIndex(row));
            }

            this.text = value.toString();
            this.selected = isSelected;
            this.row = row;
            ApprovalTableModel model = (ApprovalTableModel) table.getModel();
            this.expanded = !model.isDetailRow(row) && model.isExpanded(model.entryIndex(row));
            return this;
        }

        /**
         * Paints the expand chevron and mod name.
         *
         * @param graphics target graphics
         */
        @Override
        protected void paintComponent(Graphics graphics) {
            Graphics2D g2 = (Graphics2D) graphics.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(rowBackground(row, selected));
            g2.fillRect(0, 0, getWidth(), getHeight());

            int size = 20;
            int x = 8;
            int y = (getHeight() - size) / 2;
            g2.setColor(ZomboidApprovalTheme.HEADER);
            g2.fillRoundRect(x, y, size, size, 7, 7);
            g2.setColor(ZomboidApprovalTheme.BORDER);
            g2.drawRoundRect(x, y, size, size, 7, 7);
            int centerX = x + size / 2;
            int centerY = y + size / 2;
            ZomboidApprovalIcons.paint(
                    g2,
                    expanded ? "arrow-down" : "arrow-right",
                    centerX - 7,
                    centerY - 7,
                    14,
                    ZomboidApprovalTheme.TEXT
            );

            g2.setColor(ZomboidApprovalTheme.TEXT);
            g2.setFont(ZomboidApprovalTheme.BOLD_FONT);
            FontMetrics metrics = g2.getFontMetrics();
            int baseline = (getHeight() - metrics.getHeight()) / 2 + metrics.getAscent();
            g2.drawString(text, x + size + 10, baseline);
            g2.dispose();
        }
    }

    /**
     * Rounded status pill renderer for the State column.
     */
    private static final class StatusBadgeRenderer extends JLabel implements TableCellRenderer {
        /**
         * Localized messages.
         */
        private final ApprovalMessages messages;

        /**
         * Current badge background.
         */
        private Color badgeBackground;

        /**
         * Current badge foreground.
         */
        private Color badgeForeground;

        /**
         * Creates a status badge renderer.
         *
         * @param messages localized messages
         */
        private StatusBadgeRenderer(ApprovalMessages messages) {
            this.messages = messages;
            putClientProperty("html.disable", Boolean.TRUE);
            setOpaque(true);
            setFont(ZomboidApprovalTheme.BADGE_FONT);
            setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
        }

        /**
         * Configures the status badge renderer for one cell.
         *
         * @param table      table being rendered
         * @param value      cell value
         * @param isSelected whether the cell is selected
         * @param hasFocus   whether the cell has focus
         * @param row        row index
         * @param column     column index
         * @return configured renderer component
         */
        @Override
        public Component getTableCellRendererComponent(
                JTable table,
                Object value,
                boolean isSelected,
                boolean hasFocus,
                int row,
                int column
        ) {
            String state = value == null ? "" : value.toString();
            boolean changed = "CHANGED".equals(state);
            boolean created = "NEW".equals(state);
            if (changed || created) {
                setText(messages.get(changed
                        ? ApprovalMessage.STATE_CHANGED
                        : ApprovalMessage.STATE_NEW));
            } else {
                setText(state);
            }
            if (changed) {
                badgeBackground = ZomboidApprovalTheme.BADGE_CHANGED_BG;
                badgeForeground = ZomboidApprovalTheme.BADGE_CHANGED_FG;
            } else if (created) {
                badgeBackground = ZomboidApprovalTheme.BADGE_NEW_BG;
                badgeForeground = ZomboidApprovalTheme.BADGE_NEW_FG;
            } else {
                badgeBackground = ZomboidApprovalTheme.SURFACE_ALT;
                badgeForeground = ZomboidApprovalTheme.MUTED;
            }
            setBackground(rowBackground(row, isSelected));
            return this;
        }

        /**
         * Paints the rounded status badge.
         *
         * @param graphics target graphics
         */
        @Override
        protected void paintComponent(Graphics graphics) {
            Graphics2D g2 = (Graphics2D) graphics.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(getBackground());
            g2.fillRect(0, 0, getWidth(), getHeight());

            String text = getText();
            if (text.isEmpty()) {
                g2.dispose();
                return;
            }

            g2.setFont(getFont());
            FontMetrics metrics = g2.getFontMetrics();
            int badgeWidth = metrics.stringWidth(text) + 28;
            int badgeHeight = 20;
            int x = Math.max(8, (getWidth() - badgeWidth) / 2);
            int y = (getHeight() - badgeHeight) / 2;

            g2.setColor(badgeBackground);
            g2.fillRoundRect(x, y, badgeWidth, badgeHeight, badgeHeight, badgeHeight);
            int dotSize = 6;
            int dotX = x + 8;
            int dotY = y + (badgeHeight - dotSize) / 2;
            ZomboidApprovalIcons.paint(g2, "circle", dotX - 2, dotY - 2, dotSize + 4, badgeForeground);
            g2.setColor(badgeForeground);
            int baseline = y + (badgeHeight - metrics.getHeight()) / 2 + metrics.getAscent();
            g2.drawString(text, x + 19, baseline);
            g2.dispose();
        }
    }
}

package com.avrix.provider.zomboid.approval.ui;

import com.avrix.provider.zomboid.approval.ApprovalMessages;
import com.avrix.provider.zomboid.approval.MixinTargetInspector;
import com.avrix.provider.zomboid.approval.ZomboidApprovalEntry;

import javax.swing.JComponent;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.util.List;

/**
 * Rich detail block shown below an expanded row.
 */
final class ApprovalDetailPanel extends JComponent {

    private static final int PADDING_X = 16;
    private static final int PADDING_Y = 12;

    /**
     * Entry rendered by this panel.
     */
    private final ZomboidApprovalEntry entry;

    /**
     * Mixin inspection result for the entry.
     */
    private final MixinTargetInspector.Result inspection;

    /**
     * Localized messages.
     */
    private final ApprovalMessages messages;

    /**
     * Whether mixin inspection is still pending.
     */
    private final boolean loading;

    /**
     * Laid-out detail content.
     */
    private ApprovalDetailContent content;

    /**
     * Width used for the current layout, or {@code -1} when layout is stale.
     */
    private int laidOutWidth = -1;

    /**
     * Creates a detail block for one entry.
     *
     * @param entry      approval entry
     * @param inspection mixin inspection result
     * @param messages   localized messages
     * @param loading    whether mixin inspection is still pending
     */
    ApprovalDetailPanel(
            ZomboidApprovalEntry entry,
            MixinTargetInspector.Result inspection,
            ApprovalMessages messages,
            boolean loading
    ) {
        this.entry = entry;
        this.inspection = inspection;
        this.messages = messages;
        this.loading = loading;
        setOpaque(true);
        setBackground(ZomboidApprovalTheme.DETAIL_BG);
        setFont(ZomboidApprovalTheme.SMALL_FONT);
    }

    /**
     * Returns the preferred height for the given width.
     *
     * @param width available width
     * @return preferred height in pixels
     */
    int preferredHeight(int width) {
        ensureLayout(width);
        return Math.max(PADDING_Y * 2 + content.height(), 48);
    }

    /**
     * Returns the ordered text lines and section titles shown for the current layout.
     *
     * @return rendered text snapshot
     */
    List<String> textContents() {
        return content == null ? List.of() : content.textContents();
    }

    /**
     * Paints the expanded detail block.
     *
     * @param graphics target graphics
     */
    @Override
    protected void paintComponent(Graphics graphics) {
        Graphics2D g2 = (Graphics2D) graphics.create();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setColor(ZomboidApprovalTheme.DETAIL_BG);
            g2.fillRect(0, 0, getWidth(), getHeight());
            g2.setColor(ZomboidApprovalTheme.BORDER);
            g2.fillRect(0, 0, getWidth(), 1);
            g2.setColor(entry.previousSha256().isBlank()
                    ? ZomboidApprovalTheme.BADGE_NEW_FG
                    : ZomboidApprovalTheme.BADGE_CHANGED_FG);
            g2.fillRect(0, 0, 3, getHeight());

            ensureLayout(Math.max(160, getWidth()));
            content.paint(g2, PADDING_X, PADDING_Y, getWidth() - PADDING_X * 2);
        } finally {
            g2.dispose();
        }
    }

    private void ensureLayout(int width) {
        int normalized = Math.max(160, width);
        if (normalized == laidOutWidth) {
            return;
        }
        content = new ApprovalDetailContent(
                entry,
                inspection,
                messages,
                loading,
                Math.max(120, normalized - PADDING_X * 2),
                getFontMetrics(ZomboidApprovalTheme.SMALL_FONT),
                getFontMetrics(ZomboidApprovalTheme.MONO_FONT)
        );
        laidOutWidth = normalized;
    }
}

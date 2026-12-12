package com.avrix.provider.zomboid.approval.ui.detail;

import java.util.List;

/**
 * One row of chips in the detail panel.
 *
 * @param chips chips in this row
 */
public record ApprovalChipRow(List<ApprovalChip> chips) {

    /**
     * Creates a row with an immutable chip list.
     *
     * @param chips non-null chips to copy into the row
     * @throws NullPointerException if {@code chips} or any chip is null
     */
    public ApprovalChipRow {
        chips = List.copyOf(chips);
    }
}

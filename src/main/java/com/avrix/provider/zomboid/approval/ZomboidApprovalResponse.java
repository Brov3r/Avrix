package com.avrix.provider.zomboid.approval;

import java.util.List;

/**
 * Decisions produced by an approval frontend.
 *
 * @param persist   whether the decisions should be written to the persistent approval store
 * @param decisions allow or deny entries, one per pending archive hash
 */
public record ZomboidApprovalResponse(boolean persist, List<ZomboidApprovalDecision> decisions) {
    private static final ZomboidApprovalResponse EMPTY = new ZomboidApprovalResponse(false, List.of());

    /**
     * Creates a response with an immutable decision list.
     *
     * @param persist whether the decisions should be stored for future launches
     * @param decisions decisions to copy, or {@code null} for an empty list
     * @throws NullPointerException if {@code decisions} contains a null entry
     */
    public ZomboidApprovalResponse {
        decisions = decisions == null ? List.of() : List.copyOf(decisions);
    }

    /**
     * Returns the response used when no approval decisions were made.
     *
     * @return an immutable response with no decisions and persistence disabled
     */
    public static ZomboidApprovalResponse empty() {
        return EMPTY;
    }
}

package network.clasherbid.auction;

import java.util.UUID;

/**
 * Result of {@link AuctionManager#cancel()}, including any affected bidder and refund amount.
 */
public record CancelResult(CancelOutcome outcome, UUID bidderId, double refundAmount) {}

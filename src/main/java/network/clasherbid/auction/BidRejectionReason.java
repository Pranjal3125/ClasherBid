package network.clasherbid.auction;

/**
 * Structured reason codes explaining why a bid or bid-eligibility preflight was rejected.
 */
public enum BidRejectionReason {
    NONE,
    NO_ACTIVE_AUCTION,
    AUCTION_ENDED,
    AUCTION_FROZEN,
    SELF_BID_OWN,
    ALREADY_HIGHEST,
    COOLDOWN,
    BELOW_MINIMUM,
    ABOVE_MAXIMUM,
    INVALID_PRECISION,
    INSUFFICIENT_BALANCE,
    PERSISTENCE_ERROR,
    ECONOMY_UNCERTAIN,
    ECONOMY_FAILED
}

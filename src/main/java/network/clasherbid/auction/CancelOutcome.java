package network.clasherbid.auction;

/**
 * Outcome of an administrator-initiated auction cancellation.
 */
public enum CancelOutcome {
    NOT_ACTIVE,
    ALREADY_FROZEN,
    CANCELLED_CLEANLY,
    CANCELLED_WITH_QUEUED_REFUND,
    FROZEN_FOR_RECOVERY,
    PERSISTENCE_FAILED
}

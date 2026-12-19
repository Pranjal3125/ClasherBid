package network.clasherbid.auction;

import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.UUID;

/**
 * Immutable read-only snapshot of the current auction state for GUI and command rendering.
 */
public record AuctionSnapshot(
        boolean active,
        boolean recoveryBlocked,
        UUID auctionId,
        ItemStack item,
        String itemName,
        UUID seller,
        String sellerName,
        UUID highestBidder,
        String highestBidderName,
        double currentBid,
        double escrow,
        double nextMinimum,
        long endsAtMillis,
        long secondsLeft,
        long lastBidAtMillis,
        String settlementReview,
        String pendingBidInfo,
        List<String> recentBids,
        int antiSnipeCount,
        int payoutRetryCount
) {
    public AuctionSnapshot {
        item = item == null ? null : item.clone();
        itemName = itemName == null ? "Unknown" : itemName;
        sellerName = sellerName == null ? "" : sellerName;
        highestBidderName = highestBidderName == null ? "" : highestBidderName;
        settlementReview = settlementReview == null ? "" : settlementReview;
        pendingBidInfo = pendingBidInfo == null ? "" : pendingBidInfo;
        recentBids = recentBids == null ? List.of() : List.copyOf(recentBids);
    }

    @Override
    public ItemStack item() {
        return item == null ? null : item.clone();
    }

    public boolean isFrozen() {
        return !settlementReview.isEmpty() || recoveryBlocked;
    }
}

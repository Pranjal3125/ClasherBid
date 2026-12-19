package network.clasherbid.storage;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Atomic persistence and integrity validator for active-auction.yml.
 * Handles corrupt-file locking, legacy auctionId migration, and restart-safe
 * persistence of cooldown, countdown alert, anti-snipe, and payout-retry counters.
 */
public final class AuctionStateStore {
    public record AuctionState(
            boolean active,
            UUID auctionId,
            ItemStack item,
            UUID seller,
            String sellerName,
            UUID bidder,
            String bidderName,
            double currentBid,
            double escrow,
            long endsAt,
            long lastBidAt,
            long lastAlertedSecond,
            int antiSnipeCount,
            int payoutRetryCount,
            String settlementReview,
            UUID pendingBidder,
            UUID pendingBidTransactionId,
            String pendingBidderName,
            double pendingBidAmount,
            UUID pendingRefundPlayer,
            double pendingRefundAmount,
            List<String> recentBids
    ) {
        public AuctionState {
            item = item == null ? null : item.clone();
            sellerName = sellerName == null ? "" : sellerName;
            bidderName = bidderName == null ? "" : bidderName;
            settlementReview = settlementReview == null ? "" : settlementReview;
            pendingBidderName = pendingBidderName == null ? "" : pendingBidderName;
            recentBids = recentBids == null ? List.of() : List.copyOf(recentBids);
        }

        @Override
        public ItemStack item() {
            return item == null ? null : item.clone();
        }

        public static AuctionState inactive() {
            return new AuctionState(
                    false, null, null, null, "", null, "",
                    0.0, 0.0, 0L, 0L, Long.MAX_VALUE, 0, 0,
                    "", null, null, "", 0.0, null, 0.0, List.of()
            );
        }

        public static AuctionState corruptInactive() {
            return new AuctionState(
                    false, null, null, null, "", null, "",
                    0.0, 0.0, 0L, 0L, Long.MAX_VALUE, 0, 0,
                    "AUCTION_DATA_CORRUPT", null, null, "", 0.0, null, 0.0, List.of()
            );
        }

        public AuctionState withSettlementReview(String review) {
            return new AuctionState(
                    active, auctionId, item, seller, sellerName, bidder, bidderName,
                    currentBid, escrow, endsAt, lastBidAt, lastAlertedSecond,
                    antiSnipeCount, payoutRetryCount, review,
                    pendingBidder, pendingBidTransactionId, pendingBidderName,
                    pendingBidAmount, pendingRefundPlayer, pendingRefundAmount, recentBids
            );
        }
    }

    public record LoadOutcome(AuctionState state, boolean exists, boolean corrupt, boolean recoveryBlocked) {}

    private final File stateFile;
    private final Logger logger;
    private boolean writeBlocked;

    public AuctionStateStore(File dataFolder, Logger logger) {
        this.stateFile = new File(dataFolder, "active-auction.yml");
        this.logger = logger;
    }

    public File stateFile() {
        return stateFile;
    }

    public boolean isWriteBlocked() {
        return writeBlocked;
    }

    public LoadOutcome load() {
        this.writeBlocked = false;
        if (!stateFile.exists()) {
            return new LoadOutcome(AuctionState.inactive(), false, false, false);
        }

        YamlAtomicStorage.LoadResult loaded = YamlAtomicStorage.loadSafely(stateFile, logger);
        if (loaded.corrupt()) {
            this.writeBlocked = true;
            if (logger != null) {
                logger.severe("active-auction.yml is corrupt; refusing to overwrite existing file.");
            }
            return new LoadOutcome(AuctionState.corruptInactive(), true, true, true);
        }

        YamlConfiguration yaml = loaded.yaml();
        Object activeValue = yaml.get("active");
        if (!(activeValue instanceof Boolean activeFlag)) {
            this.writeBlocked = true;
            if (logger != null) {
                logger.severe("Saved auction file has a missing or invalid active flag. Original file preserved; command-based auction operations are disabled.");
            }
            return new LoadOutcome(AuctionState.corruptInactive(), true, true, true);
        }
        if (!activeFlag) {
            return new LoadOutcome(AuctionState.inactive(), true, false, false);
        }

        ItemStack item = yaml.getItemStack("item");
        UUID seller = parseUuid(yaml.getString("seller"));
        String sellerName = Objects.toString(yaml.getString("sellerName", ""), "");
        UUID bidder = parseUuid(yaml.getString("bidder"));
        String bidderName = Objects.toString(yaml.getString("bidderName", ""), "");
        double currentBid = yaml.getDouble("currentBid");
        double escrow = yaml.getDouble("escrow");
        long endsAt = yaml.getLong("endsAt");
        long lastBidAt = yaml.getLong("lastBidAt", 0L);
        long lastAlertedSecond = yaml.getLong("lastAlertedSecond", Long.MAX_VALUE);
        int antiSnipeCount = yaml.getInt("antiSnipeCount", 0);
        int payoutRetryCount = yaml.getInt("payoutRetryCount", 0);
        List<String> recentBids = yaml.getStringList("recentBids");
        String settlementReview = Objects.toString(yaml.getString("settlementReview", ""), "");
        UUID pendingBidder = parseUuid(yaml.getString("pendingBidder"));
        String pendingBidderName = Objects.toString(yaml.getString("pendingBidderName", ""), "");
        double pendingBidAmount = yaml.getDouble("pendingBidAmount", 0.0);
        UUID pendingBidTransactionId = parseUuid(yaml.getString("pendingBidTransactionId"));
        UUID pendingRefundPlayer = parseUuid(yaml.getString("pendingRefundPlayer"));
        double pendingRefundAmount = yaml.getDouble("pendingRefundAmount", 0.0);
        UUID auctionId = parseUuid(yaml.getString("auctionId"));

        boolean itemAndSellerValid = item != null && !item.getType().isAir() && item.getAmount() > 0 && seller != null;
        if (!itemAndSellerValid) {
            this.writeBlocked = true;
            if (logger != null) {
                logger.severe("Saved auction is marked active but its item or seller data is missing/invalid. Original file preserved; new auctions are disabled until manual recovery.");
            }
            return new LoadOutcome(AuctionState.corruptInactive(), true, false, true);
        }

        boolean clearedLegacyMigrationMarker = false;
        if ("AUCTION_ID_MIGRATION_PENDING".equals(settlementReview)) {
            settlementReview = "";
            clearedLegacyMigrationMarker = true;
        }

        boolean migratedAuctionId = auctionId == null;
        if (migratedAuctionId) {
            auctionId = UUID.randomUUID();
        }

        boolean invalidCoreState = !Double.isFinite(currentBid) || currentBid <= 0.0
                || !Double.isFinite(escrow) || escrow < 0.0 || endsAt <= 0L
                || lastBidAt < 0L || antiSnipeCount < 0 || payoutRetryCount < 0
                || (bidder == null && escrow > 0.0)
                || (bidder != null && (bidder.equals(seller) || bidderName.isBlank()
                || escrow <= 0.0 || Math.abs(escrow - currentBid) > 0.000001))
                || (pendingRefundPlayer == null && pendingRefundAmount != 0.0)
                || (pendingRefundPlayer != null && (!Double.isFinite(pendingRefundAmount) || pendingRefundAmount <= 0.0));

        // Note: Do NOT reject pendingBidder.equals(bidder) here; allow-self-outbid may change across restarts.
        boolean invalidPendingBid = settlementReview.startsWith("BID_PENDING")
                && (pendingBidTransactionId == null
                || (settlementReview.equals("BID_PENDING") && (pendingBidder == null
                || pendingBidder.equals(seller)
                || !Double.isFinite(pendingBidAmount) || pendingBidAmount <= 0.0))
                || (settlementReview.equals("BID_PENDING_ACCEPTED") && pendingBidder != null)
                || (!settlementReview.equals("BID_PENDING") && !settlementReview.equals("BID_PENDING_ACCEPTED")));

        boolean orphanedIntent = settlementReview.isEmpty()
                && (pendingBidder != null || pendingBidAmount != 0.0 || !pendingBidderName.isEmpty()
                || pendingRefundPlayer != null || pendingBidTransactionId != null);

        AuctionState state = new AuctionState(
                true, auctionId, item, seller, sellerName, bidder, bidderName,
                currentBid, escrow, endsAt, lastBidAt, lastAlertedSecond,
                antiSnipeCount, payoutRetryCount, settlementReview,
                pendingBidder, pendingBidTransactionId, pendingBidderName,
                pendingBidAmount, pendingRefundPlayer, pendingRefundAmount, recentBids
        );

        if (invalidCoreState || invalidPendingBid || orphanedIntent) {
            this.writeBlocked = true;
            if (logger != null) {
                logger.severe("Saved auction data failed integrity checks. Auction frozen; inspect active-auction.yml and economy balances before recovery.");
            }
            return new LoadOutcome(state.withSettlementReview("AUCTION_DATA_CORRUPT"), true, false, true);
        }

        if ((migratedAuctionId || clearedLegacyMigrationMarker) && !save(state)) {
            this.writeBlocked = true;
            if (logger != null) {
                logger.severe("Legacy auction ID migration could not be persisted; original file is preserved and command-based settlement is disabled.");
            }
            return new LoadOutcome(state, true, false, true);
        }

        return new LoadOutcome(state, true, false, false);
    }

    public boolean save(AuctionState state) {
        if (writeBlocked) {
            if (logger != null) {
                logger.severe("Refusing to overwrite active-auction.yml while store is blocked for corrupt recovery.");
            }
            return false;
        }
        if (state == null) return false;

        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("active", state.active());
        yaml.set("settlementReview", state.settlementReview());
        yaml.set("pendingBidder", uuidStr(state.pendingBidder()));
        yaml.set("pendingBidderName", state.pendingBidderName());
        yaml.set("pendingBidAmount", state.pendingBidAmount());
        yaml.set("pendingBidTransactionId", uuidStr(state.pendingBidTransactionId()));
        yaml.set("pendingRefundPlayer", uuidStr(state.pendingRefundPlayer()));
        yaml.set("pendingRefundAmount", state.pendingRefundAmount());
        yaml.set("auctionId", uuidStr(state.auctionId()));
        yaml.set("item", state.item());
        yaml.set("seller", uuidStr(state.seller()));
        yaml.set("sellerName", state.sellerName());
        yaml.set("bidder", uuidStr(state.bidder()));
        yaml.set("bidderName", state.bidderName());
        yaml.set("currentBid", state.currentBid());
        yaml.set("escrow", state.escrow());
        yaml.set("endsAt", state.endsAt());
        yaml.set("lastBidAt", state.lastBidAt());
        yaml.set("lastAlertedSecond", state.lastAlertedSecond());
        yaml.set("antiSnipeCount", state.antiSnipeCount());
        yaml.set("payoutRetryCount", state.payoutRetryCount());
        yaml.set("recentBids", new ArrayList<>(state.recentBids()));

        return YamlAtomicStorage.saveAtomically(
                yaml,
                stateFile,
                logger,
                "Could not safely persist active auction. The previous file may remain intact."
        );
    }

    private static String uuidStr(UUID uuid) {
        return uuid == null ? null : uuid.toString();
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}

package network.clasherbid.auction;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.milkbowl.vault.economy.Economy;
import network.clasherbid.config.MessageService;
import network.clasherbid.config.PluginConfig;
import network.clasherbid.storage.AuctionStateStore;
import network.clasherbid.storage.HistoryStore;
import network.clasherbid.storage.LedgerStore;
import network.clasherbid.util.FormatUtil;
import org.bukkit.Sound;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Crash-safe single-auction state machine.
 * All public mutations execute on the server main thread.
 * The highest bid is escrowed immediately and refunded when outbid or cancelled.
 *
 * Every economy, item, or lifecycle mutation persists a durable intent marker BEFORE
 * invoking Vault or modifying player inventories so crashes never cause silent
 * double-charges, double-payouts, or duplicated items.
 */
public final class AuctionManager {
    public enum ClaimOutcome {
        DELIVERED,
        PARTIAL,
        INVENTORY_FULL,
        EMPTY,
        FROZEN,
        CORRUPT,
        PLAYER_DEAD,
        OFFLINE,
        PERSISTENCE_FAILED
    }

    public record ClaimResult(ClaimOutcome outcome, long deliveredAmount, int remainingStacks, long missingSlots) {}

    public record BidResult(boolean accepted, BidRejectionReason reason, Component message) {
        public BidResult(boolean accepted, Component message) {
            this(accepted, accepted ? BidRejectionReason.NONE : BidRejectionReason.ECONOMY_FAILED, message);
        }
    }

    private final JavaPlugin legacyPlugin;
    private final PluginConfig config;
    private final MessageService messages;
    private final EconomyGateway economy;
    private final ServerBridge server;
    private final AuctionStateStore stateStore;
    private final LedgerStore ledger;
    private final HistoryStore history;

    private final ArrayDeque<String> bidHistory = new ArrayDeque<>();

    private UUID auctionId;
    private ItemStack item;
    private UUID seller;
    private String sellerName = "";
    private UUID bidder;
    private String bidderName = "";
    private double currentBid;
    private double escrow;
    private long endsAt;
    private long lastBidAt;
    private long lastAlertedSecond = Long.MAX_VALUE;
    private int antiSnipeCount;
    private int payoutRetryCount;
    private boolean active;
    private boolean recoveryBlocked;
    private String settlementReview = "";
    private UUID pendingBidder;
    private UUID pendingBidTransactionId;
    private String pendingBidderName = "";
    private double pendingBidAmount;
    private UUID pendingRefundPlayer;
    private double pendingRefundAmount;

    private ServerBridge.TaskHandle timer;

    public AuctionManager(
            PluginConfig config,
            MessageService messages,
            EconomyGateway economy,
            ServerBridge server,
            AuctionStateStore stateStore,
            LedgerStore ledger,
            HistoryStore history
    ) {
        this(null, config, messages, economy, server, stateStore, ledger, history);
    }

    public AuctionManager(
            JavaPlugin plugin,
            Economy economy,
            PluginConfig config,
            MessageService messages,
            LedgerStore ledger,
            HistoryStore history
    ) {
        this(
                Objects.requireNonNull(plugin, "plugin"),
                config,
                messages,
                new VaultEconomyGateway(economy),
                new BukkitServerBridge(plugin),
                new AuctionStateStore(plugin.getDataFolder(), plugin.getLogger()),
                ledger,
                history
        );
    }

    private AuctionManager(
            JavaPlugin legacyPlugin,
            PluginConfig config,
            MessageService messages,
            EconomyGateway economy,
            ServerBridge server,
            AuctionStateStore stateStore,
            LedgerStore ledger,
            HistoryStore history
    ) {
        this.legacyPlugin = legacyPlugin;
        this.config = Objects.requireNonNull(config, "config");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.economy = Objects.requireNonNull(economy, "economy");
        this.server = Objects.requireNonNull(server, "server");
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.history = Objects.requireNonNull(history, "history");
    }

    // -------------------------------------------------------------------------
    // Read-only state accessors & snapshot
    // -------------------------------------------------------------------------

    public AuctionSnapshot snapshot() {
        return new AuctionSnapshot(
                active,
                recoveryBlocked,
                auctionId,
                item == null ? null : item.clone(),
                auctionItemName(),
                seller,
                sellerName(),
                bidder,
                bidderName,
                currentBid,
                escrow,
                nextMinimum(),
                endsAt,
                secondsLeft(),
                lastBidAt,
                settlementReview,
                bidReviewInfo(),
                List.copyOf(bidHistory),
                antiSnipeCount,
                payoutRetryCount
        );
    }

    public boolean isActive() { return active; }
    public boolean isRecoveryBlocked() { return recoveryBlocked; }
    public String settlementReview() { return settlementReview; }
    public UUID auctionId() { return auctionId; }
    public ItemStack auctionItem() { return item == null ? null : item.clone(); }
    public String auctionItemName() { return FormatUtil.formatItemName(item); }
    public UUID seller() { return seller; }

    public String sellerName() {
        if (sellerName != null && !sellerName.isBlank()) return sellerName;
        if (seller == null) return "Unknown";
        return server.resolvePlayerName(seller);
    }

    public double currentBid() { return currentBid; }
    public double escrow() { return escrow; }
    public UUID highestBidder() { return bidder; }
    public String highestBidderName() { return bidderName; }
    public long lastBidAt() { return lastBidAt; }
    public int antiSnipeCount() { return antiSnipeCount; }
    public int payoutRetryCount() { return payoutRetryCount; }

    public long secondsLeft() {
        return active ? Math.max(0L, (endsAt - server.nowMillis() + 999L) / 1000L) : 0L;
    }

    public long remainingCooldownSeconds() {
        if (!active || lastBidAt <= 0L) return 0L;
        long cooldownMs = config.bidCooldownSeconds() * 1000L;
        if (cooldownMs <= 0L) return 0L;
        long elapsed = server.nowMillis() - lastBidAt;
        if (elapsed >= cooldownMs) return 0L;
        return Math.max(1L, (cooldownMs - elapsed + 999L) / 1000L);
    }

    public double nextMinimum() {
        if (!active) return 0.0;
        if (bidder == null) return currentBid;
        double minimum = currentBid + config.minimumIncrement();
        return Double.isFinite(minimum) ? minimum : config.maxBidAmount();
    }

    public double maxBidAmount() {
        return config.maxBidAmount();
    }

    public List<String> recentBids() { return List.copyOf(bidHistory); }
    public List<String> auctionHistory() { return history.entries(); }
    public double pendingRefund(UUID playerId) { return ledger.pendingRefund(playerId); }
    public String refundReview(UUID playerId) { return ledger.refundReview(playerId); }
    public String claimReview(UUID playerId) { return ledger.claimReview(playerId); }
    public int pendingDeliveryCount(UUID playerId) { return ledger.pendingDeliveryCount(playerId); }
    public int rawPendingDeliveryCount(UUID playerId) { return ledger.rawPendingDeliveryCount(playerId); }
    public boolean hasClaimReview(UUID playerId) { return ledger.hasClaimReview(playerId); }
    public Set<UUID> pendingRefundPlayers() { return ledger.pendingRefundPlayers(); }
    public Set<UUID> refundReviewPlayers() { return ledger.refundReviewPlayers(); }
    public Set<UUID> claimReviewPlayers() { return ledger.claimReviewPlayers(); }

    public String bidReviewInfo() {
        return settlementReview.startsWith("BID_PENDING")
                ? settlementReview + " | " + pendingBidderName + " | " + economy.format(pendingBidAmount)
                : "";
    }

    private void recordBid(String name, double amount) {
        bidHistory.addFirst(name + " — " + economy.format(amount));
        while (bidHistory.size() > 8) bidHistory.removeLast();
    }

    private long computeNextAlertCeiling(long remainingSeconds) {
        Long ceiling = config.countdownAlertSeconds().higher(remainingSeconds);
        return ceiling != null ? ceiling : Long.MAX_VALUE;
    }

    // -------------------------------------------------------------------------
    // Auction start lifecycle
    // -------------------------------------------------------------------------

    public boolean start(Player admin, ItemStack stack, double openingBid, long durationSeconds) {
        if (admin == null) return false;
        return start(admin.getUniqueId(), admin.getName(), stack, openingBid, durationSeconds);
    }

    public boolean start(UUID sellerId, String sellerName, ItemStack stack, double openingBid, long durationSeconds) {
        if (active || recoveryBlocked || sellerId == null || stack == null || stack.getType().isAir() || stack.getAmount() <= 0
                || durationSeconds < 30 || durationSeconds > 7200
                || !Double.isFinite(openingBid) || openingBid <= 0.0
                || openingBid > config.maxBidAmount()
                || !FormatUtil.isValidPrecision(openingBid, config.minimumBidPrecision())) {
            return false;
        }
        auctionId = UUID.randomUUID();
        item = stack.clone();
        seller = sellerId;
        this.sellerName = (sellerName != null && !sellerName.isBlank()) ? sellerName : server.resolvePlayerName(sellerId);
        bidder = null;
        bidderName = "";
        pendingBidder = null;
        pendingBidTransactionId = null;
        pendingBidderName = "";
        pendingBidAmount = 0.0;
        pendingRefundPlayer = null;
        pendingRefundAmount = 0.0;
        currentBid = openingBid;
        escrow = 0.0;
        lastBidAt = 0L;
        antiSnipeCount = 0;
        payoutRetryCount = 0;
        bidHistory.clear();
        endsAt = server.nowMillis() + durationSeconds * 1000L;
        lastAlertedSecond = computeNextAlertCeiling(secondsLeft());
        settlementReview = "START_PENDING";
        active = true;
        if (!persist()) {
            resetInMemory();
            return false;
        }
        // Auction remains frozen until AdminCommand confirms the held item was removed.
        return true;
    }

    public boolean completeStart() {
        if (!active || recoveryBlocked || !"START_PENDING".equals(settlementReview)) return false;
        long previousAlerted = lastAlertedSecond;
        settlementReview = "";
        lastAlertedSecond = computeNextAlertCeiling(secondsLeft());
        if (!persist()) {
            settlementReview = "START_PENDING";
            lastAlertedSecond = previousAlerted;
            return false;
        }
        if (server.nowMillis() >= endsAt) {
            finish();
        } else {
            schedule();
        }
        messages.broadcast("broadcast.auction-started",
                Placeholder.unparsed("item", auctionItemName()),
                Placeholder.unparsed("price", economy.format(currentBid)),
                Placeholder.unparsed("time", FormatUtil.formatDuration(secondsLeft()))
        );
        messages.playSoundAll(Sound.ENTITY_PLAYER_LEVELUP, 0.5f, 1.2f);
        return true;
    }

    /** Resolve a crash during auction start after verifying whether the item was removed from the admin. */
    public boolean resolveStartReview(boolean itemRemoved) {
        if (!active || recoveryBlocked || !"START_PENDING".equals(settlementReview)) return false;
        if (itemRemoved) {
            long previousAlerted = lastAlertedSecond;
            settlementReview = "";
            lastAlertedSecond = computeNextAlertCeiling(secondsLeft());
            if (!persist()) {
                settlementReview = "START_PENDING";
                lastAlertedSecond = previousAlerted;
                return false;
            }
            messages.broadcast("broadcast.start-reconciled",
                    Placeholder.unparsed("item", auctionItemName()));
            if (server.nowMillis() >= endsAt) {
                finish();
            } else {
                schedule();
            }
            return true;
        }
        StateBackup backup = captureStateBackup();
        resetInMemory();
        if (!persist()) {
            restoreStateBackup(backup);
            return false;
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Eligibility & Bidding
    // -------------------------------------------------------------------------

    public BidRejectionReason validateParticipationEligibility(UUID playerId) {
        if (!active) return BidRejectionReason.NO_ACTIVE_AUCTION;
        if (server.nowMillis() >= endsAt) return BidRejectionReason.AUCTION_ENDED;
        if (recoveryBlocked || !settlementReview.isEmpty()) return BidRejectionReason.AUCTION_FROZEN;
        if (playerId == null || playerId.equals(seller)) return BidRejectionReason.SELF_BID_OWN;
        if (!config.allowSelfOutbid() && playerId.equals(bidder)) return BidRejectionReason.ALREADY_HIGHEST;
        if (remainingCooldownSeconds() > 0L) return BidRejectionReason.COOLDOWN;
        return BidRejectionReason.NONE;
    }

    public BidRejectionReason validateBidEligibility(UUID playerId, double amount) {
        BidRejectionReason participation = validateParticipationEligibility(playerId);
        if (participation != BidRejectionReason.NONE) {
            return participation;
        }
        if (!Double.isFinite(amount) || amount <= 0.0) {
            return BidRejectionReason.BELOW_MINIMUM;
        }
        double minRequired = nextMinimum();
        if (amount < minRequired) {
            return BidRejectionReason.BELOW_MINIMUM;
        }
        if (amount > config.maxBidAmount()) {
            return BidRejectionReason.ABOVE_MAXIMUM;
        }
        if (!FormatUtil.isValidPrecision(amount, config.minimumBidPrecision())) {
            return BidRejectionReason.INVALID_PRECISION;
        }
        if (!economy.has(playerId, amount)) {
            return BidRejectionReason.INSUFFICIENT_BALANCE;
        }
        return BidRejectionReason.NONE;
    }

    public Component renderRejectionMessage(BidRejectionReason reason) {
        return switch (reason) {
            case NONE -> Component.empty();
            case NO_ACTIVE_AUCTION -> messages.render("player.no-active-auction");
            case AUCTION_ENDED -> messages.render("player.auction-ended");
            case AUCTION_FROZEN -> messages.render("player.auction-frozen");
            case SELF_BID_OWN -> messages.render("player.cannot-bid-own");
            case ALREADY_HIGHEST -> messages.render("player.already-highest");
            case COOLDOWN -> messages.render("player.bid-cooldown",
                    Placeholder.unparsed("seconds", String.valueOf(Math.max(1L, remainingCooldownSeconds()))));
            case BELOW_MINIMUM -> messages.render("player.minimum-bid",
                    Placeholder.unparsed("amount", economy.format(nextMinimum())));
            case ABOVE_MAXIMUM -> messages.render("player.bid-above-maximum",
                    Placeholder.unparsed("amount", economy.format(config.maxBidAmount())));
            case INVALID_PRECISION -> messages.render("player.bid-invalid-precision");
            case INSUFFICIENT_BALANCE -> messages.render("player.insufficient-balance");
            case PERSISTENCE_ERROR -> messages.render("player.bid-persistence-frozen");
            case ECONOMY_UNCERTAIN -> messages.render("player.bid-uncertain-frozen");
            case ECONOMY_FAILED -> messages.render("player.bid-failed",
                    Placeholder.unparsed("error", "Insufficient funds"));
        };
    }

    public BidResult placeBid(Player player, double amount) {
        if (player == null) {
            return new BidResult(false, BidRejectionReason.ECONOMY_FAILED,
                    messages.render("player.bid-failed", Placeholder.unparsed("error", "Invalid player")));
        }
        return placeBid(player.getUniqueId(), player.getName(), amount);
    }

    public BidResult placeBid(UUID playerId, String playerName, double amount) {
        BidRejectionReason preflight = validateBidEligibility(playerId, amount);
        if (preflight != BidRejectionReason.NONE) {
            return new BidResult(false, preflight, renderRejectionMessage(preflight));
        }

        String effectiveName = (playerName != null && !playerName.isBlank())
                ? playerName
                : server.resolvePlayerName(playerId);

        // Durable intent before Vault withdrawal: an uncertain crash freezes for admin review.
        pendingBidder = playerId;
        pendingBidTransactionId = UUID.randomUUID();
        pendingBidderName = effectiveName;
        pendingBidAmount = amount;
        settlementReview = "BID_PENDING";
        if (!persist()) {
            settlementReview = "";
            pendingBidder = null;
            pendingBidderName = "";
            pendingBidAmount = 0.0;
            pendingBidTransactionId = null;
            return new BidResult(false, BidRejectionReason.PERSISTENCE_ERROR,
                    messages.render("player.bid-persistence-frozen"));
        }

        EconomyGateway.EconomyResult withdrawal = economy.withdraw(playerId, amount);
        if (withdrawal.uncertain()) {
            server.logSevere("Vault withdrawal uncertain for " + effectiveName + " (" + amount
                    + "); bid remains frozen in BID_PENDING: " + withdrawal.errorMessage(), null);
            messages.broadcast("broadcast.bid-freeze-alert",
                    Placeholder.unparsed("reason", "Uncertain Vault withdrawal for " + effectiveName));
            return new BidResult(false, BidRejectionReason.ECONOMY_UNCERTAIN,
                    messages.render("player.bid-uncertain-frozen"));
        }
        if (!withdrawal.success()) {
            UUID failedTransactionId = pendingBidTransactionId;
            settlementReview = "";
            pendingBidder = null;
            pendingBidderName = "";
            pendingBidAmount = 0.0;
            pendingBidTransactionId = null;
            if (!persist()) {
                settlementReview = "BID_PENDING";
                pendingBidder = playerId;
                pendingBidderName = effectiveName;
                pendingBidAmount = amount;
                pendingBidTransactionId = failedTransactionId;
                messages.broadcast("broadcast.bid-freeze-alert",
                        Placeholder.unparsed("reason", "Failed withdrawal could not be cleared durably"));
                return new BidResult(false, BidRejectionReason.PERSISTENCE_ERROR,
                        messages.render("player.bid-persistence-frozen"));
            }
            String errMsg = (withdrawal.errorMessage() == null || withdrawal.errorMessage().isBlank())
                    ? "Insufficient funds"
                    : withdrawal.errorMessage();
            return new BidResult(false, BidRejectionReason.ECONOMY_FAILED,
                    messages.render("player.bid-failed", Placeholder.unparsed("error", errMsg)));
        }

        UUID previousBidder = bidder;
        double previousEscrow = escrow;
        bidder = pendingBidder;
        bidderName = pendingBidderName;
        currentBid = pendingBidAmount;
        escrow = pendingBidAmount;
        pendingBidder = null;
        pendingBidderName = "";
        pendingBidAmount = 0.0;
        settlementReview = "BID_PENDING_ACCEPTED";
        lastBidAt = server.nowMillis();
        recordBid(bidderName, amount);

        boolean refundedPrevious = false;
        if (previousBidder != null && previousEscrow > 0.0) {
            pendingRefundPlayer = previousBidder;
            pendingRefundAmount = previousEscrow;
            if (!persist()) {
                messages.broadcast("broadcast.bid-freeze-alert",
                        Placeholder.unparsed("reason", "Accepted bid journal could not be saved"));
                return new BidResult(false, BidRejectionReason.PERSISTENCE_ERROR,
                        messages.render("player.bid-persistence-frozen"));
            }
            if (!ledger.queueRefund(pendingRefundPlayer, pendingRefundAmount, "outbid-" + pendingBidTransactionId)) {
                messages.broadcast("broadcast.bid-freeze-alert",
                        Placeholder.unparsed("reason", "Previous bidder refund could not be queued"));
                return new BidResult(false, BidRejectionReason.PERSISTENCE_ERROR,
                        messages.render("player.bid-persistence-frozen"));
            }
            if (ledger.pendingRefund(pendingRefundPlayer) > 0.0 && ledger.refundReview(pendingRefundPlayer).isEmpty()) {
                refundedPrevious = recoverRefundInternal(pendingRefundPlayer, false);
                if (!refundedPrevious) {
                    server.logWarning("Previous bidder refund queued for admin recovery: " + pendingRefundPlayer);
                }
            }
            pendingRefundPlayer = null;
            pendingRefundAmount = 0.0;
        }

        long previousEndsAt = endsAt;
        long previousLastAlerted = lastAlertedSecond;
        int previousAntiSnipeCount = antiSnipeCount;
        boolean antiSnipeTriggered = false;
        long antiSnipeExtension = 0L;
        if (config.antiSnipingEnabled()) {
            long trigger = config.antiSnipingTriggerSeconds();
            long extension = config.antiSnipingExtendSeconds();
            int maxExtensions = config.antiSnipingMaxExtensions();
            boolean underLimit = maxExtensions == 0 || antiSnipeCount < maxExtensions;
            if (extension > 0 && underLimit && secondsLeft() <= trigger) {
                endsAt += extension * 1000L;
                antiSnipeCount++;
                lastAlertedSecond = computeNextAlertCeiling(secondsLeft());
                antiSnipeTriggered = true;
                antiSnipeExtension = extension;
            }
        }

        if (!persist()) {
            endsAt = previousEndsAt;
            lastAlertedSecond = previousLastAlerted;
            antiSnipeCount = previousAntiSnipeCount;
            messages.broadcast("broadcast.bid-freeze-alert",
                    Placeholder.unparsed("reason", "Accepted bid state could not be saved"));
            return new BidResult(false, BidRejectionReason.PERSISTENCE_ERROR,
                    messages.render("player.bid-persistence-frozen"));
        }

        UUID acceptedTransactionId = pendingBidTransactionId;
        settlementReview = "";
        pendingBidder = null;
        pendingBidderName = "";
        pendingBidAmount = 0.0;
        pendingBidTransactionId = null;
        if (!persist()) {
            settlementReview = "BID_PENDING_ACCEPTED";
            pendingBidTransactionId = acceptedTransactionId;
            messages.broadcast("broadcast.bid-freeze-alert",
                    Placeholder.unparsed("reason", "Accepted bid marker could not be cleared"));
            return new BidResult(false, BidRejectionReason.PERSISTENCE_ERROR,
                    messages.render("player.bid-persistence-frozen"));
        }

        notifyPreviousBidderAfterOutbid(previousBidder, previousEscrow, playerId, effectiveName, amount, refundedPrevious);

        messages.broadcast("broadcast.bid-placed",
                Placeholder.unparsed("player", effectiveName),
                Placeholder.unparsed("amount", economy.format(amount)),
                Placeholder.unparsed("item", auctionItemName()),
                Placeholder.unparsed("time", FormatUtil.formatDuration(secondsLeft()))
        );
        if (antiSnipeTriggered && config.antiSnipingBroadcast()) {
            messages.broadcast("broadcast.anti-snipe",
                    Placeholder.unparsed("seconds", String.valueOf(antiSnipeExtension)),
                    Placeholder.unparsed("time", FormatUtil.formatDuration(secondsLeft()))
            );
        }

        return new BidResult(true, BidRejectionReason.NONE,
                messages.render("player.bid-accepted", Placeholder.unparsed("amount", economy.format(amount))));
    }

    private void notifyPreviousBidderAfterOutbid(
            UUID previousBidder,
            double previousEscrow,
            UUID newBidder,
            String newBidderName,
            double newAmount,
            boolean refundedPrevious
    ) {
        if (previousBidder == null || !server.isOnline(previousBidder)) return;
        if (!previousBidder.equals(newBidder)) {
            String key = refundedPrevious ? "player.outbid" : "player.outbid-refund-queued";
            sendToPlayer(previousBidder, key,
                    Placeholder.unparsed("bidder", newBidderName),
                    Placeholder.unparsed("new_bid", economy.format(newAmount)),
                    Placeholder.unparsed("refund", economy.format(previousEscrow))
            );
            playSoundToPlayer(previousBidder, Sound.BLOCK_NOTE_BLOCK_BASS, 0.7f, 0.85f);
        } else if (!refundedPrevious) {
            sendToPlayer(previousBidder, "player.outbid-refund-queued",
                    Placeholder.unparsed("bidder", newBidderName),
                    Placeholder.unparsed("new_bid", economy.format(newAmount)),
                    Placeholder.unparsed("refund", economy.format(previousEscrow))
            );
        }
    }

    // -------------------------------------------------------------------------
    // Cancellation & timer tick
    // -------------------------------------------------------------------------

    public CancelResult cancel() {
        if (!active) {
            return new CancelResult(CancelOutcome.NOT_ACTIVE, null, 0.0);
        }
        if (recoveryBlocked || !settlementReview.isEmpty()) {
            return new CancelResult(CancelOutcome.ALREADY_FROZEN, bidder, escrow);
        }
        settlementReview = "CANCEL_PENDING";
        if (!persist()) {
            settlementReview = "";
            return new CancelResult(CancelOutcome.PERSISTENCE_FAILED, bidder, escrow);
        }
        cancelTimer();

        UUID cancelledBidder = bidder;
        double refundAmount = escrow;
        boolean refundedCleanly = true;

        if (cancelledBidder != null && refundAmount > 0.0) {
            String refundTxId = "auction-refund-" + auctionTransactionId();
            if (!ledger.queueRefund(cancelledBidder, refundAmount, refundTxId)) {
                server.logSevere("Could not queue refund during auction cancel; remains frozen in CANCEL_PENDING.", null);
                return new CancelResult(CancelOutcome.FROZEN_FOR_RECOVERY, cancelledBidder, refundAmount);
            }
            if (ledger.pendingRefund(cancelledBidder) > 0.0 && ledger.refundReview(cancelledBidder).isEmpty()) {
                refundedCleanly = recoverRefundInternal(cancelledBidder, false);
            } else if (ledger.pendingRefund(cancelledBidder) > 0.0) {
                refundedCleanly = false;
            }
        }

        if (!ledger.queueDelivery(seller, item, "auction-" + auctionTransactionId() + "-seller-return")) {
            logCorruptDeliveryHintIfNeeded(seller, sellerName());
            return new CancelResult(CancelOutcome.FROZEN_FOR_RECOVERY, cancelledBidder, refundAmount);
        }

        String historyAmount = economy.format(cancelledBidder != null ? refundAmount : 0.0);
        if (!history.record(auctionItemName(), "Cancelled", historyAmount, auctionTransactionId())) {
            return new CancelResult(CancelOutcome.FROZEN_FOR_RECOVERY, cancelledBidder, refundAmount);
        }

        String cancelledItemName = auctionItemName();
        UUID returnSeller = seller;

        if (!clear()) {
            return new CancelResult(CancelOutcome.FROZEN_FOR_RECOVERY, cancelledBidder, refundAmount);
        }

        claimIfOnline(returnSeller);

        if (cancelledBidder != null && server.isOnline(cancelledBidder)) {
            String key = refundedCleanly ? "player.auction-cancelled-refund" : "player.auction-cancelled-refund-queued";
            sendToPlayer(cancelledBidder, key,
                    Placeholder.unparsed("amount", economy.format(refundAmount)));
        }

        messages.broadcast("broadcast.auction-cancelled",
                Placeholder.unparsed("item", cancelledItemName));

        CancelOutcome outcome = (cancelledBidder != null && !refundedCleanly)
                ? CancelOutcome.CANCELLED_WITH_QUEUED_REFUND
                : CancelOutcome.CANCELLED_CLEANLY;
        return new CancelResult(outcome, cancelledBidder, refundAmount);
    }

    private void schedule() {
        cancelTimer();
        timer = server.scheduleRepeatingTicks(20L, 20L, this::tick);
    }

    private void cancelTimer() {
        if (timer != null) {
            timer.cancel();
            timer = null;
        }
    }

    public void tick() {
        if (!active) {
            cancelTimer();
            return;
        }
        if (server.nowMillis() >= endsAt) {
            finish();
            return;
        }
        if (recoveryBlocked || !settlementReview.isEmpty() || !config.countdownAlertsEnabled()) return;
        long remaining = secondsLeft();
        Long crossedLowest = null;
        for (long threshold : config.countdownAlertSeconds().descendingSet()) {
            if (remaining <= threshold && threshold < lastAlertedSecond) {
                crossedLowest = threshold;
            }
        }
        if (crossedLowest != null) {
            lastAlertedSecond = crossedLowest;
            messages.broadcast("broadcast.countdown",
                    Placeholder.unparsed("item", auctionItemName()),
                    Placeholder.unparsed("time", FormatUtil.formatDuration(remaining)),
                    Placeholder.unparsed("amount", economy.format(currentBid))
            );
        }
    }

    // -------------------------------------------------------------------------
    // Settlement
    // -------------------------------------------------------------------------

    public void finish() {
        if (!active) {
            cancelTimer();
            return;
        }
        if (recoveryBlocked || (!settlementReview.isEmpty() && !settlementReview.equals("PAYOUT_RETRY"))) {
            cancelTimer();
            return;
        }
        if (settlementReview.equals("PAYOUT_RETRY")) {
            settlementReview = "";
            if (!persist()) {
                settlementReview = "PAYOUT_RETRY";
                return;
            }
        }

        if (bidder == null) {
            settlementReview = "DELIVERY_PENDING";
            if (!persist()) {
                settlementReview = "";
                return;
            }
            if (!ledger.queueDelivery(seller, item, "auction-" + auctionTransactionId() + "-seller-return")) {
                logCorruptDeliveryHintIfNeeded(seller, sellerName());
                cancelTimer();
                return;
            }
            if (!history.record(auctionItemName(), "No bids", economy.format(0.0), auctionTransactionId())) {
                cancelTimer();
                return;
            }
            UUID returnSeller = seller;
            String finishedItemName = auctionItemName();
            if (!clear()) {
                cancelTimer();
                return;
            }
            claimIfOnline(returnSeller);
            messages.broadcast("broadcast.auction-no-bids",
                    Placeholder.unparsed("item", finishedItemName));
            return;
        }

        UUID payee = payoutAccount();
        if (payee == null) {
            settlementReview = "PAYOUT_ACCOUNT_INVALID";
            cancelTimer();
            if (!persist()) {
                server.logSevere("Could not persist PAYOUT_ACCOUNT_INVALID; auction remains frozen in memory.", null);
            }
            messages.broadcast("broadcast.payout-account-invalid");
            return;
        }

        // Persist transaction intent before touching Vault.
        settlementReview = "PAYOUT_PENDING";
        if (!persist()) {
            settlementReview = "";
            cancelTimer();
            messages.broadcast("broadcast.bid-freeze-alert",
                    Placeholder.unparsed("reason", "Could not persist payout transaction intent"));
            return;
        }

        EconomyGateway.EconomyResult deposit = economy.deposit(payee, escrow);
        if (deposit.uncertain()) {
            server.logSevere("Vault payout deposit uncertain; payout remains frozen in PAYOUT_PENDING: "
                    + deposit.errorMessage(), null);
            cancelTimer();
            messages.broadcast("broadcast.bid-freeze-alert",
                    Placeholder.unparsed("reason", "Uncertain Vault payout deposit"));
            return;
        }
        if (!deposit.success()) {
            payoutRetryCount++;
            int maxAttempts = config.payoutRetryMaxAttempts();
            if (payoutRetryCount >= maxAttempts) {
                settlementReview = "PAYOUT_FAILED";
                cancelTimer();
                if (!persist()) {
                    settlementReview = "PAYOUT_PENDING";
                    server.logSevere("Could not persist PAYOUT_FAILED; remains frozen in PAYOUT_PENDING.", null);
                    return;
                }
                messages.broadcast("broadcast.payout-failed-frozen");
                return;
            }
            long delaySeconds = config.payoutRetryDelaySeconds();
            settlementReview = "PAYOUT_RETRY";
            endsAt = server.nowMillis() + delaySeconds * 1000L;
            if (!persist()) {
                settlementReview = "PAYOUT_PENDING";
                cancelTimer();
                messages.broadcast("broadcast.bid-freeze-alert",
                        Placeholder.unparsed("reason", "Could not persist payout retry state"));
                return;
            }
            messages.broadcast("broadcast.payout-retry-scheduled",
                    Placeholder.unparsed("seconds", String.valueOf(delaySeconds)),
                    Placeholder.unparsed("attempt", String.valueOf(payoutRetryCount)),
                    Placeholder.unparsed("max_attempts", String.valueOf(maxAttempts))
            );
            schedule();
            return;
        }

        settlementReview = "PAYOUT_COMPLETED";
        if (!persist()) {
            cancelTimer();
            return;
        }
        if (server.isOnline(payee)) {
            sendToPlayer(payee, "player.payout-credited",
                    Placeholder.unparsed("amount", economy.format(escrow)));
        }
        if (!ledger.queueDelivery(bidder, item, "auction-" + auctionTransactionId() + "-winner")) {
            logCorruptDeliveryHintIfNeeded(bidder, bidderName);
            cancelTimer();
            return;
        }
        if (!history.record(auctionItemName(), bidderName, economy.format(currentBid), auctionTransactionId())) {
            cancelTimer();
            return;
        }

        UUID winnerId = bidder;
        String winnerName = bidderName;
        String wonItemName = auctionItemName();
        double winningBid = currentBid;

        if (!clear()) {
            cancelTimer();
            return;
        }
        claimIfOnline(winnerId);
        messages.broadcast("broadcast.auction-won",
                Placeholder.unparsed("winner", winnerName),
                Placeholder.unparsed("item", wonItemName),
                Placeholder.unparsed("amount", economy.format(winningBid))
        );
        messages.playSoundAll(Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.6f, 1.1f);
    }

    // -------------------------------------------------------------------------
    // Admin recovery reviews
    // -------------------------------------------------------------------------

    /** Resolve an interrupted bid withdrawal; paid accepts it, unpaid clears the intent. */
    public boolean resolveBidReview(boolean paid) {
        if (!active || recoveryBlocked || !settlementReview.startsWith("BID_PENDING")) return false;
        if (settlementReview.equals("BID_PENDING_ACCEPTED")) {
            if (!paid) return false;
            UUID previousRefundPlayer = pendingRefundPlayer;
            double previousRefundAmount = pendingRefundAmount;
            UUID acceptedTxId = pendingBidTransactionId;
            if (pendingRefundPlayer != null && pendingRefundAmount > 0.0) {
                if (!ledger.queueRefund(pendingRefundPlayer, pendingRefundAmount, "outbid-" + pendingBidTransactionId)) {
                    return false;
                }
                if (ledger.pendingRefund(pendingRefundPlayer) > 0.0 && ledger.refundReview(pendingRefundPlayer).isEmpty()) {
                    recoverRefundInternal(pendingRefundPlayer, false);
                }
                pendingRefundPlayer = null;
                pendingRefundAmount = 0.0;
            }
            settlementReview = "";
            pendingBidTransactionId = null;
            if (persist()) {
                if (server.nowMillis() >= endsAt) {
                    finish();
                } else {
                    schedule();
                }
                return true;
            }
            settlementReview = "BID_PENDING_ACCEPTED";
            pendingRefundPlayer = previousRefundPlayer;
            pendingRefundAmount = previousRefundAmount;
            pendingBidTransactionId = acceptedTxId;
            return false;
        }
        if (pendingBidder == null || pendingBidAmount <= 0.0 || pendingBidTransactionId == null) return false;

        UUID previousBidder = bidder;
        String previousBidderName = bidderName;
        double previousBid = currentBid;
        double previousEscrow = escrow;
        long previousLastBidAt = lastBidAt;
        long previousEndsAt = endsAt;
        long previousLastAlerted = lastAlertedSecond;
        int previousAntiSnipeCount = antiSnipeCount;
        String previousReview = settlementReview;
        UUID intentBidder = pendingBidder;
        UUID intentTransactionId = pendingBidTransactionId;
        UUID previousRefundPlayer = pendingRefundPlayer;
        double previousRefundAmount = pendingRefundAmount;
        List<String> previousBidHistory = new ArrayList<>(bidHistory);
        String intentName = pendingBidderName;
        double intentAmount = pendingBidAmount;
        boolean acceptedJournalPersisted = false;
        boolean refundedPrevious = false;
        boolean antiSnipeTriggered = false;
        long antiSnipeExtension = 0L;

        if (paid) {
            bidder = intentBidder;
            bidderName = intentName;
            currentBid = intentAmount;
            escrow = intentAmount;
            lastBidAt = server.nowMillis();
            recordBid(bidderName, currentBid);
            if (previousBidder != null && previousEscrow > 0.0) {
                pendingRefundPlayer = previousBidder;
                pendingRefundAmount = previousEscrow;
                settlementReview = "BID_PENDING_ACCEPTED";
                pendingBidder = null;
                pendingBidderName = "";
                pendingBidAmount = 0.0;
                if (!persist()) {
                    bidder = previousBidder;
                    bidderName = previousBidderName;
                    currentBid = previousBid;
                    escrow = previousEscrow;
                    lastBidAt = previousLastBidAt;
                    settlementReview = previousReview;
                    pendingBidder = intentBidder;
                    pendingBidderName = intentName;
                    pendingBidAmount = intentAmount;
                    pendingRefundPlayer = previousRefundPlayer;
                    pendingRefundAmount = previousRefundAmount;
                    bidHistory.clear();
                    bidHistory.addAll(previousBidHistory);
                    return false;
                }
                acceptedJournalPersisted = true;
                if (!ledger.queueRefund(pendingRefundPlayer, pendingRefundAmount, "outbid-" + intentTransactionId)) {
                    return false;
                }
                if (ledger.pendingRefund(pendingRefundPlayer) > 0.0 && ledger.refundReview(pendingRefundPlayer).isEmpty()) {
                    refundedPrevious = recoverRefundInternal(pendingRefundPlayer, false);
                    if (!refundedPrevious) {
                        server.logWarning("Previous bidder refund remains queued for guarded admin recovery: " + pendingRefundPlayer);
                    }
                }
                pendingRefundPlayer = null;
                pendingRefundAmount = 0.0;
            }
            if (config.antiSnipingEnabled()) {
                long trigger = config.antiSnipingTriggerSeconds();
                long extension = config.antiSnipingExtendSeconds();
                int maxExtensions = config.antiSnipingMaxExtensions();
                boolean underLimit = maxExtensions == 0 || antiSnipeCount < maxExtensions;
                if (extension > 0 && underLimit && secondsLeft() <= trigger) {
                    endsAt += extension * 1000L;
                    antiSnipeCount++;
                    lastAlertedSecond = computeNextAlertCeiling(secondsLeft());
                    antiSnipeTriggered = true;
                    antiSnipeExtension = extension;
                }
            }
        }

        settlementReview = "";
        pendingBidder = null;
        pendingBidderName = "";
        pendingBidAmount = 0.0;
        pendingBidTransactionId = null;
        if (persist()) {
            if (paid) {
                notifyPreviousBidderAfterOutbid(previousBidder, previousEscrow, intentBidder, intentName, intentAmount, refundedPrevious);
                messages.broadcast("broadcast.bid-placed",
                        Placeholder.unparsed("player", intentName),
                        Placeholder.unparsed("amount", economy.format(intentAmount)),
                        Placeholder.unparsed("item", auctionItemName()),
                        Placeholder.unparsed("time", FormatUtil.formatDuration(secondsLeft()))
                );
                if (antiSnipeTriggered && config.antiSnipingBroadcast()) {
                    messages.broadcast("broadcast.anti-snipe",
                            Placeholder.unparsed("seconds", String.valueOf(antiSnipeExtension)),
                            Placeholder.unparsed("time", FormatUtil.formatDuration(secondsLeft()))
                    );
                }
                if (server.isOnline(intentBidder)) {
                    sendToPlayer(intentBidder, "player.bid-accepted",
                            Placeholder.unparsed("amount", economy.format(intentAmount)));
                }
            }
            if (server.nowMillis() >= endsAt) {
                finish();
            } else {
                schedule();
            }
            return true;
        }

        endsAt = previousEndsAt;
        lastAlertedSecond = previousLastAlerted;
        antiSnipeCount = previousAntiSnipeCount;
        if (acceptedJournalPersisted) {
            bidder = intentBidder;
            bidderName = intentName;
            currentBid = intentAmount;
            escrow = intentAmount;
            settlementReview = "BID_PENDING_ACCEPTED";
            pendingBidder = null;
            pendingBidderName = "";
            pendingBidAmount = 0.0;
            pendingBidTransactionId = intentTransactionId;
            pendingRefundPlayer = null;
            pendingRefundAmount = 0.0;
            return false;
        }
        bidder = previousBidder;
        bidderName = previousBidderName;
        currentBid = previousBid;
        escrow = previousEscrow;
        lastBidAt = previousLastBidAt;
        settlementReview = previousReview;
        pendingBidder = intentBidder;
        pendingBidderName = intentName;
        pendingBidAmount = intentAmount;
        pendingBidTransactionId = intentTransactionId;
        pendingRefundPlayer = previousRefundPlayer;
        pendingRefundAmount = previousRefundAmount;
        bidHistory.clear();
        bidHistory.addAll(previousBidHistory);
        return false;
    }

    public boolean retrySettlement() {
        if (!active || recoveryBlocked
                || (!"PAYOUT_ACCOUNT_INVALID".equals(settlementReview) && !"PAYOUT_FAILED".equals(settlementReview))) {
            return false;
        }
        String previousReview = settlementReview;
        long previousEndsAt = endsAt;
        int previousRetryCount = payoutRetryCount;
        settlementReview = "";
        endsAt = server.nowMillis();
        payoutRetryCount = 0;
        if (!persist()) {
            settlementReview = previousReview;
            endsAt = previousEndsAt;
            payoutRetryCount = previousRetryCount;
            return false;
        }
        schedule();
        return true;
    }

    public boolean resolveSettlementPaid() {
        if (!active || recoveryBlocked || item == null) return false;
        boolean allowed = "PAYOUT_FAILED".equals(settlementReview)
                || "PAYOUT_PENDING".equals(settlementReview)
                || "PAYOUT_COMPLETED".equals(settlementReview)
                || "DELIVERY_PENDING".equals(settlementReview)
                || "SETTLEMENT_PAID_PENDING".equals(settlementReview);
        if (!allowed) return false;

        if (!"SETTLEMENT_PAID_PENDING".equals(settlementReview)) {
            String previousReview = settlementReview;
            settlementReview = "SETTLEMENT_PAID_PENDING";
            if (!persist()) {
                settlementReview = previousReview;
                return false;
            }
        }

        if (bidder == null) {
            if (seller == null) return false;
            if (!ledger.queueDelivery(seller, item, "auction-" + auctionTransactionId() + "-seller-return")) {
                logCorruptDeliveryHintIfNeeded(seller, sellerName());
                return false;
            }
            if (!history.record(auctionItemName(), "No bids", economy.format(0.0), auctionTransactionId())) {
                return false;
            }
            UUID returnSeller = seller;
            if (!clear()) return false;
            claimIfOnline(returnSeller);
            messages.broadcast("broadcast.settlement-confirmed-paid");
            return true;
        }

        if (!ledger.queueDelivery(bidder, item, "auction-" + auctionTransactionId() + "-winner")) {
            logCorruptDeliveryHintIfNeeded(bidder, bidderName);
            return false;
        }
        if (!history.record(auctionItemName(), bidderName, economy.format(currentBid), auctionTransactionId())) {
            return false;
        }
        UUID winnerId = bidder;
        if (!clear()) return false;
        claimIfOnline(winnerId);
        messages.broadcast("broadcast.settlement-confirmed-paid");
        return true;
    }

    public boolean resolveSettlementUnpaid() {
        if (!active || recoveryBlocked || item == null || seller == null) return false;
        boolean isCancelPending = "CANCEL_PENDING".equals(settlementReview);
        boolean allowed = isCancelPending
                || "PAYOUT_ACCOUNT_INVALID".equals(settlementReview)
                || "PAYOUT_RETRY".equals(settlementReview)
                || "PAYOUT_FAILED".equals(settlementReview)
                || "PAYOUT_PENDING".equals(settlementReview)
                || "SETTLEMENT_UNPAID_PENDING".equals(settlementReview);
        if (!allowed) return false;

        if (!isCancelPending && !"SETTLEMENT_UNPAID_PENDING".equals(settlementReview)) {
            String previousReview = settlementReview;
            settlementReview = "SETTLEMENT_UNPAID_PENDING";
            if (!persist()) {
                settlementReview = previousReview;
                return false;
            }
        }
        cancelTimer();

        if (bidder != null && escrow > 0.0) {
            if (!ledger.queueRefund(bidder, escrow, "auction-refund-" + auctionTransactionId())) {
                server.logSevere("Could not persist bidder refund liability; settlement remains frozen and item was not returned.", null);
                return false;
            }
        }
        if (!ledger.queueDelivery(seller, item, "auction-" + auctionTransactionId() + "-seller-return")) {
            logCorruptDeliveryHintIfNeeded(seller, sellerName());
            return false;
        }
        if (isCancelPending) {
            String historyAmount = economy.format(bidder != null ? escrow : 0.0);
            if (!history.record(auctionItemName(), "Cancelled", historyAmount, auctionTransactionId())) {
                return false;
            }
        }
        UUID returnSeller = seller;
        if (!clear()) return false;
        claimIfOnline(returnSeller);
        messages.broadcast("broadcast.settlement-confirmed-unpaid");
        return true;
    }

    public boolean recoverRefund(UUID playerId) {
        return recoverRefundInternal(playerId, true);
    }

    private boolean recoverRefundInternal(UUID playerId, boolean notifyRecipient) {
        if (playerId == null) return false;
        double amount = ledger.pendingRefund(playerId);
        if (!Double.isFinite(amount) || amount <= 0.0 || !ledger.refundReview(playerId).isEmpty()) return false;
        if (!ledger.markRefundPending(playerId)) return false;

        EconomyGateway.EconomyResult response = economy.deposit(playerId, amount);
        if (response.uncertain()) {
            server.logSevere("Vault refund deposit uncertain for " + playerId + "; refund remains frozen for manual review: "
                    + response.errorMessage(), null);
            return false;
        }
        if (!response.success()) {
            return false; // keep marker for manual review
        }
        if (!ledger.clearRefundAfterSuccess(playerId, amount)) {
            return false;
        }
        if (notifyRecipient && server.isOnline(playerId)) {
            sendToPlayer(playerId, "player.refund-credited",
                    Placeholder.unparsed("amount", economy.format(amount)));
        }
        return true;
    }

    public boolean resolveRefundReview(UUID playerId, boolean paid) {
        return ledger.resolveRefundReview(playerId, paid);
    }

    public boolean resolveClaimReview(UUID playerId, boolean delivered) {
        if (!ledger.resolveClaimReview(playerId, delivered)) return false;
        if (!delivered && server.isOnline(playerId)) {
            server.runNextTick(() -> claim(playerId, false));
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Item delivery / claim
    // -------------------------------------------------------------------------

    private void claimIfOnline(UUID playerId) {
        if (playerId != null && server.isOnline(playerId)) {
            claim(playerId, false);
        }
    }

    public ClaimResult claim(Player player) {
        return claim(player, false);
    }

    public ClaimResult claim(Player player, boolean notifyWhenEmpty) {
        if (player == null) {
            return new ClaimResult(ClaimOutcome.OFFLINE, 0L, 0, 0L);
        }
        return claim(player.getUniqueId(), notifyWhenEmpty);
    }

    public ClaimResult claim(UUID playerId, boolean notifyWhenEmpty) {
        if (playerId == null || !server.isOnline(playerId)) {
            return new ClaimResult(ClaimOutcome.OFFLINE, 0L, 0, 0L);
        }
        if (!server.isAlive(playerId)) {
            if (notifyWhenEmpty) {
                sendToPlayer(playerId, "player.claim-player-dead");
                playSoundToPlayer(playerId, Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
            }
            return new ClaimResult(ClaimOutcome.PLAYER_DEAD, 0L, 0, 0L);
        }
        if (!ledger.claimReview(playerId).isEmpty()) {
            if (notifyWhenEmpty) {
                sendToPlayer(playerId, "player.claim-frozen");
                playSoundToPlayer(playerId, Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
            }
            return new ClaimResult(ClaimOutcome.FROZEN, 0L, 0, 0L);
        }
        if (ledger.isCorrupt()) {
            if (notifyWhenEmpty) {
                sendToPlayer(playerId, "player.claim-corrupt");
            }
            return new ClaimResult(ClaimOutcome.CORRUPT, 0L, 0, 0L);
        }

        LedgerStore.DeliveryReadResult read = ledger.readPendingDeliveries(playerId);
        if (read.corrupt()) {
            if (!ledger.setClaimReview(playerId, "CLAIM_DATA_CORRUPT")) {
                server.logSevere("Corrupt pending delivery data could not be marked for review: " + playerId, null);
            }
            sendToPlayer(playerId, "player.claim-corrupt");
            return new ClaimResult(ClaimOutcome.CORRUPT, 0L, 0, 0L);
        }
        List<ItemStack> pending = read.items();
        if (pending.isEmpty()) {
            if (notifyWhenEmpty) {
                sendToPlayer(playerId, "player.claim-empty");
            }
            return new ClaimResult(ClaimOutcome.EMPTY, 0L, 0, 0L);
        }

        // Persist a claim intent before any inventory changes.
        if (!ledger.setClaimReview(playerId, "CLAIM_PENDING")) {
            sendToPlayer(playerId, "player.claim-persistence-frozen");
            return new ClaimResult(ClaimOutcome.PERSISTENCE_FAILED, 0L, pending.size(), 0L);
        }

        ServerBridge.ItemDeliveryOutcome outcome = server.deliverItems(playerId, pending);
        if (!outcome.online()) {
            if (!ledger.resolveClaimReview(playerId, false)) {
                sendToPlayer(playerId, "player.claim-persistence-frozen");
                return new ClaimResult(ClaimOutcome.PERSISTENCE_FAILED, 0L, pending.size(), 0L);
            }
            return new ClaimResult(ClaimOutcome.OFFLINE, 0L, pending.size(), 0L);
        }
        if (outcome.dead()) {
            if (!ledger.resolveClaimReview(playerId, false)) {
                sendToPlayer(playerId, "player.claim-persistence-frozen");
                return new ClaimResult(ClaimOutcome.PERSISTENCE_FAILED, 0L, pending.size(), 0L);
            }
            if (notifyWhenEmpty) {
                sendToPlayer(playerId, "player.claim-player-dead");
                playSoundToPlayer(playerId, Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
            }
            return new ClaimResult(ClaimOutcome.PLAYER_DEAD, 0L, pending.size(), 0L);
        }
        if (outcome.insufficientSpace() && outcome.deliveredAmount() == 0L) {
            if (!ledger.resolveClaimReview(playerId, false)) {
                sendToPlayer(playerId, "player.claim-persistence-frozen");
                return new ClaimResult(ClaimOutcome.PERSISTENCE_FAILED, 0L, pending.size(), outcome.missingSlots());
            }
            sendToPlayer(playerId, "player.claim-inventory-full",
                    Placeholder.unparsed("slots", String.valueOf(Math.max(1L, outcome.missingSlots()))));
            playSoundToPlayer(playerId, Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
            return new ClaimResult(ClaimOutcome.INVENTORY_FULL, 0L, pending.size(), outcome.missingSlots());
        }

        List<ItemStack> remaining = outcome.remaining();
        if (!ledger.finalizeClaim(playerId, remaining, read.rawStored())) {
            sendToPlayer(playerId, "player.claim-persistence-frozen");
            return new ClaimResult(ClaimOutcome.PERSISTENCE_FAILED, outcome.deliveredAmount(), remaining.size(), 0L);
        }
        if (outcome.deliveredAmount() > 0L) {
            sendToPlayer(playerId, "player.claim-delivered",
                    Placeholder.unparsed("count", String.valueOf(outcome.deliveredAmount())));
            playSoundToPlayer(playerId, Sound.ENTITY_ITEM_PICKUP, 0.8f, 1.1f);
        }
        if (!remaining.isEmpty()) {
            sendToPlayer(playerId, "player.claim-partial-remaining");
            return new ClaimResult(ClaimOutcome.PARTIAL, outcome.deliveredAmount(), remaining.size(), 0L);
        }
        return new ClaimResult(ClaimOutcome.DELIVERED, outcome.deliveredAmount(), 0, 0L);
    }

    // -------------------------------------------------------------------------
    // Persistence & startup recovery
    // -------------------------------------------------------------------------

    private void logCorruptDeliveryHintIfNeeded(UUID playerId, String playerLabel) {
        if (playerId == null) return;
        LedgerStore.DeliveryReadResult read = ledger.readPendingDeliveries(playerId);
        if (read.corrupt()) {
            String recoveryHint = ledger.hasClaimReview(playerId)
                    ? "Repair pending-delivery." + playerId + " in ledger.yml or run /clasherbid claim-review "
                            + playerLabel + " delivered before running /clasherbid settlement paid."
                    : "Repair pending-delivery." + playerId + " in ledger.yml before running /clasherbid settlement paid.";
            server.logSevere("Cannot queue delivery for " + playerLabel + " (" + playerId
                    + "): pending-delivery data in ledger.yml is corrupt. " + recoveryHint, null);
        }
    }

    private void sendToPlayer(UUID playerId, String key, TagResolver... resolvers) {
        if (playerId == null) return;
        Component rendered = messages.render(key, resolvers);
        if (!Component.empty().equals(rendered)) {
            server.sendMessage(playerId, rendered);
        }
    }

    private void playSoundToPlayer(UUID playerId, Sound sound, float volume, float pitch) {
        if (playerId == null || sound == null || !config.soundsEnabled()) return;
        server.sendSound(playerId, sound, volume, pitch);
    }

    private String auctionTransactionId() {
        if (auctionId == null) auctionId = UUID.randomUUID();
        return auctionId.toString();
    }

    private UUID payoutAccount() {
        String configured = config.payoutPlayer();
        if (configured.isBlank()) return seller;
        UUID resolved = server.resolveKnownPlayerId(configured);
        if (resolved == null) {
            server.logSevere("Configured payout-player is unknown or uncached on this server: " + configured, null);
            return null;
        }
        return resolved;
    }

    private void resetInMemory() {
        active = false;
        auctionId = null;
        item = null;
        seller = null;
        sellerName = "";
        bidder = null;
        bidderName = "";
        currentBid = 0.0;
        escrow = 0.0;
        endsAt = 0L;
        lastBidAt = 0L;
        lastAlertedSecond = Long.MAX_VALUE;
        antiSnipeCount = 0;
        payoutRetryCount = 0;
        settlementReview = "";
        pendingBidder = null;
        pendingBidTransactionId = null;
        pendingBidderName = "";
        pendingBidAmount = 0.0;
        pendingRefundPlayer = null;
        pendingRefundAmount = 0.0;
        bidHistory.clear();
    }

    private boolean clear() {
        StateBackup backup = captureStateBackup();
        resetInMemory();
        if (!persist()) {
            restoreStateBackup(backup);
            server.logSevere("Delivery queued but auction clear failed; original settlement state restored for admin review.", null);
            return false;
        }
        cancelTimer();
        return true;
    }

    public void load() {
        load(legacyPlugin != null ? legacyPlugin.getConfig() : null);
    }

    public void load(FileConfiguration legacyPluginConfig) {
        cancelTimer();
        resetInMemory();
        recoveryBlocked = false;

        history.load();
        ledger.load(legacyPluginConfig);

        AuctionStateStore.LoadOutcome loaded = stateStore.load();
        this.recoveryBlocked = loaded.recoveryBlocked();
        AuctionStateStore.AuctionState state = loaded.state();

        if (!state.active()) {
            if (this.recoveryBlocked) {
                this.settlementReview = state.settlementReview();
            }
            return;
        }

        this.active = true;
        this.auctionId = state.auctionId();
        this.item = state.item();
        this.seller = state.seller();
        this.sellerName = state.sellerName();
        this.bidder = state.bidder();
        this.bidderName = state.bidderName();
        this.currentBid = state.currentBid();
        this.escrow = state.escrow();
        this.endsAt = state.endsAt();
        this.lastBidAt = state.lastBidAt();
        this.lastAlertedSecond = state.lastAlertedSecond();
        this.antiSnipeCount = state.antiSnipeCount();
        this.payoutRetryCount = state.payoutRetryCount();
        this.settlementReview = state.settlementReview();
        this.pendingBidder = state.pendingBidder();
        this.pendingBidTransactionId = state.pendingBidTransactionId();
        this.pendingBidderName = state.pendingBidderName();
        this.pendingBidAmount = state.pendingBidAmount();
        this.pendingRefundPlayer = state.pendingRefundPlayer();
        this.pendingRefundAmount = state.pendingRefundAmount();
        this.bidHistory.clear();
        this.bidHistory.addAll(state.recentBids());

        if (recoveryBlocked) {
            server.logSevere("Auction recovery blocked due to corrupt or invalid state: " + settlementReview, null);
            return;
        }

        if ("PAYOUT_RETRY".equals(settlementReview)) {
            if (endsAt <= server.nowMillis()) {
                finish();
            } else {
                schedule();
            }
        } else if (!settlementReview.isEmpty()) {
            server.logSevere("Auction settlement frozen for admin review: " + settlementReview
                    + ". Do NOT manually retry payout until economy balances are checked.", null);
        } else if (endsAt <= server.nowMillis()) {
            finish();
        } else {
            schedule();
        }
    }

    public void shutdown() {
        cancelTimer();
        // Never overwrite the original file when startup detected an invalid active auction.
        if (!recoveryBlocked && !stateStore.isWriteBlocked()) {
            persist();
        }
    }

    private boolean persist() {
        if (recoveryBlocked) return false;
        AuctionStateStore.AuctionState state = new AuctionStateStore.AuctionState(
                active,
                auctionId,
                item,
                seller,
                sellerName,
                bidder,
                bidderName,
                currentBid,
                escrow,
                endsAt,
                lastBidAt,
                lastAlertedSecond,
                antiSnipeCount,
                payoutRetryCount,
                settlementReview,
                pendingBidder,
                pendingBidTransactionId,
                pendingBidderName,
                pendingBidAmount,
                pendingRefundPlayer,
                pendingRefundAmount,
                List.copyOf(bidHistory)
        );
        return stateStore.save(state);
    }

    private record StateBackup(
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
    ) {}

    private StateBackup captureStateBackup() {
        return new StateBackup(
                active,
                auctionId,
                item == null ? null : item.clone(),
                seller,
                sellerName,
                bidder,
                bidderName,
                currentBid,
                escrow,
                endsAt,
                lastBidAt,
                lastAlertedSecond,
                antiSnipeCount,
                payoutRetryCount,
                settlementReview,
                pendingBidder,
                pendingBidTransactionId,
                pendingBidderName,
                pendingBidAmount,
                pendingRefundPlayer,
                pendingRefundAmount,
                List.copyOf(bidHistory)
        );
    }

    private void restoreStateBackup(StateBackup backup) {
        this.active = backup.active();
        this.auctionId = backup.auctionId();
        this.item = backup.item() == null ? null : backup.item().clone();
        this.seller = backup.seller();
        this.sellerName = backup.sellerName();
        this.bidder = backup.bidder();
        this.bidderName = backup.bidderName();
        this.currentBid = backup.currentBid();
        this.escrow = backup.escrow();
        this.endsAt = backup.endsAt();
        this.lastBidAt = backup.lastBidAt();
        this.lastAlertedSecond = backup.lastAlertedSecond();
        this.antiSnipeCount = backup.antiSnipeCount();
        this.payoutRetryCount = backup.payoutRetryCount();
        this.settlementReview = backup.settlementReview();
        this.pendingBidder = backup.pendingBidder();
        this.pendingBidTransactionId = backup.pendingBidTransactionId();
        this.pendingBidderName = backup.pendingBidderName();
        this.pendingBidAmount = backup.pendingBidAmount();
        this.pendingRefundPlayer = backup.pendingRefundPlayer();
        this.pendingRefundAmount = backup.pendingRefundAmount();
        this.bidHistory.clear();
        this.bidHistory.addAll(backup.recentBids());
    }
}

package network.clasherbid.command;

import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import network.clasherbid.auction.AuctionManager;
import network.clasherbid.auction.AuctionSnapshot;
import network.clasherbid.auction.CancelResult;
import network.clasherbid.auction.EconomyGateway;
import network.clasherbid.auction.ServerBridge;
import network.clasherbid.config.MessageService;
import network.clasherbid.util.FormatUtil;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Administrator command handler (/clasherbid) for starting, inspecting, reloading,
 * and manually reconciling crash-safe auction transactions.
 */
public final class AdminCommand implements CommandExecutor, TabCompleter {
    private static final List<String> SUBCOMMANDS = List.of(
            "start", "cancel", "status", "history", "reload",
            "recover", "claim-review", "refund-review", "bid-review",
            "settlement", "start-review", "retry", "help"
    );

    private final ServerBridge server;
    private final EconomyGateway economy;
    private final MessageService messages;
    private final AuctionManager auctions;
    private final Runnable reloadAction;

    public AdminCommand(
            ServerBridge server,
            EconomyGateway economy,
            MessageService messages,
            AuctionManager auctions,
            Runnable reloadAction
    ) {
        this.server = Objects.requireNonNull(server, "server");
        this.economy = Objects.requireNonNull(economy, "economy");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.auctions = Objects.requireNonNull(auctions, "auctions");
        this.reloadAction = Objects.requireNonNull(reloadAction, "reloadAction");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("clasherbid.admin")) {
            messages.send(sender, "player.no-permission");
            return true;
        }
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            sendHelp(sender);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "reload" -> {
                reloadAction.run();
                messages.send(sender, "admin.reload-success");
                return true;
            }
            case "start" -> {
                handleStart(sender, args);
                return true;
            }
            case "cancel" -> {
                handleCancel(sender);
                return true;
            }
            case "status" -> {
                handleStatus(sender);
                return true;
            }
            case "history" -> {
                handleHistory(sender);
                return true;
            }
            case "retry" -> {
                if (auctions.retrySettlement()) {
                    messages.send(sender, "admin.retry-scheduled");
                } else {
                    messages.send(sender, "admin.retry-none");
                }
                return true;
            }
            case "settlement" -> {
                handleSettlement(sender, args);
                return true;
            }
            case "bid-review" -> {
                handleBidReview(sender, args);
                return true;
            }
            case "start-review" -> {
                handleStartReview(sender, args);
                return true;
            }
            case "recover" -> {
                handleRecover(sender, args);
                return true;
            }
            case "refund-review" -> {
                handleRefundReview(sender, args);
                return true;
            }
            case "claim-review" -> {
                handleClaimReview(sender, args);
                return true;
            }
            default -> {
                sendHelp(sender);
                return true;
            }
        }
    }

    private void handleStart(CommandSender sender, String[] args) {
        if (args.length != 3) {
            messages.send(sender, "admin.start-usage");
            return;
        }
        if (auctions.isRecoveryBlocked()) {
            messages.send(sender, "admin.start-recovery-blocked");
            return;
        }
        if (!(sender instanceof Player player)) {
            messages.send(sender, "admin.start-players-only");
            return;
        }
        long minutes;
        try {
            minutes = Long.parseLong(args[1]);
        } catch (NumberFormatException ex) {
            messages.send(sender, "admin.start-invalid-duration");
            return;
        }
        var parsedPrice = FormatUtil.parseAmount(args[2]);
        if (minutes < 1 || minutes > 120 || parsedPrice.isEmpty()) {
            messages.send(sender, "admin.start-invalid-args");
            return;
        }
        double price = parsedPrice.getAsDouble();
        ItemStack held = player.getInventory().getItemInMainHand();
        if (held.getType().isAir()) {
            messages.send(sender, "admin.start-hold-item");
            return;
        }
        if (auctions.start(player, held.clone(), price, minutes * 60L)) {
            player.getInventory().setItemInMainHand(null);
            if (auctions.completeStart()) {
                messages.send(sender, "admin.start-success",
                        Placeholder.unparsed("item", auctions.auctionItemName()),
                        Placeholder.unparsed("time", FormatUtil.formatDuration(minutes * 60L)),
                        Placeholder.unparsed("price", economy.format(price))
                );
            } else {
                messages.send(sender, "admin.start-frozen");
            }
        } else {
            messages.send(sender, "admin.start-failed");
        }
    }

    private void handleCancel(CommandSender sender) {
        CancelResult result = auctions.cancel();
        switch (result.outcome()) {
            case NOT_ACTIVE -> messages.send(sender, "admin.cancel-no-auction");
            case ALREADY_FROZEN -> messages.send(sender, "admin.cancel-already-frozen");
            case CANCELLED_CLEANLY -> messages.send(sender, "admin.cancel-success");
            case CANCELLED_WITH_QUEUED_REFUND -> messages.send(sender, "admin.cancel-queued-refund",
                    Placeholder.unparsed("amount", economy.format(result.refundAmount())));
            case FROZEN_FOR_RECOVERY -> messages.send(sender, "admin.cancel-frozen");
            case PERSISTENCE_FAILED -> messages.send(sender, "admin.cancel-failed");
        }
    }

    private void handleStatus(CommandSender sender) {
        AuctionSnapshot snap = auctions.snapshot();
        messages.send(sender, "admin.status-header");
        if (!snap.active()) {
            if (snap.recoveryBlocked()) {
                messages.send(sender, "admin.status-corrupt");
            } else {
                messages.send(sender, "admin.status-none");
            }
        } else {
            String priceLabel = snap.highestBidder() == null ? "Opening Price" : "Current Bid";
            String top = snap.highestBidderName().isBlank() ? "None" : snap.highestBidderName();
            String review = snap.settlementReview().isEmpty() ? "None" : snap.settlementReview();
            messages.send(sender, "admin.status-item-line",
                    Placeholder.unparsed("item", snap.itemName()),
                    Placeholder.unparsed("seller", snap.sellerName())
            );
            messages.send(sender, "admin.status-bid-line",
                    Placeholder.unparsed("price_label", priceLabel),
                    Placeholder.unparsed("price", economy.format(snap.currentBid())),
                    Placeholder.unparsed("top", top),
                    Placeholder.unparsed("escrow", economy.format(snap.escrow()))
            );
            messages.send(sender, "admin.status-time-line",
                    Placeholder.unparsed("time", FormatUtil.formatDuration(snap.secondsLeft())),
                    Placeholder.unparsed("review", review)
            );
        }

        int pendingRefunds = auctions.pendingRefundPlayers().size();
        int refundReviews = auctions.refundReviewPlayers().size();
        int claimReviews = auctions.claimReviewPlayers().size();
        if (pendingRefunds > 0 || refundReviews > 0 || claimReviews > 0) {
            messages.send(sender, "admin.status-alerts-line",
                    Placeholder.unparsed("pending_refunds", String.valueOf(pendingRefunds)),
                    Placeholder.unparsed("refund_reviews", String.valueOf(refundReviews)),
                    Placeholder.unparsed("claim_reviews", String.valueOf(claimReviews))
            );
        }
    }

    private void handleHistory(CommandSender sender) {
        List<String> entries = auctions.auctionHistory();
        messages.send(sender, "admin.history-header",
                Placeholder.unparsed("count", String.valueOf(entries.size())));
        if (entries.isEmpty()) {
            messages.send(sender, "admin.history-empty");
        } else {
            entries.stream().limit(25).forEach(entry ->
                    messages.send(sender, "admin.history-entry",
                            Placeholder.unparsed("entry", entry)));
        }
    }

    private void handleSettlement(CommandSender sender, String[] args) {
        if (args.length == 1) {
            AuctionSnapshot snap = auctions.snapshot();
            if (snap.recoveryBlocked() && snap.settlementReview().isEmpty()) {
                messages.send(sender, "admin.settlement-corrupt");
            } else if (snap.settlementReview().isEmpty()) {
                messages.send(sender, "admin.settlement-none");
            } else {
                messages.send(sender, "admin.settlement-inspect",
                        Placeholder.unparsed("review", snap.settlementReview()),
                        Placeholder.unparsed("item", snap.itemName()),
                        Placeholder.unparsed("winner", snap.highestBidderName().isBlank() ? "None" : snap.highestBidderName()),
                        Placeholder.unparsed("amount", economy.format(snap.currentBid())),
                        Placeholder.unparsed("pending_bid", snap.pendingBidInfo().isEmpty() ? "None" : snap.pendingBidInfo())
                );
                messages.send(sender, "admin.settlement-hint",
                        Placeholder.unparsed("hint", settlementHintFor(snap)));
            }
            return;
        }
        if (args.length == 2) {
            if (args[1].equalsIgnoreCase("paid")) {
                if (auctions.resolveSettlementPaid()) {
                    messages.send(sender, "admin.settlement-paid-ok");
                } else {
                    messages.send(sender, "admin.settlement-resolve-fail");
                }
                return;
            }
            if (args[1].equalsIgnoreCase("unpaid")) {
                if (auctions.resolveSettlementUnpaid()) {
                    messages.send(sender, "admin.settlement-unpaid-ok");
                } else {
                    messages.send(sender, "admin.settlement-resolve-fail");
                }
                return;
            }
        }
        messages.send(sender, "admin.settlement-usage");
    }

    private static String settlementHintFor(AuctionSnapshot snap) {
        if (snap.recoveryBlocked()) {
            return "File-level repair of active-auction.yml is required; commands are disabled.";
        }
        return switch (snap.settlementReview()) {
            case "START_PENDING" ->
                    "Verify whether the held item was removed, then run /clasherbid start-review <removed|held>.";
            case "BID_PENDING" ->
                    "Check bidder balance in Vault, then run /clasherbid bid-review <paid|unpaid>.";
            case "BID_PENDING_ACCEPTED" ->
                    "Bid was already withdrawn; run /clasherbid bid-review paid to finalize.";
            case "CANCEL_PENDING" ->
                    "Run /clasherbid settlement unpaid to complete cancellation refund and item return.";
            case "PAYOUT_ACCOUNT_INVALID" ->
                    "Fix payout-player in config.yml, /clasherbid reload, then run /clasherbid retry (or settlement unpaid).";
            case "PAYOUT_RETRY" ->
                    "Automatic payout retry is scheduled; wait for retry or run /clasherbid settlement unpaid.";
            case "PAYOUT_FAILED" ->
                    "Check seller balance, then run /clasherbid retry or /clasherbid settlement <paid|unpaid>.";
            case "PAYOUT_PENDING" ->
                    "Check seller balance in Vault, then run /clasherbid settlement <paid|unpaid>.";
            case "PAYOUT_COMPLETED", "DELIVERY_PENDING", "SETTLEMENT_PAID_PENDING" ->
                    "Check ledger.yml for any corrupt claim data, then run /clasherbid settlement paid.";
            case "SETTLEMENT_UNPAID_PENDING" ->
                    "Run /clasherbid settlement unpaid to complete item return and refund queueing.";
            default ->
                    "Verify balances and item delivery, then run /clasherbid settlement <paid|unpaid>.";
        };
    }

    private void handleBidReview(CommandSender sender, String[] args) {
        if (args.length != 2) {
            messages.send(sender, "admin.bid-review-usage");
            return;
        }
        if (args[1].equalsIgnoreCase("paid")) {
            if (auctions.resolveBidReview(true)) {
                messages.send(sender, "admin.bid-review-paid-ok");
            } else {
                messages.send(sender, "admin.bid-review-fail");
            }
        } else if (args[1].equalsIgnoreCase("unpaid")) {
            if (auctions.resolveBidReview(false)) {
                messages.send(sender, "admin.bid-review-unpaid-ok");
            } else {
                messages.send(sender, "admin.bid-review-fail");
            }
        } else {
            messages.send(sender, "admin.bid-review-usage");
        }
    }

    private void handleStartReview(CommandSender sender, String[] args) {
        if (args.length != 2) {
            messages.send(sender, "admin.start-review-usage");
            return;
        }
        String choice = args[1].toLowerCase(Locale.ROOT);
        if (choice.equals("removed") || choice.equals("item-removed")) {
            if (auctions.resolveStartReview(true)) {
                messages.send(sender, "admin.start-review-removed-ok");
            } else {
                messages.send(sender, "admin.start-review-fail");
            }
        } else if (choice.equals("held") || choice.equals("item-still-held")) {
            if (auctions.resolveStartReview(false)) {
                messages.send(sender, "admin.start-review-held-ok");
            } else {
                messages.send(sender, "admin.start-review-fail");
            }
        } else {
            messages.send(sender, "admin.start-review-usage");
        }
    }

    private void handleRecover(CommandSender sender, String[] args) {
        if (args.length != 2) {
            messages.send(sender, "admin.recover-usage");
            return;
        }
        UUID targetId = resolveKnownPlayerId(sender, args[1]);
        if (targetId == null) return;

        double amount = auctions.pendingRefund(targetId);
        String review = auctions.refundReview(targetId);
        String playerName = server.resolvePlayerName(targetId);
        if (amount <= 0.0) {
            messages.send(sender, "admin.recover-none",
                    Placeholder.unparsed("player", playerName));
        } else if (!review.isEmpty()) {
            messages.send(sender, "admin.recover-frozen",
                    Placeholder.unparsed("player", playerName),
                    Placeholder.unparsed("review", review));
        } else if (auctions.recoverRefund(targetId)) {
            messages.send(sender, "admin.recover-ok",
                    Placeholder.unparsed("amount", economy.format(amount)),
                    Placeholder.unparsed("player", playerName));
        } else {
            messages.send(sender, "admin.recover-fail",
                    Placeholder.unparsed("player", playerName));
        }
    }

    private void handleRefundReview(CommandSender sender, String[] args) {
        if (args.length != 3) {
            messages.send(sender, "admin.refund-review-usage");
            return;
        }
        UUID targetId = resolveKnownPlayerId(sender, args[1]);
        if (targetId == null) return;

        if (args[2].equalsIgnoreCase("paid")) {
            if (auctions.resolveRefundReview(targetId, true)) {
                messages.send(sender, "admin.refund-review-paid-ok");
            } else {
                messages.send(sender, "admin.refund-review-fail");
            }
        } else if (args[2].equalsIgnoreCase("unpaid")) {
            if (auctions.resolveRefundReview(targetId, false)) {
                messages.send(sender, "admin.refund-review-unpaid-ok");
            } else {
                messages.send(sender, "admin.refund-review-fail");
            }
        } else {
            messages.send(sender, "admin.refund-review-usage");
        }
    }

    private void handleClaimReview(CommandSender sender, String[] args) {
        if (args.length != 3) {
            messages.send(sender, "admin.claim-review-usage");
            return;
        }
        UUID targetId = resolveKnownPlayerId(sender, args[1]);
        if (targetId == null) return;

        if (args[2].equalsIgnoreCase("delivered")) {
            if (auctions.resolveClaimReview(targetId, true)) {
                messages.send(sender, "admin.claim-review-delivered-ok");
            } else {
                messages.send(sender, "admin.claim-review-fail");
            }
        } else if (args[2].equalsIgnoreCase("undelivered")) {
            if (auctions.resolveClaimReview(targetId, false)) {
                messages.send(sender, "admin.claim-review-undelivered-ok");
            } else {
                messages.send(sender, "admin.claim-review-fail");
            }
        } else {
            messages.send(sender, "admin.claim-review-usage");
        }
    }

    private UUID resolveKnownPlayerId(CommandSender sender, String name) {
        UUID targetId = server.resolveKnownPlayerId(name);
        if (targetId == null) {
            messages.send(sender, "admin.unknown-player");
            return null;
        }
        return targetId;
    }

    private void sendHelp(CommandSender sender) {
        messages.send(sender, "admin.help-header");
        sendHelpLine(sender, "/clasherbid start <minutes> <price>", "Start auction with held item");
        sendHelpLine(sender, "/clasherbid cancel", "Cancel active auction and return escrow/item");
        sendHelpLine(sender, "/clasherbid status", "Inspect active auction, escrow & ledger alerts");
        sendHelpLine(sender, "/clasherbid history", "Show recent 25 recorded auctions");
        sendHelpLine(sender, "/clasherbid reload", "Reload config.yml and messages.yml");
        sendHelpLine(sender, "/clasherbid recover <player>", "Retry an eligible recorded refund");
        sendHelpLine(sender, "/clasherbid retry", "Retry settlement after fixing payout-player or outage");
        sendHelpLine(sender, "/clasherbid settlement [paid|unpaid]", "Inspect or resolve frozen settlement");
        sendHelpLine(sender, "/clasherbid bid-review <paid|unpaid>", "Resolve interrupted bid");
        sendHelpLine(sender, "/clasherbid refund-review <player> <paid|unpaid>", "Resolve uncertain refund");
        sendHelpLine(sender, "/clasherbid claim-review <player> <delivered|undelivered>", "Resolve interrupted claim");
        sendHelpLine(sender, "/clasherbid start-review <removed|held>", "Resolve interrupted start");
    }

    private void sendHelpLine(CommandSender sender, String commandText, String description) {
        messages.send(sender, "admin.help-line",
                Placeholder.unparsed("command", commandText),
                Placeholder.unparsed("description", description));
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (!sender.hasPermission("clasherbid.admin")) return List.of();
        if (args.length == 1) {
            return filterPrefix(SUBCOMMANDS, args[0]);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2) {
            return switch (sub) {
                case "start" -> filterPrefix(List.of("1", "5", "10", "15", "30", "60", "120"), args[1]);
                case "settlement", "bid-review" -> filterPrefix(List.of("paid", "unpaid"), args[1]);
                case "start-review" -> filterPrefix(List.of("removed", "held", "item-removed", "item-still-held"), args[1]);
                case "recover" -> filterPrefix(playerSuggestions(auctions.pendingRefundPlayers()), args[1]);
                case "refund-review" -> filterPrefix(playerSuggestions(auctions.refundReviewPlayers()), args[1]);
                case "claim-review" -> filterPrefix(playerSuggestions(auctions.claimReviewPlayers()), args[1]);
                default -> List.of();
            };
        }
        if (args.length == 3) {
            return switch (sub) {
                case "start" -> filterPrefix(List.of("100", "500", "1000", "5000", "10000"), args[2]);
                case "refund-review" -> filterPrefix(List.of("paid", "unpaid"), args[2]);
                case "claim-review" -> filterPrefix(List.of("delivered", "undelivered"), args[2]);
                default -> List.of();
            };
        }
        return List.of();
    }

    private List<String> playerSuggestions(Set<UUID> ledgerUuids) {
        Set<String> names = new LinkedHashSet<>();
        for (UUID id : ledgerUuids) {
            String name = server.resolvePlayerName(id);
            if (name != null && !name.isBlank()) {
                names.add(name);
            }
        }
        for (Player online : server.onlinePlayers()) {
            names.add(online.getName());
        }
        return List.copyOf(names);
    }

    private static List<String> filterPrefix(List<String> options, String rawPrefix) {
        String prefix = rawPrefix.toLowerCase(Locale.ROOT);
        return options.stream()
                .filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix))
                .toList();
    }
}

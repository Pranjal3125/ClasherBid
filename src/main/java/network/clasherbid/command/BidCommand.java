package network.clasherbid.command;

import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import network.clasherbid.auction.AuctionManager;
import network.clasherbid.auction.AuctionSnapshot;
import network.clasherbid.auction.BidRejectionReason;
import network.clasherbid.auction.EconomyGateway;
import network.clasherbid.config.MessageService;
import network.clasherbid.gui.AuctionGui;
import network.clasherbid.util.FormatUtil;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * Player-facing /bid (and /auction) command handler with subcommands and direct-bid shortcut.
 */
public final class BidCommand implements CommandExecutor, TabCompleter {
    private final EconomyGateway economy;
    private final MessageService messages;
    private final AuctionManager auctions;
    private final AuctionGui gui;

    public BidCommand(EconomyGateway economy, MessageService messages, AuctionManager auctions, AuctionGui gui) {
        this.economy = Objects.requireNonNull(economy, "economy");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.auctions = Objects.requireNonNull(auctions, "auctions");
        this.gui = Objects.requireNonNull(gui, "gui");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("clasherbid.bid")) {
            messages.send(sender, "player.no-permission");
            return true;
        }
        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                messages.send(sender, "player.players-only");
                return true;
            }
            gui.open(player);
            return true;
        }

        if (sender instanceof Player player) {
            gui.cancelCustomBidSession(player.getUniqueId());
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "claim" -> {
                if (args.length != 1) {
                    messages.send(sender, "player.unknown-subcommand", Placeholder.unparsed("label", label));
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    messages.send(sender, "player.players-only");
                    return true;
                }
                auctions.claim(player, true);
                return true;
            }
            case "history" -> {
                if (args.length != 1) {
                    messages.send(sender, "player.unknown-subcommand", Placeholder.unparsed("label", label));
                    return true;
                }
                if (sender instanceof Player player) {
                    gui.openHistory(player);
                } else {
                    List<String> entries = auctions.auctionHistory();
                    messages.send(sender, "admin.history-header",
                            Placeholder.unparsed("count", String.valueOf(entries.size())));
                    if (entries.isEmpty()) {
                        messages.send(sender, "admin.history-empty");
                    } else {
                        for (String entry : entries) {
                            messages.send(sender, "admin.history-entry",
                                    Placeholder.unparsed("entry", entry));
                        }
                    }
                }
                return true;
            }
            case "status" -> {
                if (args.length != 1) {
                    messages.send(sender, "player.unknown-subcommand", Placeholder.unparsed("label", label));
                    return true;
                }
                sendStatus(sender);
                return true;
            }
            case "help" -> {
                if (args.length != 1) {
                    messages.send(sender, "player.unknown-subcommand", Placeholder.unparsed("label", label));
                    return true;
                }
                sendHelp(sender, label);
                return true;
            }
            default -> {
                if (args.length != 1) {
                    messages.send(sender, "player.unknown-subcommand", Placeholder.unparsed("label", label));
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    messages.send(sender, "player.players-only");
                    return true;
                }
                OptionalDouble parsed = FormatUtil.parseAmount(args[0]);
                if (parsed.isEmpty()) {
                    messages.send(sender, "player.unknown-subcommand", Placeholder.unparsed("label", label));
                    return true;
                }
                double amount = parsed.getAsDouble();
                BidRejectionReason reason = auctions.validateBidEligibility(player.getUniqueId(), amount);
                if (reason != BidRejectionReason.NONE) {
                    sender.sendMessage(auctions.renderRejectionMessage(reason));
                    gui.playDenySound(player);
                    return true;
                }
                gui.openConfirm(player, amount);
                return true;
            }
        }
    }

    private void sendStatus(CommandSender sender) {
        AuctionSnapshot snap = auctions.snapshot();
        if (!snap.active()) {
            if (snap.recoveryBlocked()) {
                messages.send(sender, "player.auction-frozen");
            } else {
                messages.send(sender, "player.no-active-auction");
            }
            return;
        }
        String top = snap.highestBidderName().isBlank() ? "None" : snap.highestBidderName();
        if (snap.isFrozen()) {
            String review = snap.settlementReview().isEmpty() ? "RECOVERY_BLOCKED" : snap.settlementReview();
            messages.send(sender, "player.status-frozen",
                    Placeholder.unparsed("item", snap.itemName()),
                    Placeholder.unparsed("review", review),
                    Placeholder.unparsed("price", economy.format(snap.currentBid())),
                    Placeholder.unparsed("top", top)
            );
            return;
        }
        String priceLabel = snap.highestBidder() == null ? "Opening" : "Current Bid";
        messages.send(sender, "player.status-active",
                Placeholder.unparsed("item", snap.itemName()),
                Placeholder.unparsed("price_label", priceLabel),
                Placeholder.unparsed("price", economy.format(snap.currentBid())),
                Placeholder.unparsed("top", top),
                Placeholder.unparsed("time", FormatUtil.formatDuration(snap.secondsLeft()))
        );
    }

    private void sendHelp(CommandSender sender, String label) {
        messages.send(sender, "player.help-header");
        sendHelpLine(sender, "/" + label, "Open the live auction GUI");
        sendHelpLine(sender, "/" + label + " <amount>", "Bid a specific amount (supports 1.5k, 2m)");
        sendHelpLine(sender, "/" + label + " claim", "Claim pending won or returned items");
        sendHelpLine(sender, "/" + label + " history", "View recent completed auctions");
        sendHelpLine(sender, "/" + label + " status", "Show current auction summary");
        sendHelpLine(sender, "/" + label + " help", "Show this help message");
    }

    private void sendHelpLine(CommandSender sender, String commandText, String description) {
        messages.send(sender, "player.help-line",
                Placeholder.unparsed("command", commandText),
                Placeholder.unparsed("description", description));
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String alias, @NotNull String[] args) {
        if (!sender.hasPermission("clasherbid.bid")) return List.of();
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> suggestions = new ArrayList<>(List.of("claim", "history", "status", "help"));
            AuctionSnapshot snap = auctions.snapshot();
            if (snap.active() && !snap.isFrozen()) {
                double nextMin = snap.nextMinimum();
                double maxBid = auctions.maxBidAmount();
                if (Double.isFinite(nextMin) && nextMin > 0.0 && nextMin <= maxBid) {
                    double ceiled = Math.ceil(nextMin);
                    if (ceiled <= maxBid && ceiled < (double) Long.MAX_VALUE) {
                        suggestions.add(String.valueOf((long) ceiled));
                    } else {
                        suggestions.add(BigDecimal.valueOf(nextMin).stripTrailingZeros().toPlainString());
                    }
                }
            }
            return suggestions.stream()
                    .filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .toList();
        }
        return List.of();
    }
}

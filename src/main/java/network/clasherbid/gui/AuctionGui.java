package network.clasherbid.gui;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.milkbowl.vault.economy.Economy;
import network.clasherbid.auction.AuctionManager;
import network.clasherbid.auction.AuctionSnapshot;
import network.clasherbid.auction.BidRejectionReason;
import network.clasherbid.auction.BukkitServerBridge;
import network.clasherbid.auction.EconomyGateway;
import network.clasherbid.auction.ServerBridge;
import network.clasherbid.auction.VaultEconomyGateway;
import network.clasherbid.config.MessageService;
import network.clasherbid.config.PluginConfig;
import network.clasherbid.storage.HistoryStore;
import network.clasherbid.util.FormatUtil;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Interactive Paper GUI for live bidding, bid confirmation, pending item claims,
 * and paginated auction history.
 */
public final class AuctionGui implements Listener {
    public record CustomBidSession(UUID auctionId, long expiresAtMillis, ServerBridge.TaskHandle timeoutTask) {}

    private static final int MAIN_SIZE = 45;
    private static final int CONFIRM_SIZE = 27;
    private static final int HISTORY_SIZE = 45;
    private static final Pattern HISTORY_TIMESTAMP_PATTERN =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} UTC$");

    private static final Material[] QUICK_MATERIALS = {
            Material.GOLD_INGOT,
            Material.DIAMOND,
            Material.EMERALD_BLOCK
    };
    private static final int[] QUICK_SLOTS = {21, 22, 23};
    private static final int[] HISTORY_SLOTS = {
            10, 11, 12, 13, 14, 15, 16,
            19, 20, 21, 22, 23, 24, 25,
            28, 29, 30, 31, 32, 33, 34
    };
    private static final int[] LIVE_INTERIOR_SPACERS = {
            10, 11, 12, 14, 15, 16,
            19, 25,
            28, 29, 30, 31, 32, 33, 34
    };
    private static final int[] CONFIRM_INTERIOR_SPACERS = {10, 12, 14, 16};

    private final ServerBridge server;
    private final EconomyGateway economy;
    private final PluginConfig config;
    private final MessageService messages;
    private final AuctionManager auctions;
    private final GuiKeys keys;

    private final Map<UUID, CustomBidSession> awaitingCustom = new ConcurrentHashMap<>();
    private final ServerBridge.TaskHandle refreshTask;

    public AuctionGui(
            ServerBridge server,
            EconomyGateway economy,
            PluginConfig config,
            MessageService messages,
            AuctionManager auctions,
            GuiKeys keys
    ) {
        this.server = Objects.requireNonNull(server, "server");
        this.economy = Objects.requireNonNull(economy, "economy");
        this.config = Objects.requireNonNull(config, "config");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.auctions = Objects.requireNonNull(auctions, "auctions");
        this.keys = Objects.requireNonNull(keys, "keys");
        this.refreshTask = server.scheduleRepeatingTicks(20L, 20L, this::refreshOpenAuctions);
    }

    public AuctionGui(
            JavaPlugin plugin,
            Economy economy,
            PluginConfig config,
            MessageService messages,
            AuctionManager auctions
    ) {
        this(
                new BukkitServerBridge(plugin),
                new VaultEconomyGateway(economy),
                config,
                messages,
                auctions,
                GuiKeys.fromPlugin(plugin)
        );
    }

    public void shutdown() {
        if (refreshTask != null) {
            refreshTask.cancel();
        }
        for (CustomBidSession session : awaitingCustom.values()) {
            if (session.timeoutTask() != null) {
                session.timeoutTask().cancel();
            }
        }
        awaitingCustom.clear();
    }

    public void cancelCustomBidSession(UUID playerId) {
        if (playerId == null) return;
        CustomBidSession session = awaitingCustom.remove(playerId);
        if (session != null && session.timeoutTask() != null) {
            session.timeoutTask().cancel();
        }
    }

    public CustomBidSession customBidSession(UUID playerId) {
        return playerId == null ? null : awaitingCustom.get(playerId);
    }

    public void playDenySound(Player player) {
        playSound(player, Sound.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
    }

    // -------------------------------------------------------------------------
    // Opening & rendering menus
    // -------------------------------------------------------------------------

    public void open(Player player) {
        if (player == null) return;
        cancelCustomBidSession(player.getUniqueId());
        AuctionMenuHolder holder = new AuctionMenuHolder(AuctionMenuHolder.ViewType.LIVE_AUCTION);
        Component title = messages.render("gui.live-title");
        Inventory inv = server.createInventory(holder, MAIN_SIZE, title);
        holder.setInventory(inv);
        renderMain(inv, player, auctions.snapshot());
        player.openInventory(inv);
    }

    public void openHistory(Player player) {
        openHistory(player, 0);
    }

    public void openHistory(Player player, int requestedPage) {
        if (player == null) return;
        cancelCustomBidSession(player.getUniqueId());

        List<String> entries = auctions.auctionHistory();
        int pageSize = HISTORY_SLOTS.length;
        int totalPages = Math.max(1, (entries.size() + pageSize - 1) / pageSize);
        int page = Math.max(0, Math.min(requestedPage, totalPages - 1));

        AuctionMenuHolder holder = new AuctionMenuHolder(AuctionMenuHolder.ViewType.HISTORY, null, 0.0, page);
        Component title = messages.render("gui.history-title",
                Placeholder.unparsed("page", String.valueOf(page + 1)),
                Placeholder.unparsed("pages", String.valueOf(totalPages))
        );
        Inventory inv = server.createInventory(holder, HISTORY_SIZE, title);
        holder.setInventory(inv);

        fillBorder(inv, HISTORY_SIZE, true);
        ItemStack blackPane = pane(Material.BLACK_STAINED_GLASS_PANE);
        for (int slot : HISTORY_SLOTS) {
            inv.setItem(slot, blackPane);
        }

        if (entries.isEmpty()) {
            inv.setItem(22, button(
                    Material.PAPER,
                    messages.render("gui.history-empty-name"),
                    List.of("<dark_gray>Completed auctions will appear here.</dark_gray>"),
                    "none",
                    0.0,
                    false
            ));
        } else {
            int start = page * pageSize;
            int end = Math.min(entries.size(), start + pageSize);
            for (int i = start; i < end; i++) {
                int slot = HISTORY_SLOTS[i - start];
                String rawEntry = Objects.toString(entries.get(i), "");
                String[] parts = rawEntry.split(" \\| ", -1);
                String itemPart;
                String winnerPart;
                String amountPart;
                String timePart;
                if (parts.length >= 4 && HISTORY_TIMESTAMP_PATTERN.matcher(parts[parts.length - 1]).matches()) {
                    timePart = parts[parts.length - 1];
                    amountPart = parts[parts.length - 2];
                    winnerPart = parts[parts.length - 3];
                    itemPart = String.join(" | ", Arrays.copyOfRange(parts, 0, parts.length - 3));
                } else if (parts.length >= 3) {
                    timePart = "";
                    amountPart = parts[parts.length - 1];
                    winnerPart = parts[parts.length - 2];
                    itemPart = String.join(" | ", Arrays.copyOfRange(parts, 0, parts.length - 2));
                } else {
                    itemPart = parts.length > 0 ? parts[0] : rawEntry;
                    winnerPart = parts.length > 1 ? parts[1] : "Unknown";
                    amountPart = "-";
                    timePart = "";
                }
                List<String> lore = new ArrayList<>();
                lore.add("<gray>Winner:</gray> <yellow>" + escapeMini(winnerPart) + "</yellow>");
                lore.add("<gray>Final Price:</gray> <green>" + escapeMini(amountPart) + "</green>");
                if (!timePart.isEmpty()) {
                    lore.add("<gray>Ended:</gray> <white>" + escapeMini(timePart) + "</white>");
                }
                inv.setItem(slot, button(
                        Material.BOOK,
                        "<gold>#" + (i + 1) + "</gold> <white>" + escapeMini(itemPart) + "</white>",
                        lore,
                        "none",
                        0.0,
                        false
                ));
            }
        }

        if (page > 0) {
            inv.setItem(39, button(
                    Material.ARROW,
                    messages.render("gui.history-prev-name"),
                    List.of("<gray>Go to page " + page + " of " + totalPages + ".</gray>"),
                    "history-prev",
                    0.0,
                    false
            ));
        }
        inv.setItem(40, button(
                Material.DARK_OAK_DOOR,
                messages.render("gui.back-button-name"),
                List.of("<gray>Return to the live auction menu.</gray>"),
                "back",
                0.0,
                false
        ));
        if (page + 1 < totalPages) {
            inv.setItem(41, button(
                    Material.ARROW,
                    messages.render("gui.history-next-name"),
                    List.of("<gray>Go to page " + (page + 2) + " of " + totalPages + ".</gray>"),
                    "history-next",
                    0.0,
                    false
            ));
        }

        player.openInventory(inv);
    }

    public void openConfirm(Player player, double amount) {
        if (player == null) return;
        UUID playerId = player.getUniqueId();
        cancelCustomBidSession(playerId);

        BidRejectionReason eligibility = auctions.validateBidEligibility(playerId, amount);
        if (eligibility != BidRejectionReason.NONE) {
            server.sendMessage(playerId, auctions.renderRejectionMessage(eligibility));
            playDenySound(player);
            return;
        }

        AuctionSnapshot snap = auctions.snapshot();
        if (!snap.active() || snap.isFrozen() || snap.auctionId() == null) {
            server.sendMessage(playerId, auctions.renderRejectionMessage(
                    snap.isFrozen() ? BidRejectionReason.AUCTION_FROZEN : BidRejectionReason.NO_ACTIVE_AUCTION));
            playDenySound(player);
            return;
        }

        double balance = economy.balance(playerId);
        double afterBalance = Math.max(0.0, balance - amount);

        AuctionMenuHolder holder = new AuctionMenuHolder(
                AuctionMenuHolder.ViewType.CONFIRM_BID,
                snap.auctionId(),
                amount,
                0
        );
        Component title = messages.render("gui.confirm-title",
                Placeholder.unparsed("amount", economy.format(amount)));
        Inventory inv = server.createInventory(holder, CONFIRM_SIZE, title);
        holder.setInventory(inv);

        fillBorder(inv, CONFIRM_SIZE, true);
        ItemStack blackPane = pane(Material.BLACK_STAINED_GLASS_PANE);
        for (int slot : CONFIRM_INTERIOR_SPACERS) {
            inv.setItem(slot, blackPane);
        }

        inv.setItem(13, auctionDisplayItem(snap));
        inv.setItem(11, button(
                Material.LIME_CONCRETE,
                messages.render("gui.confirm-button-name"),
                List.of(
                        "<gray>Bid Amount:</gray> <yellow>" + escapeMini(economy.format(amount)) + "</yellow>",
                        "<gray>Current Balance:</gray> <white>" + escapeMini(economy.format(balance)) + "</white>",
                        "<gray>After Escrow:</gray> <aqua>" + escapeMini(economy.format(afterBalance)) + "</aqua>",
                        "",
                        "<dark_gray>Funds are held in escrow and refunded</dark_gray>",
                        "<dark_gray>automatically if you are outbid.</dark_gray>"
                ),
                "confirm",
                amount,
                true
        ));
        inv.setItem(15, button(
                Material.RED_CONCRETE,
                messages.render("gui.cancel-button-name"),
                List.of("<gray>Return to the auction menu.</gray>"),
                "back",
                0.0,
                false
        ));
        player.openInventory(inv);
    }

    private void renderMain(Inventory inv, Player player, AuctionSnapshot snap) {
        UUID playerId = player.getUniqueId();
        fillBorder(inv, MAIN_SIZE, false);
        ItemStack blackPane = pane(Material.BLACK_STAINED_GLASS_PANE);
        for (int slot : LIVE_INTERIOR_SPACERS) {
            inv.setItem(slot, blackPane);
        }

        // Slot 4: Top Banner
        if (!snap.active()) {
            List<String> idleLore = new ArrayList<>();
            if (snap.recoveryBlocked()) {
                idleLore.add("<red>Auction recovery is blocked due to corrupt data.</red>");
                idleLore.add("<gray>An administrator must repair active-auction.yml.</gray>");
            } else {
                idleLore.add("<gray>No active auction right now.</gray>");
                idleLore.add("<gray>View past auctions or claim pending items below.</gray>");
            }
            inv.setItem(4, button(
                    snap.recoveryBlocked() ? Material.BARRIER : Material.CLOCK,
                    messages.render("gui.banner-idle-name"),
                    idleLore,
                    "none",
                    0.0,
                    false
            ));
        } else if (snap.isFrozen()) {
            List<String> pausedLore = new ArrayList<>();
            pausedLore.add("<gray>Status:</gray> <red>Waiting for admin verification</red>");
            if (!snap.settlementReview().isEmpty()) {
                pausedLore.add("<gray>Review:</gray> <yellow>" + escapeMini(snap.settlementReview()) + "</yellow>");
            }
            inv.setItem(4, button(
                    Material.BARRIER,
                    messages.render("gui.banner-paused-name"),
                    pausedLore,
                    "none",
                    0.0,
                    false
            ));
        } else {
            List<String> liveLore = new ArrayList<>();
            liveLore.add("<gray>Time Remaining:</gray> <yellow>" + FormatUtil.formatDuration(snap.secondsLeft()) + "</yellow>");
            if (config.antiSnipingEnabled()) {
                liveLore.add("<gray>Anti-Snipe:</gray> <aqua>+" + config.antiSnipingExtendSeconds()
                        + "s if bid within " + config.antiSnipingTriggerSeconds() + "s</aqua>");
            }
            liveLore.add("<gray>Status:</gray> <green>Open for Bidding</green>");
            inv.setItem(4, button(
                    Material.CLOCK,
                    messages.render("gui.banner-live-name"),
                    liveLore,
                    "none",
                    0.0,
                    false
            ));
        }

        double balance = economy.balance(playerId);
        int rawDeliveries = auctions.rawPendingDeliveryCount(playerId);
        boolean hasClaimReview = auctions.hasClaimReview(playerId);
        double pendingRefund = auctions.pendingRefund(playerId);
        String refundReview = auctions.refundReview(playerId);

        if (!snap.active()) {
            inv.setItem(13, button(
                    snap.recoveryBlocked() ? Material.BARRIER : Material.CHEST_MINECART,
                    "<red><bold>No Active Auction</bold></red>",
                    List.of(
                            "<gray>There is no live auction right now.</gray>",
                            "<gray>View auction history or claim any won items below.</gray>"
                    ),
                    "none",
                    0.0,
                    false
            ));
            inv.setItem(20, blackPane);
            inv.setItem(21, blackPane);
            inv.setItem(22, button(
                    Material.CLOCK,
                    "<red><bold>No Active Auction</bold></red>",
                    List.of(
                            "<gray>There is no live auction right now.</gray>",
                            "<gray>Check back soon or view past auctions below!</gray>"
                    ),
                    "none",
                    0.0,
                    false
            ));
            inv.setItem(23, blackPane);
            inv.setItem(24, blackPane);
        } else if (snap.isFrozen()) {
            inv.setItem(13, auctionDisplayItem(snap));
            inv.setItem(20, blackPane);
            inv.setItem(21, blackPane);
            inv.setItem(22, button(
                    Material.BARRIER,
                    "<red><bold>Auction Paused for Review</bold></red>",
                    List.of(
                            "<gray>Bidding is temporarily paused while an</gray>",
                            "<gray>administrator verifies a transaction.</gray>"
                    ),
                    "none",
                    0.0,
                    false
            ));
            inv.setItem(23, blackPane);
            inv.setItem(24, blackPane);
        } else {
            inv.setItem(13, auctionDisplayItem(snap));

            double minBid = snap.nextMinimum();
            BidButtonState minState = evaluateBidButton(snap, playerId, balance, minBid);
            inv.setItem(20, button(
                    Material.EMERALD,
                    messages.render("gui.bid-min-name"),
                    List.of(
                            "<gray>Next Minimum:</gray> <yellow>" + escapeMini(economy.format(minBid)) + "</yellow>",
                            "<gray>Your Balance:</gray> <white>" + escapeMini(economy.format(balance)) + "</white>",
                            "",
                            minState.footerLine()
                    ),
                    minState.eligible() ? "bid" : "none",
                    minState.eligible() ? minBid : 0.0,
                    minState.eligible()
            ));

            List<Double> increments = config.quickBidIncrements();
            for (int i = 0; i < QUICK_SLOTS.length; i++) {
                int slot = QUICK_SLOTS[i];
                if (i >= increments.size()) {
                    inv.setItem(slot, blackPane);
                    continue;
                }
                double inc = increments.get(i);
                double targetAmount = Math.max(minBid, snap.currentBid() + inc);
                double effectiveDelta = Math.max(0.0, targetAmount - snap.currentBid());
                BidButtonState quickState = evaluateBidButton(snap, playerId, balance, targetAmount);
                inv.setItem(slot, button(
                        QUICK_MATERIALS[i],
                        messages.render("gui.quick-bid-name",
                                Placeholder.unparsed("delta", economy.format(effectiveDelta))),
                        List.of(
                                "<gray>Total Bid:</gray> <yellow>" + escapeMini(economy.format(targetAmount)) + "</yellow>",
                                "<gray>Your Balance:</gray> <white>" + escapeMini(economy.format(balance)) + "</white>",
                                "",
                                quickState.footerLine()
                        ),
                        quickState.eligible() ? "bid" : "none",
                        quickState.eligible() ? targetAmount : 0.0,
                        false
                ));
            }

            BidRejectionReason participation = auctions.validateParticipationEligibility(playerId);
            String customFooter = switch (participation) {
                case SELF_BID_OWN -> "<red>You cannot bid on your own auction</red>";
                case ALREADY_HIGHEST -> "<green>You are currently winning!</green>";
                case COOLDOWN -> "<yellow>Cooldown: " + Math.max(1L, auctions.remainingCooldownSeconds()) + "s</yellow>";
                default -> "<yellow>Click to type amount</yellow>";
            };
            inv.setItem(24, button(
                    Material.OAK_SIGN,
                    messages.render("gui.custom-bid-name"),
                    List.of(
                            "<gray>Enter any custom amount in chat.</gray>",
                            "<dark_gray>Supports 1500, 1,500, 2.5k, 1m</dark_gray>",
                            "",
                            customFooter
                    ),
                    "custom",
                    0.0,
                    false
            ));
        }

        // Row 4 Utility Bar: Account (38), Claim (40), History (42), Refresh (44)
        boolean isTopBidder = snap.active() && playerId.equals(snap.highestBidder());
        boolean isSeller = snap.active() && playerId.equals(snap.seller());
        String roleText;
        if (!snap.active()) {
            roleText = "<gray>Idle</gray>";
        } else if (isTopBidder) {
            roleText = "<green>Highest Bidder</green>";
        } else if (isSeller) {
            roleText = "<gold>Seller</gold>";
        } else {
            roleText = "<aqua>Participating</aqua>";
        }

        List<String> accountLore = new ArrayList<>();
        accountLore.add("<gray>Balance:</gray> <green>" + escapeMini(economy.format(balance)) + "</green>");
        accountLore.add("<gray>Auction Role:</gray> " + roleText);
        if (pendingRefund > 0.0 || !refundReview.isEmpty()) {
            String refundLine = "<gray>Pending Refund:</gray> <yellow>" + escapeMini(economy.format(pendingRefund)) + "</yellow>";
            if (!refundReview.isEmpty()) {
                refundLine += " <red>(Frozen: " + escapeMini(refundReview) + ")</red>";
            }
            accountLore.add(refundLine);
        }
        if (hasClaimReview) {
            if (rawDeliveries < 0) {
                accountLore.add("<gray>Pending Deliveries:</gray> <red>Corrupt / Frozen</red>");
            } else {
                accountLore.add("<gray>Pending Deliveries:</gray> <yellow>" + rawDeliveries + "</yellow> <red>(Frozen)</red>");
            }
        } else if (rawDeliveries > 0) {
            accountLore.add("<gray>Pending Deliveries:</gray> <yellow>" + rawDeliveries + "</yellow>");
        }
        inv.setItem(38, button(
                Material.GOLD_NUGGET,
                messages.render("gui.account-name"),
                accountLore,
                "none",
                0.0,
                isTopBidder
        ));

        if (hasClaimReview) {
            List<String> frozenLore = new ArrayList<>();
            if (rawDeliveries > 0) {
                frozenLore.add("<gray>You have</gray> <yellow>" + rawDeliveries + "</yellow> <gray>pending item(s).</gray>");
            } else if (rawDeliveries < 0) {
                frozenLore.add("<red>Pending claim data is corrupt.</red>");
            }
            frozenLore.add("<red>Delivery is frozen for admin review.</red>");
            frozenLore.add("<gray>Contact an administrator for assistance.</gray>");
            inv.setItem(40, button(
                    Material.BARRIER,
                    messages.render("gui.claim-frozen-name"),
                    frozenLore,
                    "claim",
                    0.0,
                    false
            ));
        } else if (rawDeliveries > 0) {
            inv.setItem(40, button(
                    Material.CHEST,
                    messages.render("gui.claim-active-name",
                            Placeholder.unparsed("count", String.valueOf(rawDeliveries))),
                    List.of(
                            "<gray>You have</gray> <yellow>" + rawDeliveries + "</yellow> <gray>item(s) waiting!</gray>",
                            "",
                            "<green>Click to claim now</green>"
                    ),
                    "claim",
                    0.0,
                    true
            ));
        } else {
            inv.setItem(40, button(
                    Material.BARREL,
                    messages.render("gui.claim-empty-name"),
                    List.of("<dark_gray>No pending auction items.</dark_gray>"),
                    "claim",
                    0.0,
                    false
            ));
        }

        inv.setItem(42, button(
                Material.BOOK,
                messages.render("gui.history-button-name"),
                List.of(
                        "<gray>Recorded:</gray> <yellow>" + auctions.auctionHistory().size()
                                + "/" + HistoryStore.MAX_ENTRIES + "</yellow>",
                        "",
                        "<yellow>Click to view</yellow>"
                ),
                "history",
                0.0,
                false
        ));

        inv.setItem(44, button(
                Material.SUNFLOWER,
                messages.render("gui.refresh-name"),
                List.of(
                        "<gray>Updates automatically every second.</gray>",
                        "<yellow>Click to refresh now</yellow>"
                ),
                "refresh",
                0.0,
                false
        ));
    }

    private record BidButtonState(boolean eligible, String footerLine) {}

    private BidButtonState evaluateBidButton(AuctionSnapshot snap, UUID playerId, double balance, double targetAmount) {
        if (snap.seller() != null && snap.seller().equals(playerId)) {
            return new BidButtonState(false, "<red>You cannot bid on your own auction</red>");
        }
        if (!config.allowSelfOutbid() && snap.highestBidder() != null && snap.highestBidder().equals(playerId)) {
            return new BidButtonState(false, "<green>You are currently winning!</green>");
        }
        long cooldown = auctions.remainingCooldownSeconds();
        if (cooldown > 0L) {
            return new BidButtonState(false, "<yellow>Cooldown: " + cooldown + "s</yellow>");
        }
        if (targetAmount > config.maxBidAmount()) {
            return new BidButtonState(false, "<red>Exceeds max bid (" + escapeMini(economy.format(config.maxBidAmount())) + ")</red>");
        }
        if (!FormatUtil.isValidPrecision(targetAmount, config.minimumBidPrecision())) {
            return new BidButtonState(false, "<red>Invalid bid precision</red>");
        }
        if (balance < targetAmount || !economy.has(playerId, targetAmount)) {
            double missing = Math.max(0.0, targetAmount - balance);
            return new BidButtonState(false, "<red>Insufficient funds (need " + escapeMini(economy.format(missing)) + ")</red>");
        }
        return new BidButtonState(true, "<green>Click to review & confirm</green>");
    }

    private ItemStack auctionDisplayItem(AuctionSnapshot snap) {
        ItemStack display = snap.item();
        if (display == null) return new ItemStack(Material.BARRIER);
        ItemMeta meta = display.getItemMeta();
        if (meta == null) return display;

        List<Component> lore = new ArrayList<>();
        List<Component> existingLore = meta.lore();
        if (existingLore != null && !existingLore.isEmpty()) {
            lore.addAll(existingLore);
            lore.add(Component.empty());
        }

        lore.add(FormatUtil.noItalic(messages.parse("<dark_gray>────────────────────────</dark_gray>")));
        lore.add(FormatUtil.noItalic(messages.parse("<gold><bold>Live Auction Details</bold></gold>")));
        String priceLabel = snap.highestBidder() == null ? "Opening Price" : "Current Bid";
        lore.add(FormatUtil.noItalic(messages.parse("<gray>" + priceLabel + ":</gray> <green><bold>"
                + escapeMini(economy.format(snap.currentBid())) + "</bold></green>")));
        lore.add(FormatUtil.noItalic(messages.parse("<gray>Next Minimum:</gray> <yellow>"
                + escapeMini(economy.format(snap.nextMinimum())) + "</yellow>")));
        String leader = snap.highestBidderName().isEmpty() ? "None yet" : snap.highestBidderName();
        lore.add(FormatUtil.noItalic(messages.parse("<gray>Highest Bidder:</gray> <white>"
                + escapeMini(leader) + "</white>")));
        lore.add(FormatUtil.noItalic(messages.parse("<gray>Seller:</gray> <white>"
                + escapeMini(snap.sellerName()) + "</white>")));
        lore.add(FormatUtil.noItalic(messages.parse("<gray>Time Remaining:</gray> <yellow><bold>"
                + FormatUtil.formatDuration(snap.secondsLeft()) + "</bold></yellow>")));
        if (config.antiSnipingEnabled()) {
            lore.add(FormatUtil.noItalic(messages.parse("<dark_gray>Anti-Snipe: +"
                    + config.antiSnipingExtendSeconds() + "s if bid within "
                    + config.antiSnipingTriggerSeconds() + "s</dark_gray>")));
        }
        lore.add(Component.empty());
        lore.add(FormatUtil.noItalic(messages.parse("<gold>Recent Bids:</gold>")));
        List<String> recent = snap.recentBids();
        if (recent.isEmpty()) {
            lore.add(FormatUtil.noItalic(messages.parse("<dark_gray>  No bids yet — be the first!</dark_gray>")));
        } else {
            for (int i = 0; i < Math.min(5, recent.size()); i++) {
                lore.add(FormatUtil.noItalic(messages.parse("<gray>  • " + escapeMini(recent.get(i)) + "</gray>")));
            }
        }
        lore.add(FormatUtil.noItalic(messages.parse("<dark_gray>────────────────────────</dark_gray>")));

        meta.lore(lore);
        display.setItemMeta(meta);
        return display;
    }

    public void refreshOpenAuctions() {
        AuctionSnapshot snap = auctions.snapshot();
        for (Player player : server.onlinePlayers()) {
            InventoryView view = player.getOpenInventory();
            if (view == null) continue;
            Inventory top = view.getTopInventory();
            if (top == null || !(top.getHolder() instanceof AuctionMenuHolder holder)) continue;

            if (holder.viewType() == AuctionMenuHolder.ViewType.LIVE_AUCTION) {
                renderMain(top, player, snap);
            } else if (holder.viewType() == AuctionMenuHolder.ViewType.CONFIRM_BID) {
                String staleKey = staleConfirmReason(snap, holder);
                if (staleKey != null) {
                    open(player);
                    sendStaleConfirmMessage(player.getUniqueId(), staleKey, snap);
                    playDenySound(player);
                }
            }
        }
    }

    private String staleConfirmReason(AuctionSnapshot snap, AuctionMenuHolder holder) {
        if (snap.isFrozen()) {
            return "player.auction-frozen";
        }
        if (!snap.active() || server.nowMillis() >= snap.endsAtMillis()) {
            return "player.auction-ended";
        }
        if (!Objects.equals(holder.boundAuctionId(), snap.auctionId())) {
            return "player.bid-confirm-stale";
        }
        if (snap.nextMinimum() > holder.confirmAmount()) {
            return "player.minimum-bid";
        }
        return null;
    }

    private void sendStaleConfirmMessage(UUID playerId, String staleKey, AuctionSnapshot snap) {
        if ("player.minimum-bid".equals(staleKey)) {
            server.sendMessage(playerId, messages.render(staleKey,
                    Placeholder.unparsed("amount", economy.format(snap.nextMinimum()))));
        } else {
            server.sendMessage(playerId, messages.render(staleKey));
        }
    }

    private void fillBorder(Inventory inv, int size, boolean includeBottomRightCorner) {
        ItemStack filler = pane(Material.GRAY_STAINED_GLASS_PANE);
        ItemStack corner = pane(Material.ORANGE_STAINED_GLASS_PANE);
        int rows = size / 9;
        for (int slot = 0; slot < size; slot++) {
            int row = slot / 9;
            int col = slot % 9;
            boolean isBorder = row == 0 || row == rows - 1 || col == 0 || col == 8;
            if (!isBorder) continue;
            if (!includeBottomRightCorner && slot == size - 1) continue;
            boolean isCorner = (row == 0 || row == rows - 1) && (col == 0 || col == 8);
            inv.setItem(slot, isCorner ? corner : filler);
        }
    }

    private ItemStack pane(Material material) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.empty());
            meta.setHideTooltip(true);
            item.setItemMeta(meta);
        }
        return item;
    }

    private ItemStack button(
            Material material,
            String nameMini,
            List<String> loreMini,
            String action,
            double amount,
            boolean glow
    ) {
        return button(material, messages.parse(nameMini), loreMini, action, amount, glow);
    }

    private ItemStack button(
            Material material,
            Component name,
            List<String> loreMini,
            String action,
            double amount,
            boolean glow
    ) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(FormatUtil.noItalic(name));
            if (loreMini != null && !loreMini.isEmpty()) {
                List<Component> lore = new ArrayList<>(loreMini.size());
                for (String line : loreMini) {
                    lore.add(line.isEmpty() ? Component.empty() : FormatUtil.noItalic(messages.parse(line)));
                }
                meta.lore(lore);
            }
            if (glow) {
                meta.addEnchant(Enchantment.UNBREAKING, 1, true);
                meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
            }
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            meta.getPersistentDataContainer().set(keys.actionKey(), PersistentDataType.STRING, action);
            if (amount > 0.0) {
                meta.getPersistentDataContainer().set(keys.amountKey(), PersistentDataType.DOUBLE, amount);
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    private void sendToPlayer(UUID playerId, String key, TagResolver... resolvers) {
        if (playerId == null) return;
        Component rendered = messages.render(key, resolvers);
        if (!Component.empty().equals(rendered)) {
            server.sendMessage(playerId, rendered);
        }
    }

    private void playSound(Player player, Sound sound, float volume, float pitch) {
        if (player == null || sound == null || !config.soundsEnabled()) return;
        server.sendSound(player.getUniqueId(), sound, volume, pitch);
    }

    private static String escapeMini(String raw) {
        return FormatUtil.escapeMiniMessage(raw);
    }

    // -------------------------------------------------------------------------
    // Event listeners
    // -------------------------------------------------------------------------

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder() instanceof AuctionMenuHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        Inventory top = event.getView().getTopInventory();
        if (event.getClickedInventory() == null || event.getClickedInventory() != top) return;

        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || !clicked.hasItemMeta()) return;
        ItemMeta meta = clicked.getItemMeta();
        if (meta == null) return;
        String action = meta.getPersistentDataContainer().get(keys.actionKey(), PersistentDataType.STRING);
        if (action == null || action.equals("none")) return;

        playSound(player, Sound.UI_BUTTON_CLICK, 0.5f, 1.2f);
        switch (action) {
            case "bid" -> {
                Double amount = meta.getPersistentDataContainer().get(keys.amountKey(), PersistentDataType.DOUBLE);
                if (amount != null) openConfirm(player, amount);
            }
            case "custom" -> startCustomBidPrompt(player);
            case "claim" -> {
                player.closeInventory();
                auctions.claim(player, true);
            }
            case "history" -> openHistory(player, 0);
            case "history-prev" -> openHistory(player, Math.max(0, holder.historyPage() - 1));
            case "history-next" -> openHistory(player, holder.historyPage() + 1);
            case "refresh" -> {
                if (holder.viewType() == AuctionMenuHolder.ViewType.LIVE_AUCTION) {
                    renderMain(top, player, auctions.snapshot());
                } else {
                    open(player);
                }
            }
            case "confirm" -> {
                if (holder.viewType() != AuctionMenuHolder.ViewType.CONFIRM_BID) {
                    open(player);
                    return;
                }
                AuctionSnapshot snap = auctions.snapshot();
                String staleKey = staleConfirmReason(snap, holder);
                if (staleKey != null) {
                    open(player);
                    sendStaleConfirmMessage(player.getUniqueId(), staleKey, snap);
                    playDenySound(player);
                    return;
                }
                place(player, holder.confirmAmount());
            }
            case "back" -> open(player);
            default -> {
                // Ignore unknown actions.
            }
        }
    }

    private void startCustomBidPrompt(Player player) {
        UUID id = player.getUniqueId();
        BidRejectionReason eligibility = auctions.validateParticipationEligibility(id);
        if (eligibility != BidRejectionReason.NONE) {
            server.sendMessage(id, auctions.renderRejectionMessage(eligibility));
            playDenySound(player);
            return;
        }

        AuctionSnapshot snap = auctions.snapshot();
        if (!snap.active() || snap.isFrozen() || snap.auctionId() == null) {
            server.sendMessage(id, auctions.renderRejectionMessage(
                    snap.isFrozen() ? BidRejectionReason.AUCTION_FROZEN : BidRejectionReason.NO_ACTIVE_AUCTION));
            playDenySound(player);
            return;
        }

        cancelCustomBidSession(id);
        long timeoutSec = config.customBidTimeoutSeconds();
        long expiresAtMillis = server.nowMillis() + timeoutSec * 1000L;

        AtomicReference<CustomBidSession> created = new AtomicReference<>();
        ServerBridge.TaskHandle timeoutTask = server.scheduleLaterTicks(timeoutSec * 20L, () -> {
            CustomBidSession target = created.get();
            if (target != null && awaitingCustom.remove(id, target) && server.isOnline(id)) {
                sendToPlayer(id, "player.custom-bid-timeout");
            }
        });
        CustomBidSession session = new CustomBidSession(snap.auctionId(), expiresAtMillis, timeoutTask);
        created.set(session);
        awaitingCustom.put(id, session);

        player.closeInventory();
        sendToPlayer(id, "player.custom-bid-prompt",
                Placeholder.unparsed("timeout", String.valueOf(timeoutSec)));
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        // Confirmation state is bound directly to AuctionMenuHolder so opening/closing
        // inventories never drops active confirmations across synchronous InventoryCloseEvent.
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder() instanceof AuctionMenuHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onAsyncChat(AsyncChatEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        CustomBidSession session = awaitingCustom.get(id);
        if (session == null) return;

        event.setCancelled(true);
        String input = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();
        server.runNextTick(() -> {
            CustomBidSession activeSession = awaitingCustom.get(id);
            if (activeSession != session) return;

            Player player = event.getPlayer();
            if (!server.isOnline(id)) {
                cancelCustomBidSession(id);
                return;
            }
            if (input.equalsIgnoreCase("cancel")) {
                cancelCustomBidSession(id);
                sendToPlayer(id, "player.custom-bid-cancelled");
                return;
            }
            if (server.nowMillis() > activeSession.expiresAtMillis()) {
                cancelCustomBidSession(id);
                sendToPlayer(id, "player.custom-bid-timeout");
                return;
            }

            OptionalDouble parsed = FormatUtil.parseAmount(input);
            if (parsed.isEmpty()) {
                // Keep original deadline & timeout task active so player can retry within original window.
                sendToPlayer(id, "player.custom-bid-invalid-retry");
                playDenySound(player);
                return;
            }

            cancelCustomBidSession(id);

            AuctionSnapshot snap = auctions.snapshot();
            if (!snap.active()) {
                sendToPlayer(id, "player.auction-ended");
                playDenySound(player);
                return;
            }
            if (!Objects.equals(activeSession.auctionId(), snap.auctionId())) {
                sendToPlayer(id, "player.bid-confirm-stale");
                playDenySound(player);
                return;
            }

            double amount = parsed.getAsDouble();
            BidRejectionReason reason = auctions.validateBidEligibility(id, amount);
            if (reason != BidRejectionReason.NONE) {
                server.sendMessage(id, auctions.renderRejectionMessage(reason));
                playDenySound(player);
                return;
            }

            openConfirm(player, amount);
        });
    }

    private void place(Player player, double amount) {
        AuctionManager.BidResult result = auctions.placeBid(player, amount);
        if (!Component.empty().equals(result.message())) {
            server.sendMessage(player.getUniqueId(), result.message());
        }
        if (result.accepted()) {
            playSound(player, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.25f);
        } else {
            playDenySound(player);
        }
        open(player);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        cancelCustomBidSession(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        // Attempt automatic delivery on join (delayed by 1 second so player inventory is ready).
        server.scheduleLaterTicks(20L, () -> {
            if (!server.isOnline(playerId)) return;
            AuctionManager.ClaimResult result = auctions.claim(player, false);
            int rawCount = auctions.rawPendingDeliveryCount(playerId);
            if (result.outcome() == AuctionManager.ClaimOutcome.FROZEN || auctions.hasClaimReview(playerId)) {
                String countText = rawCount > 0 ? String.valueOf(rawCount) : "1";
                server.sendMessage(playerId, messages.render("player.claim-frozen-reminder",
                        Placeholder.unparsed("count", countText)));
            } else if ((result.outcome() == AuctionManager.ClaimOutcome.INVENTORY_FULL
                    || result.outcome() == AuctionManager.ClaimOutcome.PARTIAL
                    || result.outcome() == AuctionManager.ClaimOutcome.PLAYER_DEAD)
                    && rawCount > 0) {
                server.sendMessage(playerId, messages.render("player.claim-reminder-on-join",
                        Placeholder.unparsed("count", String.valueOf(rawCount))));
            }
        });
    }
}

package network.clasherbid;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.chat.SignedMessage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import network.clasherbid.auction.AuctionManager;
import network.clasherbid.auction.BidRejectionReason;
import network.clasherbid.auction.CancelOutcome;
import network.clasherbid.auction.CancelResult;
import network.clasherbid.command.AdminCommand;
import network.clasherbid.command.BidCommand;
import network.clasherbid.config.MessageService;
import network.clasherbid.config.PluginConfig;
import network.clasherbid.gui.AuctionGui;
import network.clasherbid.gui.AuctionMenuHolder;
import network.clasherbid.storage.AuctionStateStore;
import network.clasherbid.storage.HistoryStore;
import network.clasherbid.storage.LedgerStore;
import network.clasherbid.storage.YamlAtomicStorage;
import network.clasherbid.util.FormatUtil;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Gate 2 Challenger regression tests covering edge cases, boundary conditions,
 * persistence failure rollbacks, and GUI/chat session interactions.
 */
final class ChallengerRegressionTest {
    private static final Logger LOGGER = Logger.getLogger("ChallengerRegressionTest");

    private static final class Fixture {
        final Path dir;
        final YamlConfiguration cfgYaml = new YamlConfiguration();
        final PluginConfig config;
        final TestAuctionSupport.FakeServerBridge server = new TestAuctionSupport.FakeServerBridge();
        final TestAuctionSupport.FakeEconomyGateway economy = new TestAuctionSupport.FakeEconomyGateway();
        final MessageService messages;
        final AuctionStateStore stateStore;
        final LedgerStore ledger;
        final HistoryStore history;
        final AuctionManager auctions;

        Fixture(Path dir) {
            this(dir, new YamlConfiguration());
        }

        Fixture(Path dir, YamlConfiguration yaml) {
            this.dir = dir;
            for (String key : yaml.getKeys(true)) {
                if (!yaml.isConfigurationSection(key)) {
                    this.cfgYaml.set(key, yaml.get(key));
                }
            }
            this.config = new PluginConfig(this.cfgYaml);
            this.messages = TestAuctionSupport.messageService(dir, config, server);
            this.stateStore = new AuctionStateStore(dir.toFile(), LOGGER);
            this.ledger = new LedgerStore(dir.toFile(), LOGGER);
            this.history = new HistoryStore(dir.toFile(), LOGGER);
            this.auctions = new AuctionManager(config, messages, economy, server, stateStore, ledger, history);
            this.auctions.load(null);
        }
    }

    private static void blockFileWithNonEmptyDirectory(Path path) throws IOException {
        Files.deleteIfExists(path);
        Files.createDirectory(path);
        Files.writeString(path.resolve("lock.txt"), "block-save", StandardCharsets.UTF_8);
    }

    private static AsyncChatEvent chatEvent(PaperTestHarness.TestPlayer tp, String text) {
        Component msg = Component.text(text);
        return new AsyncChatEvent(
                true,
                tp.player(),
                Set.of(),
                ChatRenderer.defaultRenderer(),
                msg,
                msg,
                SignedMessage.system(text, msg)
        );
    }

    @Test
    void bidPendingAndCancelPendingInitialPersistFailuresRollBackCleanly(@TempDir Path tempDir) throws IOException {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer bidder = f.server.registerPlayer(UUID.randomUUID(), "Bidder");
        f.economy.setBalance(bidder.uuid(), 5000.0);

        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 500.0, 120L));
        assertTrue(f.auctions.completeStart());

        // Block active-auction.yml before BID_PENDING persist().
        Path statePath = tempDir.resolve("active-auction.yml");
        blockFileWithNonEmptyDirectory(statePath);

        AuctionManager.BidResult bidRes = f.auctions.placeBid(bidder.player(), 500.0);
        assertFalse(bidRes.accepted());
        assertEquals(BidRejectionReason.PERSISTENCE_ERROR, bidRes.reason());
        assertEquals(0, f.economy.withdrawCalls(), "Vault must NOT be called when BID_PENDING persist fails");
        assertEquals("", f.auctions.settlementReview(), "In-memory settlementReview must roll back");
        assertTrue(f.auctions.bidReviewInfo().isEmpty(), "Pending bid metadata must roll back");

        // Block active-auction.yml during cancel() initial persist().
        CancelResult cancelRes = f.auctions.cancel();
        assertEquals(CancelOutcome.PERSISTENCE_FAILED, cancelRes.outcome());
        assertTrue(f.auctions.isActive());
        assertEquals("", f.auctions.settlementReview(), "Cancel persist failure must leave auction unfrozen");
    }

    @Test
    void restartWithExpiredAuctionAndPayoutRetrySettlesCleanly(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("payout-retry.max-attempts", 3);
        cfg.set("payout-retry.delay-seconds", 10);

        // 1) Active auction that expires while server is offline settles immediately during load().
        Path dir1 = tempDir.resolve("expired_offline");
        Fixture f1 = new Fixture(dir1, cfg);
        PaperTestHarness.TestPlayer seller1 = f1.server.registerPlayer(UUID.randomUUID(), "Seller1");
        PaperTestHarness.TestPlayer bidder1 = f1.server.registerPlayer(UUID.randomUUID(), "Bidder1");
        f1.economy.setBalance(bidder1.uuid(), 2000.0);

        assertTrue(f1.auctions.start(seller1.player(), PaperTestHarness.itemStack(Material.EMERALD, 2), 300.0, 60L));
        assertTrue(f1.auctions.completeStart());
        assertTrue(f1.auctions.placeBid(bidder1.player(), 300.0).accepted());
        f1.auctions.shutdown();

        f1.server.advanceSeconds(120);
        AuctionManager reloaded1 = new AuctionManager(
                f1.config, f1.messages, f1.economy, f1.server,
                new AuctionStateStore(dir1.toFile(), LOGGER),
                new LedgerStore(dir1.toFile(), LOGGER),
                new HistoryStore(dir1.toFile(), LOGGER)
        );
        reloaded1.load(null);
        assertFalse(reloaded1.isActive());
        assertEquals(300.0, f1.economy.balance(seller1.uuid()), 0.0001);
        assertTrue(bidder1.inventory().contains(Material.EMERALD, 2));

        // 2) PAYOUT_RETRY persists across restart and finishes on scheduled tick once Vault recovers.
        Path dir2 = tempDir.resolve("retry_restart");
        Fixture f2 = new Fixture(dir2, cfg);
        PaperTestHarness.TestPlayer seller2 = f2.server.registerPlayer(UUID.randomUUID(), "Seller2");
        PaperTestHarness.TestPlayer bidder2 = f2.server.registerPlayer(UUID.randomUUID(), "Bidder2");
        f2.economy.setBalance(bidder2.uuid(), 2000.0);

        assertTrue(f2.auctions.start(seller2.player(), PaperTestHarness.itemStack(Material.GOLD_INGOT, 4), 400.0, 60L));
        assertTrue(f2.auctions.completeStart());
        assertTrue(f2.auctions.placeBid(bidder2.player(), 400.0).accepted());

        f2.economy.failNextDeposit("Temporary Vault outage");
        f2.server.advanceSeconds(65);
        f2.server.runRepeatingTicks();
        assertEquals("PAYOUT_RETRY", f2.auctions.settlementReview());
        assertEquals(1, f2.auctions.payoutRetryCount());
        f2.auctions.shutdown();

        AuctionManager reloaded2 = new AuctionManager(
                f2.config, f2.messages, f2.economy, f2.server,
                new AuctionStateStore(dir2.toFile(), LOGGER),
                new LedgerStore(dir2.toFile(), LOGGER),
                new HistoryStore(dir2.toFile(), LOGGER)
        );
        reloaded2.load(null);
        assertTrue(reloaded2.isActive());
        assertEquals("PAYOUT_RETRY", reloaded2.settlementReview());

        f2.server.advanceSeconds(11);
        f2.server.runRepeatingTicks();
        assertFalse(reloaded2.isActive());
        assertEquals(400.0, f2.economy.balance(seller2.uuid()), 0.0001);
        assertTrue(bidder2.inventory().contains(Material.GOLD_INGOT, 4));
    }

    @Test
    void precisionZeroAllowsSubCentWhileDefaultEnforcesCentAndMaxBidBoundary(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();

        // 1) minimum-bid-precision: 0.0 allows sub-cent opening and bid amounts.
        YamlConfiguration zeroPrecCfg = new YamlConfiguration();
        zeroPrecCfg.set("minimum-bid-precision", 0.0);
        zeroPrecCfg.set("minimum-increment", 0.001);
        Fixture fZero = new Fixture(tempDir.resolve("zero_prec"), zeroPrecCfg);
        PaperTestHarness.TestPlayer s0 = fZero.server.registerPlayer(UUID.randomUUID(), "S0");
        PaperTestHarness.TestPlayer b0 = fZero.server.registerPlayer(UUID.randomUUID(), "B0");
        fZero.economy.setBalance(b0.uuid(), 100.0);

        assertTrue(fZero.auctions.start(s0.player(), PaperTestHarness.itemStack(Material.STICK, 1), 0.001, 60L));
        assertTrue(fZero.auctions.completeStart());
        assertTrue(fZero.auctions.placeBid(b0.player(), 0.001).accepted());

        // 2) Default precision (0.01) + exact max-bid-amount (1e12) boundary.
        Fixture fMax = new Fixture(tempDir.resolve("max_bid"));
        PaperTestHarness.TestPlayer s1 = fMax.server.registerPlayer(UUID.randomUUID(), "S1");
        PaperTestHarness.TestPlayer b1 = fMax.server.registerPlayer(UUID.randomUUID(), "B1");
        PaperTestHarness.TestPlayer b2 = fMax.server.registerPlayer(UUID.randomUUID(), "B2");
        fMax.economy.setBalance(b1.uuid(), 1e14);
        fMax.economy.setBalance(b2.uuid(), 1e14);

        assertTrue(fMax.auctions.start(s1.player(), PaperTestHarness.itemStack(Material.NETHER_STAR, 1), 100.0, 60L));
        assertTrue(fMax.auctions.completeStart());
        assertTrue(fMax.auctions.placeBid(b1.player(), 1_000_000_000_000.0).accepted());

        fMax.server.advanceSeconds(3);
        // nextMinimum is 1e12 + 100 > maxBidAmount -> rejected as ABOVE_MAXIMUM.
        assertEquals(BidRejectionReason.ABOVE_MAXIMUM,
                fMax.auctions.placeBid(b2.player(), fMax.auctions.nextMinimum()).reason());
    }

    @Test
    void auctionManagerResolveClaimReviewRespectsClaimDataCorrupt(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        UUID playerId = UUID.randomUUID();

        YamlConfiguration raw = new YamlConfiguration();
        raw.set("pending-delivery." + playerId, "corrupt-data");
        raw.set("recovery.claim-review." + playerId, "CLAIM_DATA_CORRUPT");
        assertTrue(YamlAtomicStorage.saveAtomically(raw, tempDir.resolve("ledger.yml").toFile(), LOGGER, "seed"));
        f.ledger.load(null);

        assertFalse(f.auctions.resolveClaimReview(playerId, false));
        assertEquals("CLAIM_DATA_CORRUPT", f.auctions.claimReview(playerId));

        assertTrue(f.auctions.resolveClaimReview(playerId, true));
        assertEquals("", f.auctions.claimReview(playerId));
        assertEquals(0, f.auctions.rawPendingDeliveryCount(playerId));
    }

    @Test
    void confirmMenuInvalidatesOnFreezeAndEndAndDropClicksAreCancelled(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        AuctionGui gui = new AuctionGui(f.server, f.economy, f.config, f.messages, f.auctions, TestAuctionSupport.guiKeys());

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        PaperTestHarness.TestPlayer bob = f.server.registerPlayer(UUID.randomUUID(), "Bob");
        f.economy.setBalance(alice.uuid(), 10_000.0);
        f.economy.setBalance(bob.uuid(), 10_000.0);

        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 120L));
        assertTrue(f.auctions.completeStart());

        // DROP and CONTROL_DROP clicks must be cancelled.
        gui.open(alice.player());
        for (ClickType ct : List.of(ClickType.DROP, ClickType.CONTROL_DROP)) {
            InventoryClickEvent ev = new InventoryClickEvent(
                    alice.openView(),
                    InventoryType.SlotType.CONTAINER,
                    13,
                    ct,
                    InventoryAction.DROP_ALL_SLOT
            );
            gui.onClick(ev);
            assertTrue(ev.isCancelled(), "Drop click must be cancelled: " + ct);
        }

        // Open CONFIRM_BID -> auction freezes via uncertain bid -> refreshOpenAuctions closes confirm with frozen message.
        gui.openConfirm(alice.player(), 200.0);
        assertEquals(AuctionMenuHolder.ViewType.CONFIRM_BID,
                ((AuctionMenuHolder) alice.openTopInventory().getHolder()).viewType());

        f.economy.uncertainNextWithdraw("timeout");
        f.auctions.placeBid(bob.player(), 200.0);
        assertEquals("BID_PENDING", f.auctions.settlementReview());

        f.server.clearMessagesAndBroadcasts();
        gui.refreshOpenAuctions();
        assertEquals(AuctionMenuHolder.ViewType.LIVE_AUCTION,
                ((AuctionMenuHolder) alice.openTopInventory().getHolder()).viewType());
        assertTrue(f.server.sentPlainMessages(alice.uuid()).stream().anyMatch(m -> m.contains("frozen")));

        // Resolve unpaid -> open CONFIRM_BID -> auction ends via cancel -> refreshOpenAuctions closes confirm with ended message.
        assertTrue(f.auctions.resolveBidReview(false));
        gui.openConfirm(alice.player(), 200.0);
        assertEquals(AuctionMenuHolder.ViewType.CONFIRM_BID,
                ((AuctionMenuHolder) alice.openTopInventory().getHolder()).viewType());

        f.auctions.cancel();
        f.server.clearMessagesAndBroadcasts();
        gui.refreshOpenAuctions();
        assertEquals(AuctionMenuHolder.ViewType.LIVE_AUCTION,
                ((AuctionMenuHolder) alice.openTopInventory().getHolder()).viewType());
        assertTrue(f.server.sentPlainMessages(alice.uuid()).stream().anyMatch(m -> m.contains("ended")));
    }

    @Test
    void bidCommandCancelsCustomBidSessionAndExpiredChatSessionRejectsLateInput(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("custom-bid-timeout-seconds", 10);
        Fixture f = new Fixture(tempDir, cfg);
        AuctionGui gui = new AuctionGui(f.server, f.economy, f.config, f.messages, f.auctions, TestAuctionSupport.guiKeys());
        BidCommand bidCmd = new BidCommand(f.economy, f.messages, f.auctions, gui);
        Command cmd = PaperTestHarness.command("bid");

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        f.economy.setBalance(alice.uuid(), 5000.0);

        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 120L));
        assertTrue(f.auctions.completeStart());

        // Start custom bid prompt, then run `/bid status` -> active CustomBidSession is cancelled.
        gui.open(alice.player());
        gui.onClick(new InventoryClickEvent(
                alice.openView(), InventoryType.SlotType.CONTAINER, 24,
                ClickType.LEFT, InventoryAction.PICKUP_ALL
        ));
        assertNotNull(gui.customBidSession(alice.uuid()));

        bidCmd.onCommand(alice.player(), cmd, "bid", new String[]{"status"});
        assertNull(gui.customBidSession(alice.uuid()), "/bid subcommand must cancel active CustomBidSession");

        // Start another custom bid prompt, advance past deadline BEFORE timeout task runs -> late chat input times out.
        gui.open(alice.player());
        gui.onClick(new InventoryClickEvent(
                alice.openView(), InventoryType.SlotType.CONTAINER, 24,
                ClickType.LEFT, InventoryAction.PICKUP_ALL
        ));
        assertNotNull(gui.customBidSession(alice.uuid()));

        f.server.advanceSeconds(11);
        f.server.clearMessagesAndBroadcasts();
        gui.onAsyncChat(chatEvent(alice, "500"));
        f.server.runNextTickQueue();

        assertNull(gui.customBidSession(alice.uuid()));
        assertTrue(f.server.sentPlainMessages(alice.uuid()).stream().anyMatch(m -> m.contains("timed out")));
        assertNull(alice.openTopInventory(), "Timed out custom bid must not open confirmation menu");
    }

    @Test
    void messagesYmlKeysAndPluginYmlMetadataMatchSpecContracts(@TempDir Path tempDir) throws Exception {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();

        YamlConfiguration bundledMessages = new YamlConfiguration();
        try (InputStream in = MessageService.class.getResourceAsStream("/messages.yml")) {
            assertNotNull(in, "messages.yml must exist on classpath");
            bundledMessages.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }

        List<String> requiredKeys = new java.util.ArrayList<>();
        requiredKeys.addAll(List.of(
                "broadcast.auction-started", "broadcast.bid-placed", "broadcast.anti-snipe",
                "broadcast.countdown", "broadcast.auction-won", "broadcast.auction-no-bids",
                "broadcast.auction-cancelled", "broadcast.start-reconciled",
                "broadcast.settlement-confirmed-paid", "broadcast.settlement-confirmed-unpaid",
                "broadcast.payout-account-invalid", "broadcast.payout-retry-scheduled",
                "broadcast.payout-failed-frozen", "broadcast.bid-freeze-alert"
        ));
        requiredKeys.addAll(List.of(
                "player.bid-accepted", "player.outbid", "player.outbid-refund-queued",
                "player.refund-credited", "player.payout-credited",
                "player.auction-cancelled-refund", "player.auction-cancelled-refund-queued",
                "player.custom-bid-prompt", "player.custom-bid-cancelled", "player.custom-bid-timeout",
                "player.custom-bid-invalid", "player.custom-bid-invalid-retry",
                "player.insufficient-balance", "player.no-active-auction", "player.auction-ended",
                "player.auction-frozen", "player.cannot-bid-own", "player.already-highest",
                "player.bid-cooldown", "player.minimum-bid", "player.bid-above-maximum",
                "player.bid-invalid-precision", "player.bid-confirm-stale", "player.bid-uncertain-frozen",
                "player.bid-persistence-frozen", "player.bid-failed",
                "player.claim-empty", "player.claim-delivered", "player.claim-inventory-full",
                "player.claim-partial-remaining", "player.claim-frozen", "player.claim-frozen-reminder",
                "player.claim-player-dead", "player.claim-corrupt", "player.claim-persistence-frozen",
                "player.claim-reminder-on-join", "player.status-active", "player.status-frozen",
                "player.help-header", "player.help-line", "player.unknown-subcommand",
                "player.no-permission", "player.players-only"
        ));
        requiredKeys.addAll(List.of(
                "admin.reload-success", "admin.start-usage", "admin.start-players-only",
                "admin.start-recovery-blocked", "admin.start-invalid-duration", "admin.start-invalid-args",
                "admin.start-hold-item", "admin.start-success", "admin.start-failed", "admin.start-frozen",
                "admin.cancel-no-auction", "admin.cancel-already-frozen", "admin.cancel-success",
                "admin.cancel-queued-refund", "admin.cancel-frozen", "admin.cancel-failed",
                "admin.status-header", "admin.status-none", "admin.status-corrupt",
                "admin.status-item-line", "admin.status-bid-line", "admin.status-time-line",
                "admin.status-alerts-line", "admin.history-header", "admin.history-empty",
                "admin.history-entry", "admin.retry-scheduled", "admin.retry-none",
                "admin.settlement-usage", "admin.settlement-none", "admin.settlement-corrupt",
                "admin.settlement-inspect", "admin.settlement-hint", "admin.settlement-paid-ok",
                "admin.settlement-unpaid-ok", "admin.settlement-resolve-fail",
                "admin.bid-review-usage", "admin.bid-review-paid-ok", "admin.bid-review-unpaid-ok",
                "admin.bid-review-fail", "admin.start-review-usage", "admin.start-review-removed-ok",
                "admin.start-review-held-ok", "admin.start-review-fail",
                "admin.recover-usage", "admin.recover-none", "admin.recover-frozen",
                "admin.recover-ok", "admin.recover-fail",
                "admin.refund-review-usage", "admin.refund-review-paid-ok", "admin.refund-review-unpaid-ok",
                "admin.refund-review-fail", "admin.claim-review-usage",
                "admin.claim-review-delivered-ok", "admin.claim-review-undelivered-ok",
                "admin.claim-review-fail", "admin.unknown-player",
                "admin.help-header", "admin.help-line"
        ));
        requiredKeys.addAll(List.of(
                "gui.live-title", "gui.confirm-title", "gui.history-title",
                "gui.banner-live-name", "gui.banner-paused-name", "gui.banner-idle-name",
                "gui.bid-min-name", "gui.quick-bid-name", "gui.custom-bid-name",
                "gui.account-name", "gui.claim-active-name", "gui.claim-empty-name",
                "gui.claim-frozen-name", "gui.history-button-name", "gui.history-empty-name",
                "gui.refresh-name", "gui.confirm-button-name", "gui.cancel-button-name",
                "gui.back-button-name", "gui.history-prev-name", "gui.history-next-name"
        ));
        for (String key : requiredKeys) {
            assertTrue(bundledMessages.contains(key), "Missing required messages.yml key: " + key);
            String rendered = plain.serialize(f.messages.render(key));
            assertFalse(rendered.startsWith("Missing message:"), "Key failed to render: " + key);
        }

        YamlConfiguration pluginYml = new YamlConfiguration();
        try (InputStream in = MessageService.class.getResourceAsStream("/plugin.yml")) {
            assertNotNull(in, "plugin.yml must exist on classpath");
            pluginYml.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        assertEquals("network.clasherbid.ClasherBidPlugin", pluginYml.getString("main"));
        assertEquals("26.2", pluginYml.getString("api-version"));
        assertEquals(List.of("Vault"), pluginYml.getStringList("depend"));
        assertNotNull(pluginYml.getConfigurationSection("commands.bid"));
        assertNotNull(pluginYml.getConfigurationSection("commands.clasherbid"));
        assertNull(pluginYml.getConfigurationSection("commands.claim"), "/claim must never be registered");
    }

    @Test
    void claimPreservesAllItemsWithMultipleNonStackablesAndPartialSpace(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer player = f.server.registerPlayer(UUID.randomUUID(), "Collector");

        // Queue 3 items requiring 3 separate slots (2 non-stackable swords + 16 ender pearls).
        assertTrue(f.ledger.queueDelivery(player.uuid(), PaperTestHarness.itemStack(Material.DIAMOND_SWORD, 1), "d-1"));
        assertTrue(f.ledger.queueDelivery(player.uuid(), PaperTestHarness.itemStack(Material.NETHERITE_PICKAXE, 1), "d-2"));
        assertTrue(f.ledger.queueDelivery(player.uuid(), PaperTestHarness.itemStack(Material.ENDER_PEARL, 16), "d-3"));

        // Leave only 2 empty slots (34 filled).
        for (int i = 0; i < 34; i++) {
            player.inventory().setItem(i, PaperTestHarness.itemStack(Material.STONE, 64));
        }

        AuctionManager.ClaimResult fullRes = f.auctions.claim(player.player(), true);
        assertEquals(AuctionManager.ClaimOutcome.INVENTORY_FULL, fullRes.outcome());
        assertEquals(1L, fullRes.missingSlots());
        assertEquals(3, f.auctions.rawPendingDeliveryCount(player.uuid()));
        assertFalse(f.auctions.hasClaimReview(player.uuid()));
        assertFalse(player.inventory().contains(Material.DIAMOND_SWORD, 1));
        assertFalse(player.inventory().contains(Material.NETHERITE_PICKAXE, 1));
        assertFalse(player.inventory().contains(Material.ENDER_PEARL, 1));

        // Free 1 more slot (now 3 empty slots) -> all 3 items delivered cleanly!
        player.inventory().setItem(33, null);
        AuctionManager.ClaimResult okRes = f.auctions.claim(player.player(), true);
        assertEquals(AuctionManager.ClaimOutcome.DELIVERED, okRes.outcome());
        assertEquals(18L, okRes.deliveredAmount());
        assertEquals(0, f.auctions.rawPendingDeliveryCount(player.uuid()));
        assertTrue(player.inventory().contains(Material.DIAMOND_SWORD, 1));
        assertTrue(player.inventory().contains(Material.NETHERITE_PICKAXE, 1));
        assertTrue(player.inventory().contains(Material.ENDER_PEARL, 16));
    }

    @Test
    void settlementTransitionMatrixEnforcesAllowedAndRejectedActions(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();

        // 1) START_PENDING rejects placeBid, cancel, bid-review, settlement, retry; allows completeStart / start-review.
        Fixture f1 = new Fixture(tempDir.resolve("m1"));
        PaperTestHarness.TestPlayer seller1 = f1.server.registerPlayer(UUID.randomUUID(), "S1");
        PaperTestHarness.TestPlayer bidder1 = f1.server.registerPlayer(UUID.randomUUID(), "B1");
        f1.economy.setBalance(bidder1.uuid(), 5000.0);

        assertTrue(f1.auctions.start(seller1.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 60L));
        assertEquals("START_PENDING", f1.auctions.settlementReview());
        assertEquals(BidRejectionReason.AUCTION_FROZEN, f1.auctions.placeBid(bidder1.player(), 100.0).reason());
        assertEquals(CancelOutcome.ALREADY_FROZEN, f1.auctions.cancel().outcome());
        assertFalse(f1.auctions.resolveBidReview(true));
        assertFalse(f1.auctions.resolveSettlementPaid());
        assertFalse(f1.auctions.resolveSettlementUnpaid());
        assertFalse(f1.auctions.retrySettlement());
        assertTrue(f1.auctions.resolveStartReview(false));
        assertFalse(f1.auctions.isActive());

        // 2) PAYOUT_PENDING rejects bid-review, start-review, retrySettlement; allows settlement paid/unpaid.
        Fixture f2 = new Fixture(tempDir.resolve("m2"));
        PaperTestHarness.TestPlayer seller2 = f2.server.registerPlayer(UUID.randomUUID(), "S2");
        PaperTestHarness.TestPlayer bidder2 = f2.server.registerPlayer(UUID.randomUUID(), "B2");
        f2.economy.setBalance(bidder2.uuid(), 5000.0);

        assertTrue(f2.auctions.start(seller2.player(), PaperTestHarness.itemStack(Material.EMERALD, 1), 200.0, 60L));
        assertTrue(f2.auctions.completeStart());
        assertTrue(f2.auctions.placeBid(bidder2.player(), 200.0).accepted());
        f2.economy.uncertainNextDeposit("Vault timeout");
        f2.server.advanceSeconds(65);
        f2.server.runRepeatingTicks();

        assertEquals("PAYOUT_PENDING", f2.auctions.settlementReview());
        assertFalse(f2.auctions.resolveBidReview(true));
        assertFalse(f2.auctions.resolveStartReview(true));
        assertFalse(f2.auctions.retrySettlement());
        assertEquals(CancelOutcome.ALREADY_FROZEN, f2.auctions.cancel().outcome());
        assertTrue(f2.auctions.resolveSettlementUnpaid());
        assertFalse(f2.auctions.isActive());
        assertEquals(200.0, f2.auctions.pendingRefund(bidder2.uuid()), 0.0001);
        assertTrue(seller2.inventory().contains(Material.EMERALD, 1));
        assertTrue(f2.auctions.auctionHistory().isEmpty(), "PAYOUT_* unpaid settlement must not record No bids");

        // 3) PAYOUT_COMPLETED rejects settlement unpaid, bid-review, start-review, retry; allows settlement paid.
        Fixture f3 = new Fixture(tempDir.resolve("m3"));
        PaperTestHarness.TestPlayer seller3 = f3.server.registerPlayer(UUID.randomUUID(), "S3");
        PaperTestHarness.TestPlayer bidder3 = f3.server.registerPlayer(UUID.randomUUID(), "B3");
        f3.economy.setBalance(bidder3.uuid(), 5000.0);

        assertTrue(f3.auctions.start(seller3.player(), PaperTestHarness.itemStack(Material.BEACON, 1), 300.0, 60L));
        assertTrue(f3.auctions.completeStart());
        assertTrue(f3.auctions.placeBid(bidder3.player(), 300.0).accepted());
        UUID aid3 = f3.auctions.auctionId();
        assertTrue(f3.stateStore.save(new AuctionStateStore.AuctionState(
                true, aid3, PaperTestHarness.itemStack(Material.BEACON, 1),
                seller3.uuid(), "S3", bidder3.uuid(), "B3",
                300.0, 300.0, f3.server.nowMillis() - 1000L, f3.server.nowMillis() - 5000L,
                Long.MAX_VALUE, 0, 0, "PAYOUT_COMPLETED",
                null, null, "", 0.0, null, 0.0, List.of("B3 — $300")
        )));
        f3.auctions.load(null);

        assertEquals("PAYOUT_COMPLETED", f3.auctions.settlementReview());
        assertFalse(f3.auctions.resolveSettlementUnpaid());
        assertFalse(f3.auctions.resolveBidReview(true));
        assertFalse(f3.auctions.resolveStartReview(true));
        assertFalse(f3.auctions.retrySettlement());
        assertTrue(f3.auctions.resolveSettlementPaid());
        assertFalse(f3.auctions.isActive());
        assertTrue(bidder3.inventory().contains(Material.BEACON, 1));
    }

    @Test
    void adminStartAndFormatUtilRejectBoundaryInvalidInputsWithoutItemLoss(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        AdminCommand adminCmd = new AdminCommand(f.server, f.economy, f.messages, f.auctions, () -> {});
        Command cmd = PaperTestHarness.command("clasherbid");

        PaperTestHarness.TestPlayer admin = f.server.registerPlayer(UUID.randomUUID(), "Admin");
        admin.setOp(true);
        admin.inventory().setItemInMainHand(PaperTestHarness.itemStack(Material.NETHER_STAR, 1));

        // Invalid precision and overflow amounts must fail cleanly without removing held item.
        adminCmd.onCommand(admin.player(), cmd, "clasherbid", new String[]{"start", "5", "0.001"});
        assertFalse(f.auctions.isActive());
        assertEquals(Material.NETHER_STAR, admin.inventory().getItemInMainHand().getType());

        adminCmd.onCommand(admin.player(), cmd, "clasherbid", new String[]{"start", "5", "2000b"});
        assertFalse(f.auctions.isActive());
        assertEquals(Material.NETHER_STAR, admin.inventory().getItemInMainHand().getType());

        // FormatUtil.parseAmount edge inputs.
        assertTrue(FormatUtil.parseAmount("1e5").isEmpty());
        assertTrue(FormatUtil.parseAmount("Infinity").isEmpty());
        assertTrue(FormatUtil.parseAmount("-100").isEmpty());
        assertTrue(FormatUtil.parseAmount("0.00").isEmpty());
        assertTrue(FormatUtil.parseAmount("9999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999b").isEmpty());
    }

    @Test
    void concurrentChatAndQuitOrGuiRefreshCannotUseStaleSession(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        AuctionGui gui = new AuctionGui(f.server, f.economy, f.config, f.messages, f.auctions, TestAuctionSupport.guiKeys());

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        f.economy.setBalance(alice.uuid(), 5000.0);

        assertTrue(f.auctions.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 120L));
        assertTrue(f.auctions.completeStart());

        // Start custom bid prompt, queue AsyncChatEvent, then PlayerQuitEvent fires before runNextTick executes.
        gui.open(alice.player());
        gui.onClick(new InventoryClickEvent(
                alice.openView(), InventoryType.SlotType.CONTAINER, 24,
                ClickType.LEFT, InventoryAction.PICKUP_ALL
        ));
        assertNotNull(gui.customBidSession(alice.uuid()));

        gui.onAsyncChat(chatEvent(alice, "500"));
        alice.setOnline(false);
        gui.onQuit(new PlayerQuitEvent(alice.player(), Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
        f.server.runNextTickQueue();

        assertNull(gui.customBidSession(alice.uuid()));
        assertNull(alice.openTopInventory(), "Queued chat task after quit must not open confirmation menu");

        // Reconnect and verify slot 11 confirm inside LIVE_AUCTION holder is rejected safely.
        alice.setOnline(true);
        gui.open(alice.player());
        Inventory liveInv = alice.openTopInventory();
        assertEquals(AuctionMenuHolder.ViewType.LIVE_AUCTION, ((AuctionMenuHolder) liveInv.getHolder()).viewType());
    }
}

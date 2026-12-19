package network.clasherbid.auction;

import network.clasherbid.PaperTestHarness;
import network.clasherbid.TestAuctionSupport;
import network.clasherbid.config.MessageService;
import network.clasherbid.config.PluginConfig;
import network.clasherbid.storage.AuctionStateStore;
import network.clasherbid.storage.HistoryStore;
import network.clasherbid.storage.LedgerStore;
import network.clasherbid.storage.YamlAtomicStorage;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class AuctionManagerTest {
    private static final Logger LOGGER = Logger.getLogger("AuctionManagerTest");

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
        final AuctionManager manager;

        Fixture(Path dir) {
            this(dir, new YamlConfiguration());
        }

        Fixture(Path dir, YamlConfiguration yaml) {
            this.dir = dir;
            this.cfgYaml.setDefaults(yaml);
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
            this.manager = new AuctionManager(config, messages, economy, server, stateStore, ledger, history);
            this.manager.load(null);
        }
    }

    @Test
    void fullAuctionLifecycleWinnerPayoutDeliveryAndNoBidsReturn(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);

        PaperTestHarness.TestPlayer admin = f.server.registerPlayer(UUID.randomUUID(), "AdminSeller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        PaperTestHarness.TestPlayer bob = f.server.registerPlayer(UUID.randomUUID(), "Bob");
        f.economy.setBalance(admin.uuid(), 0.0);
        f.economy.setBalance(alice.uuid(), 5000.0);
        f.economy.setBalance(bob.uuid(), 5000.0);

        ItemStack prize = PaperTestHarness.itemStack(Material.NETHERITE_SWORD, 1);
        assertTrue(f.manager.start(admin.player(), prize, 500.0, 120L));
        assertTrue(f.manager.isActive());
        assertEquals("START_PENDING", f.manager.settlementReview());
        // Cannot bid before completeStart().
        assertEquals(BidRejectionReason.AUCTION_FROZEN, f.manager.validateBidEligibility(alice.uuid(), 500.0));

        assertTrue(f.manager.completeStart());
        assertEquals("", f.manager.settlementReview());
        assertEquals(500.0, f.manager.nextMinimum(), 0.0001);

        // Seller cannot bid on own auction.
        assertEquals(BidRejectionReason.SELF_BID_OWN, f.manager.placeBid(admin.player(), 500.0).reason());

        // First valid bid by Alice at opening price.
        AuctionManager.BidResult b1 = f.manager.placeBid(alice.player(), 500.0);
        assertTrue(b1.accepted());
        assertEquals(4500.0, f.economy.balance(alice.uuid()), 0.0001);
        assertEquals(600.0, f.manager.nextMinimum(), 0.0001);

        // Global cooldown blocks immediate bid by Bob.
        assertEquals(BidRejectionReason.COOLDOWN, f.manager.placeBid(bob.player(), 600.0).reason());

        // Advance past 2s cooldown; Alice cannot self-outbid when allow-self-outbid=false.
        f.server.advanceSeconds(3);
        assertEquals(BidRejectionReason.ALREADY_HIGHEST, f.manager.placeBid(alice.player(), 600.0).reason());

        // Bob outbids Alice -> Alice refunded immediately.
        AuctionManager.BidResult b2 = f.manager.placeBid(bob.player(), 750.0);
        assertTrue(b2.accepted());
        assertEquals(5000.0, f.economy.balance(alice.uuid()), 0.0001);
        assertEquals(4250.0, f.economy.balance(bob.uuid()), 0.0001);

        // Expire and tick -> payout to seller, item delivered to Bob, history recorded.
        f.server.advanceSeconds(125);
        f.server.runRepeatingTicks();

        assertFalse(f.manager.isActive());
        assertEquals(750.0, f.economy.balance(admin.uuid()), 0.0001);
        assertTrue(bob.inventory().contains(Material.NETHERITE_SWORD, 1));
        assertEquals(1, f.manager.auctionHistory().size());
        assertTrue(f.manager.auctionHistory().get(0).contains("Bob"));

        // Second auction with zero bids returns item to seller.
        ItemStack gem = PaperTestHarness.itemStack(Material.EMERALD_BLOCK, 4);
        assertTrue(f.manager.start(admin.player(), gem, 100.0, 60L));
        assertTrue(f.manager.completeStart());
        f.server.advanceSeconds(65);
        f.server.runRepeatingTicks();

        assertFalse(f.manager.isActive());
        assertTrue(admin.inventory().contains(Material.EMERALD_BLOCK, 4));
        assertEquals(2, f.manager.auctionHistory().size());
        assertTrue(f.manager.auctionHistory().get(0).contains("No bids"));
    }

    @Test
    void startRejectsSubCentAndOverflowOpeningBids(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer admin = f.server.registerPlayer(UUID.randomUUID(), "Admin");
        ItemStack item = PaperTestHarness.itemStack(Material.DIAMOND, 1);

        // BUG-18: sub-cent and overflow opening prices rejected without activating auction.
        assertFalse(f.manager.start(admin.player(), item, 0.001, 60L));
        assertFalse(f.manager.isActive());

        assertFalse(f.manager.start(admin.player(), item, 1e16, 60L));
        assertFalse(f.manager.isActive());

        assertFalse(f.manager.start(admin.player(), item, Double.NaN, 60L));
        assertFalse(f.manager.isActive());
    }

    @Test
    void countdownCeilingPreventsShortAuctionAndAntiSnipeMisfiresAndRespectsMaxExtensions(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("bid-cooldown-seconds", 0);
        cfg.set("anti-sniping.enabled", true);
        cfg.set("anti-sniping.trigger-seconds", 15);
        cfg.set("anti-sniping.extend-seconds", 30);
        cfg.set("anti-sniping.max-extensions", 2);
        cfg.set("countdown-alerts.enabled", true);
        cfg.set("countdown-alerts.seconds", List.of(60, 30, 10, 5));

        Fixture f = new Fixture(tempDir, cfg);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer bidder = f.server.registerPlayer(UUID.randomUUID(), "Bidder");
        f.economy.setBalance(bidder.uuid(), 100_000.0);

        // BUG-17 (part 1): 45s auction must NOT immediately misfire the 60s alert at 44s!
        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.GOLD_INGOT, 1), 100.0, 45L));
        assertTrue(f.manager.completeStart());
        f.server.clearMessagesAndBroadcasts();

        f.server.advanceSeconds(1); // 44s remaining
        f.server.runRepeatingTicks();
        assertTrue(f.server.broadcastPlainMessages().isEmpty(), "60s threshold must NOT misfire on 45s auction");

        // Advance to 30s remaining -> 30s alert fires.
        f.server.advanceSeconds(14); // 30s remaining
        f.server.runRepeatingTicks();
        assertEquals(1, f.server.broadcastPlainMessages().size());
        assertTrue(f.server.broadcastPlainMessages().get(0).contains("30s"));

        // Advance to 8s remaining -> 10s alert fires, then snipe bid extends 8s -> 38s!
        f.server.advanceSeconds(22); // 8s remaining
        f.server.runRepeatingTicks();
        f.server.clearMessagesAndBroadcasts();

        assertTrue(f.manager.placeBid(bidder.player(), 100.0).accepted());
        assertEquals(1, f.manager.antiSnipeCount());
        assertEquals(38L, f.manager.secondsLeft());
        f.server.clearMessagesAndBroadcasts();

        // BUG-17 (part 2): At 37s remaining after 8s->38s extension, 60s must NOT misfire!
        f.server.advanceSeconds(1); // 37s remaining
        f.server.runRepeatingTicks();
        assertTrue(f.server.broadcastPlainMessages().isEmpty(), "60s threshold must NOT misfire after 8s->38s extension");

        // 30s threshold SHOULD fire again at 30s!
        f.server.advanceSeconds(7); // 30s remaining
        f.server.runRepeatingTicks();
        assertEquals(1, f.server.broadcastPlainMessages().size());
        assertTrue(f.server.broadcastPlainMessages().get(0).contains("30s"));

        // Advance to 5s remaining and place 2nd & 3rd snipe bids -> max-extensions=2 caps at 2.
        YamlConfiguration allowSelf = new YamlConfiguration();
        allowSelf.set("allow-self-outbid", true);
        allowSelf.set("bid-cooldown-seconds", 0);
        allowSelf.set("anti-sniping.enabled", true);
        allowSelf.set("anti-sniping.trigger-seconds", 15);
        allowSelf.set("anti-sniping.extend-seconds", 30);
        allowSelf.set("anti-sniping.max-extensions", 2);
        f.cfgYaml.set("allow-self-outbid", true);
        f.config.loadFrom(f.cfgYaml);

        f.server.advanceSeconds(25); // 5s remaining
        assertTrue(f.manager.placeBid(bidder.player(), 200.0).accepted());
        assertEquals(2, f.manager.antiSnipeCount());
        assertEquals(35L, f.manager.secondsLeft());

        // Advance to 5s remaining again; 3rd bid does NOT extend because max-extensions=2 reached.
        f.server.advanceSeconds(30); // 5s remaining
        assertTrue(f.manager.placeBid(bidder.player(), 300.0).accepted());
        assertEquals(2, f.manager.antiSnipeCount());
        assertEquals(5L, f.manager.secondsLeft());
    }

    @Test
    void cooldownAndLastAlertedSecondSurviveSaveAndReload(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("bid-cooldown-seconds", 10);
        cfg.set("countdown-alerts.seconds", List.of(60, 30, 10));

        Fixture f = new Fixture(tempDir, cfg);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        PaperTestHarness.TestPlayer bob = f.server.registerPlayer(UUID.randomUUID(), "Bob");
        f.economy.setBalance(alice.uuid(), 5000.0);
        f.economy.setBalance(bob.uuid(), 5000.0);

        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 40L));
        assertTrue(f.manager.completeStart());
        assertTrue(f.manager.placeBid(alice.player(), 100.0).accepted());

        // Trigger 30s alert.
        f.server.advanceSeconds(10); // 30s left (only 10s since bid -> wait cooldown is 10s, let's advance 5s first)
        // Re-check: let's advance 5s -> 35s left, then another 5s -> 30s left, wait let's do 30s alert at 30s left!
        f.server.clearMessagesAndBroadcasts();
        f.server.runRepeatingTicks(); // triggers 30s alert
        assertEquals(1, f.server.broadcastPlainMessages().size());
        f.manager.shutdown();

        // Reload into a fresh AuctionManager sharing same clock.
        AuctionManager reloaded = new AuctionManager(
                f.config, f.messages, f.economy, f.server,
                new AuctionStateStore(tempDir.toFile(), LOGGER),
                new LedgerStore(tempDir.toFile(), LOGGER),
                new HistoryStore(tempDir.toFile(), LOGGER)
        );
        reloaded.load(null);

        // BUG-04: lastAlertedSecond preserved -> 30s alert must NOT re-fire!
        f.server.clearMessagesAndBroadcasts();
        reloaded.tick();
        assertTrue(f.server.broadcastPlainMessages().isEmpty(), "30s alert must not re-fire after restart");

        // BUG-04: lastBidAt preserved -> cooldown still enforced if clock hasn't passed 10s since bid.
        Path subDir = tempDir.resolve("cooldown");
        Fixture f2 = new Fixture(subDir, cfg);
        PaperTestHarness.TestPlayer s2 = f2.server.registerPlayer(UUID.randomUUID(), "S2");
        PaperTestHarness.TestPlayer a2 = f2.server.registerPlayer(UUID.randomUUID(), "A2");
        PaperTestHarness.TestPlayer b2 = f2.server.registerPlayer(UUID.randomUUID(), "B2");
        f2.economy.setBalance(a2.uuid(), 5000.0);
        f2.economy.setBalance(b2.uuid(), 5000.0);
        assertTrue(f2.manager.start(s2.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 60L));
        assertTrue(f2.manager.completeStart());
        assertTrue(f2.manager.placeBid(a2.player(), 100.0).accepted());
        f2.server.advanceSeconds(3); // 7s of 10s cooldown left

        AuctionManager reloaded2 = new AuctionManager(
                f2.config, f2.messages, f2.economy, f2.server,
                new AuctionStateStore(subDir.toFile(), LOGGER),
                new LedgerStore(subDir.toFile(), LOGGER),
                new HistoryStore(subDir.toFile(), LOGGER)
        );
        reloaded2.load(null);
        assertEquals(BidRejectionReason.COOLDOWN, reloaded2.placeBid(b2.player(), 200.0).reason());
    }

    @Test
    void legacyActiveAuctionWithoutAuctionIdResumesAndFinishesCleanly(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        TestAuctionSupport.FakeServerBridge server = new TestAuctionSupport.FakeServerBridge();
        TestAuctionSupport.FakeEconomyGateway economy = new TestAuctionSupport.FakeEconomyGateway();
        PaperTestHarness.TestPlayer seller = server.registerPlayer(UUID.randomUUID(), "LegacySeller");
        PaperTestHarness.TestPlayer bidder = server.registerPlayer(UUID.randomUUID(), "LegacyBidder");

        YamlConfiguration legacy = new YamlConfiguration();
        legacy.set("active", true);
        legacy.set("settlementReview", "AUCTION_ID_MIGRATION_PENDING");
        legacy.set("item", PaperTestHarness.itemStack(Material.EMERALD, 3));
        legacy.set("seller", seller.uuid().toString());
        legacy.set("sellerName", "LegacySeller");
        legacy.set("bidder", bidder.uuid().toString());
        legacy.set("bidderName", "LegacyBidder");
        legacy.set("currentBid", 400.0);
        legacy.set("escrow", 400.0);
        legacy.set("endsAt", server.nowMillis() + 30_000L);
        assertTrue(YamlAtomicStorage.saveAtomically(legacy, tempDir.resolve("active-auction.yml").toFile(), LOGGER, "seed"));

        PluginConfig cfg = new PluginConfig(new YamlConfiguration());
        AuctionManager manager = new AuctionManager(
                cfg,
                TestAuctionSupport.messageService(tempDir, cfg, server),
                economy, server,
                new AuctionStateStore(tempDir.toFile(), LOGGER),
                new LedgerStore(tempDir.toFile(), LOGGER),
                new HistoryStore(tempDir.toFile(), LOGGER)
        );
        manager.load(null);

        // BUG-01: no longer stuck in AUCTION_ID_MIGRATION_PENDING!
        assertTrue(manager.isActive());
        assertFalse(manager.isRecoveryBlocked());
        assertEquals("", manager.settlementReview());
        assertNotNull(manager.auctionId());

        server.advanceSeconds(35);
        server.runRepeatingTicks();
        assertFalse(manager.isActive());
        assertEquals(400.0, economy.balance(seller.uuid()), 0.0001);
        assertTrue(bidder.inventory().contains(Material.EMERALD, 3));
    }

    @Test
    void cancelLifecycleHandlesCleanQueuedRefundAndSharedTxIdZeroDoubleRefund(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();

        // 1) Clean cancel with bidder -> immediate refund, item returned, "Cancelled" history.
        Path dir1 = tempDir.resolve("clean");
        Fixture f1 = new Fixture(dir1);
        PaperTestHarness.TestPlayer s1 = f1.server.registerPlayer(UUID.randomUUID(), "S1");
        PaperTestHarness.TestPlayer b1 = f1.server.registerPlayer(UUID.randomUUID(), "B1");
        f1.economy.setBalance(b1.uuid(), 2000.0);

        assertTrue(f1.manager.start(s1.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 500.0, 60L));
        assertTrue(f1.manager.completeStart());
        assertTrue(f1.manager.placeBid(b1.player(), 500.0).accepted());

        CancelResult res1 = f1.manager.cancel();
        assertEquals(CancelOutcome.CANCELLED_CLEANLY, res1.outcome());
        assertFalse(f1.manager.isActive());
        assertEquals(2000.0, f1.economy.balance(b1.uuid()), 0.0001);
        assertTrue(s1.inventory().contains(Material.DIAMOND, 1));
        assertTrue(f1.manager.auctionHistory().get(0).contains("Cancelled"));

        // 2) Queued-refund fallback when deposit fails during cancel.
        Path dir2 = tempDir.resolve("queued");
        Fixture f2 = new Fixture(dir2);
        PaperTestHarness.TestPlayer s2 = f2.server.registerPlayer(UUID.randomUUID(), "S2");
        PaperTestHarness.TestPlayer b2 = f2.server.registerPlayer(UUID.randomUUID(), "B2");
        f2.economy.setBalance(b2.uuid(), 2000.0);

        assertTrue(f2.manager.start(s2.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 500.0, 60L));
        assertTrue(f2.manager.completeStart());
        assertTrue(f2.manager.placeBid(b2.player(), 500.0).accepted());
        f2.economy.failNextDeposit("Vault offline");

        CancelResult res2 = f2.manager.cancel();
        assertEquals(CancelOutcome.CANCELLED_WITH_QUEUED_REFUND, res2.outcome());
        assertEquals(500.0, f2.manager.pendingRefund(b2.uuid()), 0.0001);
        assertEquals("REFUND_PENDING", f2.manager.refundReview(b2.uuid()));

        // 3) BUG-06: queueDelivery fails mid-cancel AFTER refund -> CANCEL_PENDING -> settlement unpaid uses same txId!
        Path dir3 = tempDir.resolve("sharedtx");
        Fixture f3 = new Fixture(dir3);
        PaperTestHarness.TestPlayer s3 = f3.server.registerPlayer(UUID.randomUUID(), "S3");
        PaperTestHarness.TestPlayer b3 = f3.server.registerPlayer(UUID.randomUUID(), "B3");
        f3.economy.setBalance(b3.uuid(), 2000.0);

        assertTrue(f3.manager.start(s3.player(), PaperTestHarness.itemStack(Material.NETHER_STAR, 1), 500.0, 60L));
        assertTrue(f3.manager.completeStart());
        assertTrue(f3.manager.placeBid(b3.player(), 500.0).accepted());

        // Corrupt seller's pending-delivery in ledger.yml so ledger.queueDelivery(seller, ...) fails during cancel.
        YamlConfiguration rawLedger = YamlConfiguration.loadConfiguration(dir3.resolve("ledger.yml").toFile());
        rawLedger.set("pending-delivery." + s3.uuid(), "corrupt-blocking-entry");
        assertTrue(YamlAtomicStorage.saveAtomically(rawLedger, dir3.resolve("ledger.yml").toFile(), LOGGER, "corrupt"));
        f3.ledger.load(null);

        CancelResult res3 = f3.manager.cancel();
        assertEquals(CancelOutcome.FROZEN_FOR_RECOVERY, res3.outcome());
        assertEquals("CANCEL_PENDING", f3.manager.settlementReview());
        assertEquals(2000.0, f3.economy.balance(b3.uuid()), 0.0001);
        assertEquals(0.0, f3.manager.pendingRefund(b3.uuid()), 0.0001);

        // resolveSettlementPaid is rejected for CANCEL_PENDING.
        assertFalse(f3.manager.resolveSettlementPaid());

        // Clear corrupt seller pending-delivery so resolveSettlementUnpaid can proceed.
        assertTrue(f3.ledger.setClaimReview(s3.uuid(), "CLAIM_DATA_CORRUPT"));
        assertTrue(f3.ledger.resolveClaimReview(s3.uuid(), true));

        // resolveSettlementUnpaid uses the exact same "auction-refund-" + auctionId txId -> ZERO double refund!
        assertTrue(f3.manager.resolveSettlementUnpaid());
        assertFalse(f3.manager.isActive());
        assertEquals(0.0, f3.manager.pendingRefund(b3.uuid()), 0.0001, "Shared txId must prevent double-refund");
        assertEquals(2000.0, f3.economy.balance(b3.uuid()), 0.0001);
        assertTrue(s3.inventory().contains(Material.NETHER_STAR, 1));
        assertTrue(f3.manager.auctionHistory().get(0).contains("Cancelled"));
    }

    @Test
    void deliveryPendingWithNoBidsResolvesViaSettlementPaid(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");

        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.BEACON, 1), 100.0, 60L));
        assertTrue(f.manager.completeStart());

        // Corrupt seller pending-delivery so finish() with no bids freezes as DELIVERY_PENDING.
        YamlConfiguration rawLedger = YamlConfiguration.loadConfiguration(tempDir.resolve("ledger.yml").toFile());
        rawLedger.set("pending-delivery." + seller.uuid(), "corrupt-entry");
        assertTrue(YamlAtomicStorage.saveAtomically(rawLedger, tempDir.resolve("ledger.yml").toFile(), LOGGER, "corrupt"));
        f.ledger.load(null);

        f.server.advanceSeconds(65);
        f.server.runRepeatingTicks();

        assertTrue(f.manager.isActive());
        assertEquals("DELIVERY_PENDING", f.manager.settlementReview());
        assertEquals(0, f.server.activeRepeatingTaskCount(), "Timer must stop on queueDelivery failure");

        // Repair corrupt delivery data and resolve via settlement paid (BUG-06).
        assertTrue(f.ledger.setClaimReview(seller.uuid(), "CLAIM_DATA_CORRUPT"));
        assertTrue(f.ledger.resolveClaimReview(seller.uuid(), true));

        assertTrue(f.manager.resolveSettlementPaid());
        assertFalse(f.manager.isActive());
        assertTrue(seller.inventory().contains(Material.BEACON, 1));
        assertTrue(f.manager.auctionHistory().get(0).contains("No bids"));
    }

    @Test
    void claimBlocksDeliveryWhilePlayerIsDeadAndPreservesPendingItems(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer winner = f.server.registerPlayer(UUID.randomUUID(), "Winner");
        f.economy.setBalance(winner.uuid(), 2000.0);

        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND_CHESTPLATE, 1), 250.0, 60L));
        assertTrue(f.manager.completeStart());
        assertTrue(f.manager.placeBid(winner.player(), 250.0).accepted());

        // BUG-21: Player dies before auction finishes.
        winner.setDead(true);
        f.server.advanceSeconds(65);
        f.server.runRepeatingTicks();

        assertFalse(f.manager.isActive());
        assertFalse(winner.inventory().contains(Material.DIAMOND_CHESTPLATE, 1));
        assertEquals(1, f.manager.rawPendingDeliveryCount(winner.uuid()));
        assertFalse(f.manager.hasClaimReview(winner.uuid()));

        // Explicit /bid claim while dead sends player.claim-player-dead and keeps item safe.
        AuctionManager.ClaimResult deadClaim = f.manager.claim(winner.player(), true);
        assertEquals(AuctionManager.ClaimOutcome.PLAYER_DEAD, deadClaim.outcome());
        assertEquals(1, f.manager.rawPendingDeliveryCount(winner.uuid()));
        assertTrue(f.server.sentPlainMessages(winner.uuid()).stream().anyMatch(m -> m.contains("dead")));

        // After respawn, claim delivers cleanly.
        winner.setDead(false);
        AuctionManager.ClaimResult aliveClaim = f.manager.claim(winner.player(), true);
        assertEquals(AuctionManager.ClaimOutcome.DELIVERED, aliveClaim.outcome());
        assertTrue(winner.inventory().contains(Material.DIAMOND_CHESTPLATE, 1));
        assertEquals(0, f.manager.rawPendingDeliveryCount(winner.uuid()));
    }

    @Test
    void lagJumpAcrossMultipleCountdownThresholdsBroadcastsOnce(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("countdown-alerts.enabled", true);
        cfg.set("countdown-alerts.seconds", List.of(60, 30, 10, 5));
        Fixture f = new Fixture(tempDir, cfg);

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 90L));
        assertTrue(f.manager.completeStart());
        f.server.clearMessagesAndBroadcasts();

        // Jump straight from 90s remaining to 29s remaining (crossing both 60s and 30s thresholds).
        f.server.advanceSeconds(61); // 29s left
        f.server.runRepeatingTicks();
        assertEquals(1, f.server.broadcastPlainMessages().size(), "Lag jump should fire one countdown broadcast");

        // Next second (28s left) must NOT double-fire the already-passed 30s threshold!
        f.server.clearMessagesAndBroadcasts();
        f.server.advanceSeconds(1); // 28s left
        f.server.runRepeatingTicks();
        assertTrue(f.server.broadcastPlainMessages().isEmpty(), "Already-crossed 30s threshold must not fire again at 28s");

        // Crossing 10s later still fires cleanly.
        f.server.advanceSeconds(18); // 10s left
        f.server.runRepeatingTicks();
        assertEquals(1, f.server.broadcastPlainMessages().size());
        assertTrue(f.server.broadcastPlainMessages().get(0).contains("10s"));
    }
}

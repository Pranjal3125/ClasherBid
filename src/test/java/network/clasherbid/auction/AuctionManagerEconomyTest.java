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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class AuctionManagerEconomyTest {
    private static final Logger LOGGER = Logger.getLogger("AuctionManagerEconomyTest");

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
    void insufficientBalancePreflightAvoidsBidPendingDiskWrite(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer broke = f.server.registerPlayer(UUID.randomUUID(), "BrokeBidder");
        f.economy.setBalance(broke.uuid(), 50.0);

        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 200.0, 60L));
        assertTrue(f.manager.completeStart());

        // BUG-02: preflight rejects before touching Vault or writing BID_PENDING.
        AuctionManager.BidResult res = f.manager.placeBid(broke.player(), 200.0);
        assertFalse(res.accepted());
        assertEquals(BidRejectionReason.INSUFFICIENT_BALANCE, res.reason());
        assertEquals(0, f.economy.withdrawCalls());
        assertEquals("", f.manager.settlementReview());
    }

    @Test
    void rollsBackAntiSnipeDeadlineAndAlertsWhenBidPendingAcceptedPersistFails(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("anti-sniping.enabled", true);
        cfg.set("anti-sniping.trigger-seconds", 15);
        cfg.set("anti-sniping.extend-seconds", 30);
        cfg.set("countdown-alerts.seconds", List.of(60, 30, 10, 5));

        Fixture f = new Fixture(tempDir, cfg);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer bidder = f.server.registerPlayer(UUID.randomUUID(), "Bidder");
        f.economy.setBalance(bidder.uuid(), 5000.0);

        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.NETHERITE_INGOT, 1), 500.0, 40L));
        assertTrue(f.manager.completeStart());
        f.server.advanceSeconds(32); // 8s left -> within anti-snipe trigger window
        long expectedEndsAtBeforeSnipe = f.manager.snapshot().endsAtMillis();

        // After Vault withdraw succeeds, replace active-auction.yml with a non-empty dir so line-531 persist() fails.
        f.economy.onNextWithdrawSuccess(() -> {
            try {
                Path statePath = tempDir.resolve("active-auction.yml");
                Files.deleteIfExists(statePath);
                Files.createDirectory(statePath);
                Files.writeString(statePath.resolve("lock.txt"), "fail-save", StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        });

        // BUG-02: anti-snipe mutation (endsAt, antiSnipeCount, lastAlertedSecond) must roll back on persist() failure.
        AuctionManager.BidResult res = f.manager.placeBid(bidder.player(), 500.0);
        assertFalse(res.accepted());
        assertEquals(BidRejectionReason.PERSISTENCE_ERROR, res.reason());
        assertEquals("BID_PENDING_ACCEPTED", f.manager.settlementReview());
        assertEquals(0, f.manager.antiSnipeCount());
        assertEquals(expectedEndsAtBeforeSnipe, f.manager.snapshot().endsAtMillis());
    }

    @Test
    void uncertainBidResolvesViaBidReviewPaidAndUnpaidAndHandlesBidPendingAccepted(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("bid-cooldown-seconds", 5);
        Fixture f = new Fixture(tempDir, cfg);

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer alice = f.server.registerPlayer(UUID.randomUUID(), "Alice");
        PaperTestHarness.TestPlayer bob = f.server.registerPlayer(UUID.randomUUID(), "Bob");
        f.economy.setBalance(alice.uuid(), 5000.0);
        f.economy.setBalance(bob.uuid(), 5000.0);

        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND_AXE, 1), 100.0, 120L));
        assertTrue(f.manager.completeStart());
        assertTrue(f.manager.placeBid(alice.player(), 100.0).accepted());
        f.server.advanceSeconds(6);

        // 1) Uncertain withdrawal -> BID_PENDING -> resolveBidReview(false) discards cleanly.
        f.economy.uncertainNextWithdraw("timeout");
        AuctionManager.BidResult uncertain1 = f.manager.placeBid(bob.player(), 250.0);
        assertEquals(BidRejectionReason.ECONOMY_UNCERTAIN, uncertain1.reason());
        assertEquals("BID_PENDING", f.manager.settlementReview());

        assertTrue(f.manager.resolveBidReview(false));
        assertEquals("", f.manager.settlementReview());
        assertEquals(alice.uuid(), f.manager.highestBidder());
        assertNull(f.stateStore.load().state().pendingBidTransactionId());

        // 2) BUG-03: Uncertain withdrawal -> BID_PENDING -> resolveBidReview(true) updates lastBidAt, refunds Alice, clears txId.
        f.server.advanceSeconds(10);
        long reviewTime = f.server.nowMillis();
        f.economy.uncertainNextWithdraw("timeout");
        assertEquals(BidRejectionReason.ECONOMY_UNCERTAIN, f.manager.placeBid(bob.player(), 300.0).reason());

        assertTrue(f.manager.resolveBidReview(true));
        assertEquals("", f.manager.settlementReview());
        assertEquals(bob.uuid(), f.manager.highestBidder());
        assertEquals(300.0, f.manager.currentBid(), 0.0001);
        assertEquals(reviewTime, f.manager.lastBidAt());
        assertEquals(5000.0, f.economy.balance(alice.uuid()), 0.0001);
        assertNull(f.stateStore.load().state().pendingBidTransactionId());

        // 3) BUG-03: BID_PENDING_ACCEPTED loaded from disk rejects paid=false and completes on paid=true (refunding pendingRefundPlayer).
        UUID txId = UUID.randomUUID();
        AuctionStateStore.AuctionState acceptedCrash = new AuctionStateStore.AuctionState(
                true, f.manager.auctionId(), PaperTestHarness.itemStack(Material.DIAMOND_AXE, 1),
                seller.uuid(), "Seller", bob.uuid(), "Bob",
                400.0, 400.0, f.server.nowMillis() + 60_000L, f.server.nowMillis(), Long.MAX_VALUE, 0, 0,
                "BID_PENDING_ACCEPTED", null, txId, "", 0.0, alice.uuid(), 150.0, List.of("Bob — $400")
        );
        assertTrue(f.stateStore.save(acceptedCrash));
        f.manager.load(null);

        assertEquals("BID_PENDING_ACCEPTED", f.manager.settlementReview());
        assertFalse(f.manager.resolveBidReview(false), "BID_PENDING_ACCEPTED must reject paid=false");
        assertTrue(f.manager.resolveBidReview(true));
        assertEquals("", f.manager.settlementReview());
        assertEquals(5150.0, f.economy.balance(alice.uuid()), 0.0001);
        assertNull(f.stateStore.load().state().pendingBidTransactionId());
    }

    @Test
    void placeBidRejectsAboveMaxAndInvalidPrecisionAmounts(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        Fixture f = new Fixture(tempDir);
        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer bidder = f.server.registerPlayer(UUID.randomUUID(), "RichBidder");
        f.economy.setBalance(bidder.uuid(), 1e18);

        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.GOLD_BLOCK, 1), 100.0, 60L));
        assertTrue(f.manager.completeStart());

        // BUG-05: overflow > max-bid-amount (1e12) and sub-cent precision (100.001) rejected cleanly.
        assertEquals(BidRejectionReason.ABOVE_MAXIMUM, f.manager.placeBid(bidder.player(), 2e12).reason());
        assertEquals(BidRejectionReason.INVALID_PRECISION, f.manager.placeBid(bidder.player(), 100.001).reason());
        assertEquals(0, f.economy.withdrawCalls());
    }

    @Test
    void payoutFailuresHandleInvalidAccountBoundedRetriesAndHistoryBeforeClaimOrdering(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();

        // 1) BUG-07: PAYOUT_ACCOUNT_INVALID stops timer immediately, then retrySettlement() resumes after config fix.
        Path dir1 = tempDir.resolve("invalid_acct");
        YamlConfiguration cfg1 = new YamlConfiguration();
        cfg1.set("payout-player", "NonExistentBank");
        Fixture f1 = new Fixture(dir1, cfg1);

        PaperTestHarness.TestPlayer seller = f1.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer bidder = f1.server.registerPlayer(UUID.randomUUID(), "Bidder");
        f1.economy.setBalance(bidder.uuid(), 1000.0);

        assertTrue(f1.manager.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 200.0, 60L));
        assertTrue(f1.manager.completeStart());
        assertTrue(f1.manager.placeBid(bidder.player(), 200.0).accepted());

        f1.server.advanceSeconds(65);
        f1.server.runRepeatingTicks();
        assertEquals("PAYOUT_ACCOUNT_INVALID", f1.manager.settlementReview());
        assertEquals(0, f1.server.activeRepeatingTaskCount(), "Timer must stop immediately on PAYOUT_ACCOUNT_INVALID");

        UUID bankId = UUID.randomUUID();
        f1.server.registerKnownOfflinePlayer(bankId, "ValidBank");
        f1.cfgYaml.set("payout-player", "ValidBank");
        f1.config.loadFrom(f1.cfgYaml);

        assertTrue(f1.manager.retrySettlement());
        f1.server.runRepeatingTicks();
        assertFalse(f1.manager.isActive());
        assertEquals(200.0, f1.economy.balance(bankId), 0.0001);

        // 2) BUG-07: Bounded PAYOUT_RETRY transitions to PAYOUT_FAILED after max-attempts=3.
        Path dir2 = tempDir.resolve("bounded_retry");
        YamlConfiguration cfg2 = new YamlConfiguration();
        cfg2.set("payout-retry.max-attempts", 3);
        cfg2.set("payout-retry.delay-seconds", 10);
        Fixture f2 = new Fixture(dir2, cfg2);

        PaperTestHarness.TestPlayer s2 = f2.server.registerPlayer(UUID.randomUUID(), "S2");
        PaperTestHarness.TestPlayer b2 = f2.server.registerPlayer(UUID.randomUUID(), "B2");
        f2.economy.setBalance(b2.uuid(), 1000.0);

        assertTrue(f2.manager.start(s2.player(), PaperTestHarness.itemStack(Material.EMERALD, 1), 300.0, 60L));
        assertTrue(f2.manager.completeStart());
        assertTrue(f2.manager.placeBid(b2.player(), 300.0).accepted());
        f2.economy.failAllDeposits(true);

        f2.server.advanceSeconds(65);
        f2.server.runRepeatingTicks(); // attempt 1 -> PAYOUT_RETRY
        assertEquals("PAYOUT_RETRY", f2.manager.settlementReview());
        assertEquals(1, f2.manager.payoutRetryCount());

        f2.server.advanceSeconds(11);
        f2.server.runRepeatingTicks(); // attempt 2 -> PAYOUT_RETRY
        assertEquals("PAYOUT_RETRY", f2.manager.settlementReview());
        assertEquals(2, f2.manager.payoutRetryCount());

        f2.server.advanceSeconds(11);
        f2.server.runRepeatingTicks(); // attempt 3 -> PAYOUT_FAILED (timer stopped!)
        assertEquals("PAYOUT_FAILED", f2.manager.settlementReview());
        assertEquals(3, f2.manager.payoutRetryCount());
        assertEquals(0, f2.server.activeRepeatingTaskCount());

        // Uncertain PAYOUT_PENDING resolves via paid or unpaid; test PAYOUT_FAILED -> resolveSettlementUnpaid.
        assertTrue(f2.manager.resolveSettlementUnpaid());
        assertFalse(f2.manager.isActive());
        assertEquals(300.0, f2.manager.pendingRefund(b2.uuid()), 0.0001);
        assertTrue(s2.inventory().contains(Material.EMERALD, 1));

        // 3) BUG-07: history.record runs BEFORE claimIfOnline!
        Path dir3 = tempDir.resolve("order_check");
        Fixture f3 = new Fixture(dir3);
        PaperTestHarness.TestPlayer s3 = f3.server.registerPlayer(UUID.randomUUID(), "S3");
        PaperTestHarness.TestPlayer b3 = f3.server.registerPlayer(UUID.randomUUID(), "B3");
        f3.economy.setBalance(b3.uuid(), 1000.0);

        assertTrue(f3.manager.start(s3.player(), PaperTestHarness.itemStack(Material.TOTEM_OF_UNDYING, 1), 400.0, 60L));
        assertTrue(f3.manager.completeStart());
        assertTrue(f3.manager.placeBid(b3.player(), 400.0).accepted());

        // Block auction-history.yml save when deposit succeeds -> finish() must abort before clear() & claimIfOnline()!
        f3.economy.onNextDepositSuccess(() -> {
            try {
                Path histPath = dir3.resolve("auction-history.yml");
                Files.deleteIfExists(histPath);
                Files.createDirectory(histPath);
                Files.writeString(histPath.resolve("lock.txt"), "fail-hist", StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        });
        f3.server.advanceSeconds(65);
        f3.server.runRepeatingTicks();

        assertEquals("PAYOUT_COMPLETED", f3.manager.settlementReview());
        assertFalse(b3.inventory().contains(Material.TOTEM_OF_UNDYING, 1), "Item must NOT be delivered before history.record succeeds");

        // 4) CLAIM_DATA_CORRUPT during finish() leaves PAYOUT_COMPLETED and logs SEVERE directive.
        Path dir4 = tempDir.resolve("corrupt_claim_finish");
        Fixture f4 = new Fixture(dir4);
        PaperTestHarness.TestPlayer s4 = f4.server.registerPlayer(UUID.randomUUID(), "S4");
        PaperTestHarness.TestPlayer b4 = f4.server.registerPlayer(UUID.randomUUID(), "B4");
        f4.economy.setBalance(b4.uuid(), 1000.0);

        assertTrue(f4.manager.start(s4.player(), PaperTestHarness.itemStack(Material.TRIDENT, 1), 400.0, 60L));
        assertTrue(f4.manager.completeStart());
        assertTrue(f4.manager.placeBid(b4.player(), 400.0).accepted());

        YamlConfiguration corruptLedger = new YamlConfiguration();
        corruptLedger.set("pending-delivery." + b4.uuid(), "corrupt");
        assertTrue(YamlAtomicStorage.saveAtomically(corruptLedger, dir4.resolve("ledger.yml").toFile(), LOGGER, "seed"));
        f4.ledger.load(null);

        f4.server.advanceSeconds(65);
        f4.server.runRepeatingTicks();
        assertEquals("PAYOUT_COMPLETED", f4.manager.settlementReview());
        assertTrue(f4.server.severeLogs().stream().anyMatch(log -> log.contains(b4.uuid().toString())));
    }

    @Test
    void selfOutbidNotifiesPlayerWhenRefundIsQueued(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("allow-self-outbid", true);
        cfg.set("bid-cooldown-seconds", 0);
        Fixture f = new Fixture(tempDir, cfg);

        PaperTestHarness.TestPlayer seller = f.server.registerPlayer(UUID.randomUUID(), "Seller");
        PaperTestHarness.TestPlayer selfBidder = f.server.registerPlayer(UUID.randomUUID(), "SelfBidder");
        f.economy.setBalance(selfBidder.uuid(), 5000.0);

        assertTrue(f.manager.start(seller.player(), PaperTestHarness.itemStack(Material.DIAMOND, 1), 100.0, 60L));
        assertTrue(f.manager.completeStart());
        assertTrue(f.manager.placeBid(selfBidder.player(), 100.0).accepted());
        f.server.clearMessagesAndBroadcasts();

        // BUG-20: deposit fails on self-outbid refund -> player receives player.outbid-refund-queued.
        f.economy.failNextDeposit("Vault refund failed");
        assertTrue(f.manager.placeBid(selfBidder.player(), 250.0).accepted());

        assertEquals(100.0, f.manager.pendingRefund(selfBidder.uuid()), 0.0001);
        assertTrue(f.server.sentPlainMessages(selfBidder.uuid()).stream()
                        .anyMatch(msg -> msg.contains("queued for admin recovery")),
                "Self-outbidder must be notified when previous escrow refund is queued");
    }
}

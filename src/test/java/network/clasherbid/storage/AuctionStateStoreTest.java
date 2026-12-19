package network.clasherbid.storage;

import network.clasherbid.PaperTestHarness;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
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

final class AuctionStateStoreTest {
    private static final Logger LOGGER = Logger.getLogger("AuctionStateStoreTest");

    @Test
    void migratesLegacyAuctionMissingAuctionIdAndClearsLegacyMigrationMarker(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        UUID seller = UUID.randomUUID();
        UUID bidder = UUID.randomUUID();
        ItemStack item = PaperTestHarness.itemStack(Material.NETHERITE_SWORD, 1);

        // Seed legacy active-auction.yml without auctionId and with stuck AUCTION_ID_MIGRATION_PENDING.
        YamlConfiguration legacy = new YamlConfiguration();
        legacy.set("active", true);
        legacy.set("settlementReview", "AUCTION_ID_MIGRATION_PENDING");
        legacy.set("item", item);
        legacy.set("seller", seller.toString());
        legacy.set("sellerName", "SellerOne");
        legacy.set("bidder", bidder.toString());
        legacy.set("bidderName", "BidderOne");
        legacy.set("currentBid", 1500.0);
        legacy.set("escrow", 1500.0);
        legacy.set("endsAt", System.currentTimeMillis() + 120_000L);
        assertTrue(YamlAtomicStorage.saveAtomically(legacy, tempDir.resolve("active-auction.yml").toFile(), LOGGER, "seed"));

        AuctionStateStore store = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.LoadOutcome outcome = store.load();

        assertTrue(outcome.exists());
        assertFalse(outcome.corrupt());
        assertFalse(outcome.recoveryBlocked(), "Legacy auctionId migration must NOT deadlock");
        assertTrue(outcome.state().active());
        assertNotNull(outcome.state().auctionId());
        assertEquals("", outcome.state().settlementReview());
        assertFalse(store.isWriteBlocked());

        // Generated auctionId and cleared marker are persisted cleanly.
        AuctionStateStore reloaded = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.LoadOutcome second = reloaded.load();
        assertFalse(second.recoveryBlocked());
        assertEquals(outcome.state().auctionId(), second.state().auctionId());
        assertEquals("", second.state().settlementReview());
    }

    @Test
    void toleratesSelfOutbidConfigChangeAcrossRestartForValidBidPending(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        UUID seller = UUID.randomUUID();
        UUID bidder = UUID.randomUUID();
        UUID auctionId = UUID.randomUUID();
        UUID txId = UUID.randomUUID();
        ItemStack item = PaperTestHarness.itemStack(Material.DIAMOND_PICKAXE, 1);

        AuctionStateStore store = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.AuctionState pendingSelfOutbid = new AuctionStateStore.AuctionState(
                true, auctionId, item, seller, "Seller", bidder, "SameBidder",
                500.0, 500.0, System.currentTimeMillis() + 60_000L,
                System.currentTimeMillis() - 5_000L, 60L, 1, 0,
                "BID_PENDING", bidder, txId, "SameBidder", 750.0, null, 0.0,
                List.of("SameBidder — $500")
        );
        assertTrue(store.save(pendingSelfOutbid));

        AuctionStateStore reloaded = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.LoadOutcome outcome = reloaded.load();
        assertFalse(outcome.recoveryBlocked(), "BID_PENDING where pendingBidder==bidder must not trigger AUCTION_DATA_CORRUPT");
        assertEquals("BID_PENDING", outcome.state().settlementReview());
        assertEquals(bidder, outcome.state().pendingBidder());
        assertEquals(txId, outcome.state().pendingBidTransactionId());
    }

    @Test
    void roundTripsCooldownAlertAntiSnipeAndRetryFieldsAndDefaultsLegacyValues(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        UUID seller = UUID.randomUUID();
        UUID auctionId = UUID.randomUUID();
        ItemStack item = PaperTestHarness.itemStack(Material.ELYTRA, 1);

        AuctionStateStore store = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.AuctionState state = new AuctionStateStore.AuctionState(
                true, auctionId, item, seller, "Admin", null, "",
                1000.0, 0.0, 1_700_000_060_000L,
                1_700_000_012_345L, 30L, 4, 2,
                "PAYOUT_RETRY", null, null, "", 0.0, null, 0.0,
                List.of("Alice — $1,000")
        );
        assertTrue(store.save(state));

        AuctionStateStore reloaded = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.LoadOutcome outcome = reloaded.load();
        assertFalse(outcome.recoveryBlocked());
        assertEquals(1_700_000_012_345L, outcome.state().lastBidAt());
        assertEquals(30L, outcome.state().lastAlertedSecond());
        assertEquals(4, outcome.state().antiSnipeCount());
        assertEquals(2, outcome.state().payoutRetryCount());
        assertEquals("PAYOUT_RETRY", outcome.state().settlementReview());

        // Verify omitted optional fields in older active-auction.yml get safe defaults.
        YamlConfiguration minimal = new YamlConfiguration();
        minimal.set("active", true);
        minimal.set("auctionId", auctionId.toString());
        minimal.set("item", item);
        minimal.set("seller", seller.toString());
        minimal.set("sellerName", "Admin");
        minimal.set("currentBid", 250.0);
        minimal.set("escrow", 0.0);
        minimal.set("endsAt", 1_700_000_100_000L);
        assertTrue(YamlAtomicStorage.saveAtomically(minimal, tempDir.resolve("active-auction.yml").toFile(), LOGGER, "seed"));

        AuctionStateStore legacyStore = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.LoadOutcome legacyOutcome = legacyStore.load();
        assertFalse(legacyOutcome.recoveryBlocked());
        assertEquals(0L, legacyOutcome.state().lastBidAt());
        assertEquals(Long.MAX_VALUE, legacyOutcome.state().lastAlertedSecond());
        assertEquals(0, legacyOutcome.state().antiSnipeCount());
        assertEquals(0, legacyOutcome.state().payoutRetryCount());
    }

    @Test
    void corruptActiveAuctionSetsBlockedFlagsAndRefusesOverwrite(@TempDir Path tempDir) throws IOException {
        PaperTestHarness.ensureServer();
        Path statePath = tempDir.resolve("active-auction.yml");
        String corruptYaml = "active: true\nitem: [broken\n\tbad: :\n";
        Files.writeString(statePath, corruptYaml, StandardCharsets.UTF_8);

        AuctionStateStore store = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.LoadOutcome outcome = store.load();

        assertTrue(outcome.exists());
        assertTrue(outcome.corrupt());
        assertTrue(outcome.recoveryBlocked());
        assertTrue(store.isWriteBlocked());
        assertEquals("AUCTION_DATA_CORRUPT", outcome.state().settlementReview());
        assertFalse(store.save(AuctionStateStore.AuctionState.inactive()));
        assertEquals(corruptYaml, Files.readString(statePath, StandardCharsets.UTF_8));
    }

    @Test
    void integrityCheckFlagsEscrowMismatchAsCorruptAndPreservesFile(@TempDir Path tempDir) throws IOException {
        PaperTestHarness.ensureServer();
        UUID seller = UUID.randomUUID();
        UUID bidder = UUID.randomUUID();

        YamlConfiguration tampered = new YamlConfiguration();
        tampered.set("active", true);
        tampered.set("auctionId", UUID.randomUUID().toString());
        tampered.set("item", PaperTestHarness.itemStack(Material.EMERALD, 1));
        tampered.set("seller", seller.toString());
        tampered.set("sellerName", "Seller");
        tampered.set("bidder", bidder.toString());
        tampered.set("bidderName", "Bidder");
        tampered.set("currentBid", 1000.0);
        tampered.set("escrow", 500.0); // mismatched escrow!
        tampered.set("endsAt", System.currentTimeMillis() + 60_000L);
        assertTrue(YamlAtomicStorage.saveAtomically(tampered, tempDir.resolve("active-auction.yml").toFile(), LOGGER, "seed"));

        String before = Files.readString(tempDir.resolve("active-auction.yml"), StandardCharsets.UTF_8);

        AuctionStateStore store = new AuctionStateStore(tempDir.toFile(), LOGGER);
        AuctionStateStore.LoadOutcome outcome = store.load();
        assertTrue(outcome.recoveryBlocked());
        assertTrue(store.isWriteBlocked());
        assertEquals("AUCTION_DATA_CORRUPT", outcome.state().settlementReview());
        assertFalse(store.save(AuctionStateStore.AuctionState.inactive()));
        assertEquals(before, Files.readString(tempDir.resolve("active-auction.yml"), StandardCharsets.UTF_8));
    }
}

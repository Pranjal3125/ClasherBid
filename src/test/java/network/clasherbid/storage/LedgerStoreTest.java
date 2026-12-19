package network.clasherbid.storage;

import network.clasherbid.PaperTestHarness;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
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

final class LedgerStoreTest {

    @Test
    void refundAccountingIsIdempotentAndGuarded(@TempDir Path tempDir) {
        Logger logger = Logger.getLogger("LedgerStoreTest");
        LedgerStore store = new LedgerStore(tempDir.toFile(), logger);
        store.load(new YamlConfiguration());

        UUID player = UUID.randomUUID();
        assertTrue(store.queueRefund(player, 500.0, "outbid-1"));
        // Same transaction id with same player/amount is idempotent.
        assertTrue(store.queueRefund(player, 500.0, "outbid-1"));
        assertEquals(500.0, store.pendingRefund(player), 0.0001);

        // Colliding transaction id with different amount is rejected.
        assertFalse(store.queueRefund(player, 750.0, "outbid-1"));
        assertEquals(500.0, store.pendingRefund(player), 0.0001);

        // Second distinct refund accumulates cleanly.
        assertTrue(store.queueRefund(player, 250.0, "outbid-2"));
        assertEquals(750.0, store.pendingRefund(player), 0.0001);

        // Freeze for review, then mark unpaid -> unlocks retry while preserving debt.
        assertTrue(store.markRefundPending(player));
        assertEquals("REFUND_PENDING", store.refundReview(player));
        assertTrue(store.resolveRefundReview(player, false));
        assertEquals("", store.refundReview(player));
        assertEquals(750.0, store.pendingRefund(player), 0.0001);

        // Freeze again, then mark paid -> clears debt and review marker.
        assertTrue(store.markRefundPending(player));
        assertTrue(store.resolveRefundReview(player, true));
        assertEquals("", store.refundReview(player));
        assertEquals(0.0, store.pendingRefund(player), 0.0001);
    }

    @Test
    void migratesLegacyRecoveryEntriesFromConfigYaml(@TempDir Path tempDir) {
        Logger logger = Logger.getLogger("LedgerStoreMigrationTest");
        UUID player = UUID.randomUUID();

        YamlConfiguration legacyConfig = new YamlConfiguration();
        legacyConfig.set("minimum-increment", 100.0);
        legacyConfig.set("recovery.refund." + player, 1200.0);
        legacyConfig.set("recovery.refund-review." + player, "REFUND_PENDING");

        LedgerStore store = new LedgerStore(tempDir.toFile(), logger);
        store.load(legacyConfig);

        assertEquals(1200.0, store.pendingRefund(player), 0.0001);
        assertEquals("REFUND_PENDING", store.refundReview(player));
        assertFalse(legacyConfig.contains("recovery"));
        assertEquals(100.0, legacyConfig.getDouble("minimum-increment"), 0.0001);

        // Confirm migrated ledger persists across reload.
        LedgerStore reloaded = new LedgerStore(tempDir.toFile(), logger);
        reloaded.load(new YamlConfiguration());
        assertEquals(1200.0, reloaded.pendingRefund(player), 0.0001);
        assertEquals("REFUND_PENDING", reloaded.refundReview(player));
    }

    @Test
    void corruptLedgerRefusesOverwriteAndBlocksMutations(@TempDir Path tempDir) throws IOException {
        PaperTestHarness.ensureServer();
        Path ledgerPath = tempDir.resolve("ledger.yml");
        String corruptYaml = "recovery:\n  refund: [broken\n\t:\n";
        Files.writeString(ledgerPath, corruptYaml, StandardCharsets.UTF_8);

        LedgerStore store = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerCorruptTest"));
        store.load(new YamlConfiguration());

        assertTrue(store.isCorrupt());
        UUID player = UUID.randomUUID();
        assertFalse(store.save());
        assertFalse(store.queueRefund(player, 100.0, "tx-1"));
        assertFalse(store.markRefundPending(player));
        assertFalse(store.clearRefundAfterSuccess(player, 100.0));
        assertFalse(store.resolveRefundReview(player, true));
        assertFalse(store.queueDelivery(player, PaperTestHarness.itemStack(Material.DIAMOND, 1), "del-1"));
        assertFalse(store.setClaimReview(player, "CLAIM_PENDING"));
        assertFalse(store.finalizeClaim(player, List.of(), null));
        assertFalse(store.resolveClaimReview(player, true));

        // Original corrupt file on disk must remain untouched.
        assertEquals(corruptYaml, Files.readString(ledgerPath, StandardCharsets.UTF_8));
    }

    @Test
    void oneTimeMigrationFlagPreventsReimportAfterPartialCleanupFailure(@TempDir Path tempDir) throws IOException {
        PaperTestHarness.ensureServer();
        UUID player = UUID.randomUUID();
        ItemStack legacyItem = PaperTestHarness.itemStack(Material.NETHERITE_INGOT, 2);

        // Force config.yml cleanup save to fail by placing a non-empty directory at config.yml.
        Path blockingConfigDir = tempDir.resolve("config.yml");
        Files.createDirectory(blockingConfigDir);
        Files.writeString(blockingConfigDir.resolve("lock.txt"), "keep", StandardCharsets.UTF_8);

        YamlConfiguration legacyConfig = new YamlConfiguration();
        legacyConfig.set("recovery.refund." + player, 1200.0);
        legacyConfig.set("pending-delivery." + player, List.of(legacyItem));

        LedgerStore store = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerBug10Test"));
        store.load(legacyConfig);

        assertFalse(store.isCorrupt());
        assertEquals(1200.0, store.pendingRefund(player), 0.0001);
        assertEquals(1, store.rawPendingDeliveryCount(player));

        // Verify migrated-legacy-config: true was persisted into ledger.yml.
        YamlConfiguration persistedLedger = YamlConfiguration.loadConfiguration(tempDir.resolve("ledger.yml").toFile());
        assertTrue(persistedLedger.getBoolean("migrated-legacy-config", false));

        // Settle both refund and item delivery.
        assertTrue(store.clearRefundAfterSuccess(player, 1200.0));
        LedgerStore.DeliveryReadResult read = store.readPendingDeliveries(player);
        assertTrue(store.finalizeClaim(player, List.of(), read.rawStored()));
        assertEquals(0.0, store.pendingRefund(player), 0.0001);
        assertEquals(0, store.rawPendingDeliveryCount(player));

        // Simulate restart where config.yml still contains the uncleaned legacy entries.
        YamlConfiguration uncleanedLegacyConfig = new YamlConfiguration();
        uncleanedLegacyConfig.set("recovery.refund." + player, 1200.0);
        uncleanedLegacyConfig.set("pending-delivery." + player, List.of(legacyItem));

        LedgerStore reloaded = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerBug10ReloadTest"));
        reloaded.load(uncleanedLegacyConfig);

        assertEquals(0.0, reloaded.pendingRefund(player), 0.0001, "Settled refund must NOT be re-imported");
        assertEquals(0, reloaded.rawPendingDeliveryCount(player), "Claimed delivery must NOT be re-imported");
    }

    @Test
    void prunesRefundAndDeliveryTransactionsFifoAtMaxRecords(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        LedgerStore store = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerPruneTest"));
        store.load(new YamlConfiguration());

        UUID player = UUID.randomUUID();
        int total = LedgerStore.MAX_TRANSACTION_RECORDS + 5;
        for (int i = 1; i <= total; i++) {
            assertTrue(store.queueRefund(player, 1.0, "ref-" + i));
        }
        assertEquals(total, store.pendingRefund(player), 0.0001);

        YamlConfiguration saved = YamlConfiguration.loadConfiguration(tempDir.resolve("ledger.yml").toFile());
        ConfigurationSection refundTx = saved.getConfigurationSection("recovery.refund-transactions");
        assertNotNull(refundTx);
        assertEquals(LedgerStore.MAX_TRANSACTION_RECORDS, refundTx.getKeys(false).size());
        assertFalse(refundTx.contains("ref-1"), "Oldest transaction should be pruned FIFO");
        assertFalse(refundTx.contains("ref-5"));
        assertTrue(refundTx.contains("ref-6"));
        assertTrue(refundTx.contains("ref-" + total));

        // Latest transaction remains idempotent across reload.
        LedgerStore reloaded = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerPruneReloadTest"));
        reloaded.load(new YamlConfiguration());
        assertTrue(reloaded.queueRefund(player, 1.0, "ref-" + total));
        assertEquals(total, reloaded.pendingRefund(player), 0.0001);

        // Also verify FIFO cap on delivery-transactions.
        ItemStack diamond = PaperTestHarness.itemStack(Material.DIAMOND, 1);
        for (int i = 1; i <= total; i++) {
            assertTrue(reloaded.queueDelivery(player, diamond, "del-" + i));
        }
        YamlConfiguration savedAfterDel = YamlConfiguration.loadConfiguration(tempDir.resolve("ledger.yml").toFile());
        ConfigurationSection delTx = savedAfterDel.getConfigurationSection("recovery.delivery-transactions");
        assertNotNull(delTx);
        assertEquals(LedgerStore.MAX_TRANSACTION_RECORDS, delTx.getKeys(false).size());
        assertFalse(delTx.contains("del-1"));
        assertTrue(delTx.contains("del-6"));
        assertTrue(delTx.contains("del-" + total));
    }

    @Test
    void rawPendingDeliveryCountAndHasClaimReviewDistinguishFrozenAndCorruptClaims(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        LedgerStore store = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerBug11Test"));
        store.load(new YamlConfiguration());

        UUID player = UUID.randomUUID();
        assertTrue(store.queueDelivery(player, PaperTestHarness.itemStack(Material.DIAMOND, 1), "d1"));
        assertTrue(store.queueDelivery(player, PaperTestHarness.itemStack(Material.EMERALD, 3), "d2"));

        assertFalse(store.hasClaimReview(player));
        assertEquals(2, store.pendingDeliveryCount(player));
        assertEquals(2, store.rawPendingDeliveryCount(player));

        assertTrue(store.setClaimReview(player, "CLAIM_PENDING"));
        assertTrue(store.hasClaimReview(player));
        assertEquals(0, store.pendingDeliveryCount(player));
        assertEquals(2, store.rawPendingDeliveryCount(player));

        // Corrupt per-player pending-delivery entry in ledger.yml.
        UUID corruptPlayer = UUID.randomUUID();
        YamlConfiguration raw = YamlConfiguration.loadConfiguration(tempDir.resolve("ledger.yml").toFile());
        raw.set("pending-delivery." + corruptPlayer, "not-an-itemstack");
        raw.set("recovery.claim-review." + corruptPlayer, "CLAIM_DATA_CORRUPT");
        assertTrue(YamlAtomicStorage.saveAtomically(raw, tempDir.resolve("ledger.yml").toFile(), null, "save"));

        LedgerStore reloaded = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerBug11ReloadTest"));
        reloaded.load(new YamlConfiguration());

        assertTrue(reloaded.hasClaimReview(corruptPlayer));
        assertEquals(0, reloaded.pendingDeliveryCount(corruptPlayer));
        assertEquals(-1, reloaded.rawPendingDeliveryCount(corruptPlayer));
        assertTrue(reloaded.readPendingDeliveries(corruptPlayer).corrupt());
    }

    @Test
    void claimDataCorruptBlocksUndeliveredResolutionButAllowsDelivered(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        UUID player = UUID.randomUUID();

        YamlConfiguration raw = new YamlConfiguration();
        raw.set("pending-delivery." + player, List.of("corrupt-entry"));
        raw.set("recovery.claim-review." + player, "CLAIM_DATA_CORRUPT");
        assertTrue(YamlAtomicStorage.saveAtomically(raw, tempDir.resolve("ledger.yml").toFile(), null, "seed"));

        LedgerStore store = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerBug19Test"));
        store.load(new YamlConfiguration());

        assertEquals("CLAIM_DATA_CORRUPT", store.claimReview(player));
        assertFalse(store.resolveClaimReview(player, false), "undelivered must be blocked for CLAIM_DATA_CORRUPT");
        assertEquals("CLAIM_DATA_CORRUPT", store.claimReview(player));

        assertTrue(store.resolveClaimReview(player, true), "delivered must clear corrupt record");
        assertEquals("", store.claimReview(player));
        assertEquals(0, store.rawPendingDeliveryCount(player));
    }

    @Test
    void deliveryLifecycleRoundTripsItemsThroughYamlPersistence(@TempDir Path tempDir) {
        PaperTestHarness.ensureServer();
        LedgerStore store = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerDeliveryRoundTripTest"));
        store.load(new YamlConfiguration());

        UUID player = UUID.randomUUID();
        ItemStack sword = PaperTestHarness.itemStack(Material.NETHERITE_SWORD, 1);
        ItemStack gold = PaperTestHarness.itemStack(Material.GOLD_INGOT, 16);

        assertTrue(store.queueDelivery(player, sword, "auc-1"));
        assertTrue(store.queueDelivery(player, sword, "auc-1")); // idempotent
        assertTrue(store.queueDelivery(player, gold, "auc-2"));

        LedgerStore reloaded = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerDeliveryReloadTest"));
        reloaded.load(new YamlConfiguration());

        LedgerStore.DeliveryReadResult result = reloaded.readPendingDeliveries(player);
        assertFalse(result.corrupt());
        assertEquals(2, result.items().size());
        assertEquals(Material.NETHERITE_SWORD, result.items().get(0).getType());
        assertEquals(Material.GOLD_INGOT, result.items().get(1).getType());
        assertEquals(16, result.items().get(1).getAmount());

        // Partial claim keeps remaining item.
        assertTrue(reloaded.finalizeClaim(player, List.of(result.items().get(1)), result.rawStored()));
        assertEquals(1, reloaded.rawPendingDeliveryCount(player));

        // Full claim clears queue.
        assertTrue(reloaded.finalizeClaim(player, List.of(), result.rawStored()));
        assertEquals(0, reloaded.rawPendingDeliveryCount(player));
    }

    @Test
    void failedSaveAfterPruningRestoresValidTransactionSections(@TempDir Path tempDir) throws IOException {
        PaperTestHarness.ensureServer();
        LedgerStore store = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerRestorePruneTest"));
        store.load(new YamlConfiguration());

        UUID player = UUID.randomUUID();
        // Fill ledger to exact MAX_TRANSACTION_RECORDS so the next insert triggers FIFO pruning.
        for (int i = 1; i <= LedgerStore.MAX_TRANSACTION_RECORDS; i++) {
            assertTrue(store.queueRefund(player, 1.0, "r-" + i));
        }
        assertEquals(LedgerStore.MAX_TRANSACTION_RECORDS, store.pendingRefund(player), 0.0001);

        // Block ledger.yml with a non-empty directory so the pruning save fails and triggers restoreTransactions().
        Path ledgerPath = tempDir.resolve("ledger.yml");
        Files.deleteIfExists(ledgerPath);
        Files.createDirectory(ledgerPath);
        Path lockFile = ledgerPath.resolve("lock.txt");
        Files.writeString(lockFile, "block", StandardCharsets.UTF_8);

        assertFalse(store.queueRefund(player, 1.0, "r-overflow"));
        assertEquals(LedgerStore.MAX_TRANSACTION_RECORDS, store.pendingRefund(player), 0.0001);

        // Unblock disk and confirm oldest restored transaction "r-1" is still valid & idempotent, AND saves cleanly!
        Files.deleteIfExists(lockFile);
        Files.deleteIfExists(ledgerPath);
        assertTrue(store.queueRefund(player, 1.0, "r-1"),
                "Restored pruned transaction must remain intact as a valid ConfigurationSection");
        assertEquals(LedgerStore.MAX_TRANSACTION_RECORDS, store.pendingRefund(player), 0.0001);
        assertTrue(store.save(), "Restored transaction section must serialize cleanly to YAML");

        // Confirm exact FIFO order was preserved: next successful insert must prune r-1 (oldest), NOT r-2!
        assertTrue(store.queueRefund(player, 1.0, "r-after-recovery"));
        YamlConfiguration afterRecovery = YamlConfiguration.loadConfiguration(ledgerPath.toFile());
        ConfigurationSection refundTx = afterRecovery.getConfigurationSection("recovery.refund-transactions");
        assertNotNull(refundTx);
        assertFalse(refundTx.contains("r-1"), "Oldest restored transaction r-1 must remain at front of FIFO queue");
        assertTrue(refundTx.contains("r-2"), "Second-oldest transaction r-2 must NOT be prematurely evicted");
        assertTrue(refundTx.contains("r-after-recovery"));
    }

    @Test
    void failedSaveAfterDeliveryPruningRestoresItemStackSectionsAndFifoOrder(@TempDir Path tempDir) throws IOException {
        PaperTestHarness.ensureServer();
        UUID player = UUID.randomUUID();
        ItemStack blade = PaperTestHarness.itemStack(Material.DIAMOND_SWORD, 1);

        // Pre-seed ledger.yml with exact MAX_TRANSACTION_RECORDS delivery transactions to test rollback quickly.
        YamlConfiguration seed = new YamlConfiguration();
        for (int i = 1; i <= LedgerStore.MAX_TRANSACTION_RECORDS; i++) {
            seed.set("recovery.delivery-transactions.d-" + i + ".player", player.toString());
            seed.set("recovery.delivery-transactions.d-" + i + ".item", blade.clone());
        }
        Path ledgerPath = tempDir.resolve("ledger.yml");
        assertTrue(YamlAtomicStorage.saveAtomically(seed, ledgerPath.toFile(), null, "seed"));

        LedgerStore store = new LedgerStore(tempDir.toFile(), Logger.getLogger("LedgerDeliveryPruneRollbackTest"));
        store.load(new YamlConfiguration());

        // Block ledger.yml with a non-empty directory so queueDelivery pruning fails and rolls back.
        Files.deleteIfExists(ledgerPath);
        Files.createDirectory(ledgerPath);
        Path lockFile = ledgerPath.resolve("lock.txt");
        Files.writeString(lockFile, "block", StandardCharsets.UTF_8);

        assertFalse(store.queueDelivery(player, blade, "d-overflow"));
        assertEquals(0, store.rawPendingDeliveryCount(player));

        // Unblock disk: d-1 must still be idempotent (with its ItemStack intact) and serialize cleanly.
        Files.deleteIfExists(lockFile);
        Files.deleteIfExists(ledgerPath);
        assertTrue(store.queueDelivery(player, blade, "d-1"),
                "Restored pruned delivery transaction must remain idempotent with intact ItemStack");
        assertEquals(0, store.rawPendingDeliveryCount(player));

        // Next successful delivery must prune d-1 (oldest) and keep d-2 (exact FIFO order preserved).
        assertTrue(store.queueDelivery(player, PaperTestHarness.itemStack(Material.EMERALD, 2), "d-after-recovery"));
        assertEquals(1, store.rawPendingDeliveryCount(player));

        YamlConfiguration saved = YamlConfiguration.loadConfiguration(ledgerPath.toFile());
        ConfigurationSection delTx = saved.getConfigurationSection("recovery.delivery-transactions");
        assertNotNull(delTx);
        assertEquals(LedgerStore.MAX_TRANSACTION_RECORDS, delTx.getKeys(false).size());
        assertFalse(delTx.contains("d-1"), "Oldest restored delivery transaction d-1 must prune first");
        assertTrue(delTx.contains("d-2"), "d-2 must remain intact after d-1 prunes");
        assertTrue(delTx.contains("d-after-recovery"));
    }
}

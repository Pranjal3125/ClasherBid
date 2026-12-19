package network.clasherbid.storage;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Dedicated, atomically persisted ledger (ledger.yml) for:
 * - pending item deliveries and idempotent delivery transaction records
 * - pending refund liabilities and idempotent refund transaction records
 * - conservative crash-recovery review markers for claims and refunds
 *
 * Automatically migrates legacy entries from config.yml once without data loss or re-import.
 */
public final class LedgerStore {
    public static final int MAX_TRANSACTION_RECORDS = 1000;

    private final File ledgerFile;
    private final File legacyConfigFile;
    private final Logger logger;
    private YamlConfiguration ledger = new YamlConfiguration();
    private boolean corrupt;

    public LedgerStore(File dataFolder, Logger logger) {
        this.ledgerFile = new File(dataFolder, "ledger.yml");
        this.legacyConfigFile = new File(dataFolder, "config.yml");
        this.logger = logger;
    }

    public boolean isCorrupt() {
        return corrupt;
    }

    public void load(FileConfiguration pluginConfig) {
        this.corrupt = false;
        YamlAtomicStorage.LoadResult loaded = YamlAtomicStorage.loadSafely(ledgerFile, logger);
        if (loaded.corrupt()) {
            this.corrupt = true;
            this.ledger = new YamlConfiguration();
            if (logger != null) {
                logger.severe("ledger.yml is corrupt; refusing to overwrite existing ledger or mutate entries.");
            }
            return;
        }
        this.ledger = loaded.yaml();
        migrateLegacyEntries(pluginConfig);
    }

    /**
     * One-time crash-safe migration of legacy recovery/pending-delivery entries from config.yml into ledger.yml.
     * Sets migrated-legacy-config: true before stripping config.yml so a failed cleanup never re-imports settled entries.
     */
    private void migrateLegacyEntries(FileConfiguration pluginConfig) {
        if (corrupt || pluginConfig == null) return;
        if (ledger.getBoolean("migrated-legacy-config", false)) return;

        boolean hasRecovery = pluginConfig.contains("recovery");
        boolean hasDelivery = pluginConfig.contains("pending-delivery");
        if (!hasRecovery && !hasDelivery) return;

        if (hasRecovery) {
            copySectionIfAbsent(pluginConfig.getConfigurationSection("recovery"), "recovery");
        }
        if (hasDelivery) {
            copySectionIfAbsent(pluginConfig.getConfigurationSection("pending-delivery"), "pending-delivery");
        }
        ledger.set("migrated-legacy-config", true);

        if (!save()) {
            if (logger != null) {
                logger.severe("Failed to migrate legacy recovery/delivery entries from config.yml into ledger.yml.");
            }
            return;
        }

        pluginConfig.set("recovery", null);
        pluginConfig.set("pending-delivery", null);
        if (pluginConfig instanceof YamlConfiguration yamlConfig) {
            YamlAtomicStorage.saveAtomically(
                    yamlConfig,
                    legacyConfigFile,
                    logger,
                    "Migrated ledger.yml successfully, but could not clean legacy keys from config.yml."
            );
        }
        if (logger != null) {
            logger.info("Migrated legacy recovery and pending-delivery records from config.yml into ledger.yml.");
        }
    }

    private void copySectionIfAbsent(ConfigurationSection source, String targetPrefix) {
        if (source == null) return;
        for (String key : source.getKeys(true)) {
            if (source.isConfigurationSection(key)) continue;
            String fullPath = targetPrefix + "." + key;
            if (!ledger.contains(fullPath)) {
                ledger.set(fullPath, source.get(key));
            }
        }
    }

    public boolean save() {
        if (corrupt) {
            if (logger != null) {
                logger.severe("Refusing to save ledger.yml while store is flagged corrupt.");
            }
            return false;
        }
        return YamlAtomicStorage.saveAtomically(
                ledger,
                ledgerFile,
                logger,
                "Could not safely persist ledger.yml. Related transaction remains frozen."
        );
    }

    private Map<String, Object> pruneOldestTransactions(String sectionPath) {
        ConfigurationSection section = ledger.getConfigurationSection(sectionPath);
        if (section == null) return Collections.emptyMap();
        Set<String> keys = section.getKeys(false);
        int excess = keys.size() - MAX_TRANSACTION_RECORDS;
        if (excess <= 0) return Collections.emptyMap();

        Map<String, Object> removed = new LinkedHashMap<>();
        int count = 0;
        for (String key : keys) {
            if (count >= excess) break;
            removed.put(key, snapshotValue(section.get(key)));
            section.set(key, null);
            count++;
        }
        return removed;
    }

    private static Object snapshotValue(Object value) {
        if (value instanceof ConfigurationSection child) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : child.getValues(false).entrySet()) {
                copy.put(entry.getKey(), snapshotValue(entry.getValue()));
            }
            return copy;
        }
        return value;
    }

    private void restoreTransactions(String sectionPath, Map<String, Object> removed) {
        if (removed.isEmpty()) return;
        Map<String, Object> ordered = new LinkedHashMap<>(removed);
        ConfigurationSection section = ledger.getConfigurationSection(sectionPath);
        if (section != null) {
            for (String key : section.getKeys(false)) {
                ordered.putIfAbsent(key, snapshotValue(section.get(key)));
            }
        }
        ledger.set(sectionPath, null);
        for (Map.Entry<String, Object> entry : ordered.entrySet()) {
            String path = sectionPath + "." + entry.getKey();
            if (entry.getValue() instanceof Map<?, ?> map) {
                ledger.createSection(path, map);
            } else {
                ledger.set(path, entry.getValue());
            }
        }
    }

    // -------------------------------------------------------------------------
    // Refund liabilities & review markers
    // -------------------------------------------------------------------------

    public double pendingRefund(UUID playerId) {
        if (playerId == null) return 0.0;
        return ledger.getDouble("recovery.refund." + playerId, 0.0);
    }

    public String refundReview(UUID playerId) {
        if (playerId == null) return "";
        return ledger.getString("recovery.refund-review." + playerId, "");
    }

    public boolean queueRefund(UUID playerId, double amount, String transactionId) {
        if (corrupt) return false;
        if (playerId == null || !Double.isFinite(amount) || amount <= 0.0 || transactionId == null || transactionId.isBlank()) {
            return false;
        }
        String txSection = "recovery.refund-transactions";
        String transactionPath = txSection + "." + transactionId;
        if (ledger.contains(transactionPath)) {
            String recordedPlayer = ledger.getString(transactionPath + ".player", "");
            double recordedAmount = ledger.getDouble(transactionPath + ".amount", Double.NaN);
            if (playerId.toString().equals(recordedPlayer)
                    && Double.isFinite(recordedAmount)
                    && Math.abs(recordedAmount - amount) < 0.000001) {
                return true;
            }
            if (logger != null) {
                logger.severe("Refund transaction key collision or corrupt ledger entry: " + transactionId);
            }
            return false;
        }
        String refundPath = "recovery.refund." + playerId;
        double previous = ledger.getDouble(refundPath, 0.0);
        if (!Double.isFinite(previous) || previous < 0.0 || !Double.isFinite(previous + amount)) {
            if (logger != null) {
                logger.severe("Invalid refund balance or overflow for " + playerId);
            }
            return false;
        }
        ledger.set(transactionPath + ".player", playerId.toString());
        ledger.set(transactionPath + ".amount", amount);
        ledger.set(refundPath, previous + amount);
        Map<String, Object> pruned = pruneOldestTransactions(txSection);
        if (save()) return true;
        ledger.set(transactionPath, null);
        ledger.set(refundPath, previous > 0.0 ? previous : null);
        restoreTransactions(txSection, pruned);
        return false;
    }

    public boolean markRefundPending(UUID playerId) {
        if (corrupt || playerId == null) return false;
        String reviewPath = "recovery.refund-review." + playerId;
        String previous = ledger.getString(reviewPath, "");
        ledger.set(reviewPath, "REFUND_PENDING");
        if (save()) return true;
        ledger.set(reviewPath, previous.isEmpty() ? null : previous);
        return false;
    }

    public boolean clearRefundAfterSuccess(UUID playerId, double previousAmount) {
        if (corrupt || playerId == null) return false;
        ledger.set("recovery.refund." + playerId, null);
        ledger.set("recovery.refund-review." + playerId, null);
        if (save()) return true;
        ledger.set("recovery.refund." + playerId, previousAmount);
        ledger.set("recovery.refund-review." + playerId, "REFUND_PENDING");
        return false;
    }

    public boolean resolveRefundReview(UUID playerId, boolean paid) {
        if (corrupt || playerId == null) return false;
        String reviewPath = "recovery.refund-review." + playerId;
        String refundPath = "recovery.refund." + playerId;
        String previousReview = ledger.getString(reviewPath, "");
        double previousAmount = ledger.getDouble(refundPath, 0.0);
        if (previousReview.isEmpty()) return false;
        if (paid) ledger.set(refundPath, null);
        ledger.set(reviewPath, null);
        if (save()) return true;
        ledger.set(reviewPath, previousReview);
        if (previousAmount > 0.0) ledger.set(refundPath, previousAmount);
        return false;
    }

    // -------------------------------------------------------------------------
    // Pending item deliveries & claim review markers
    // -------------------------------------------------------------------------

    public String claimReview(UUID playerId) {
        if (playerId == null) return "";
        return ledger.getString("recovery.claim-review." + playerId, "");
    }

    public boolean hasClaimReview(UUID playerId) {
        return !claimReview(playerId).isEmpty();
    }

    public boolean setClaimReview(UUID playerId, String marker) {
        if (corrupt || playerId == null) return false;
        String reviewPath = "recovery.claim-review." + playerId;
        String previous = ledger.getString(reviewPath, "");
        ledger.set(reviewPath, marker);
        if (save()) return true;
        ledger.set(reviewPath, previous.isEmpty() ? null : previous);
        return false;
    }

    public boolean queueDelivery(UUID playerId, ItemStack stack, String transactionId) {
        if (corrupt) return false;
        if (playerId == null || stack == null || stack.getType().isAir() || stack.getAmount() <= 0
                || transactionId == null || transactionId.isBlank()) {
            return false;
        }
        String txSection = "recovery.delivery-transactions";
        String tx = txSection + "." + transactionId;
        if (ledger.contains(tx)) {
            String recordedPlayer = ledger.getString(tx + ".player", "");
            ItemStack recordedItem = ledger.getItemStack(tx + ".item");
            if (playerId.toString().equals(recordedPlayer) && recordedItem != null
                    && recordedItem.isSimilar(stack) && recordedItem.getAmount() == stack.getAmount()) {
                return true;
            }
            if (logger != null) {
                logger.severe("Delivery transaction key collision or corrupt ledger entry: " + transactionId);
            }
            return false;
        }
        String path = "pending-delivery." + playerId;
        Object previousValue = ledger.get(path);
        List<?> raw = ledger.getList(path);
        List<ItemStack> pending = new ArrayList<>();
        if (raw != null) {
            for (Object value : raw) {
                if (value instanceof ItemStack old && !old.getType().isAir() && old.getAmount() > 0) {
                    pending.add(old.clone());
                } else {
                    if (logger != null) {
                        logger.severe("Refusing to append delivery: existing pending-delivery data is corrupt for " + playerId);
                    }
                    return false;
                }
            }
        } else if (previousValue instanceof ItemStack legacy && !legacy.getType().isAir() && legacy.getAmount() > 0) {
            pending.add(legacy.clone());
        } else if (previousValue != null) {
            if (logger != null) {
                logger.severe("Refusing to overwrite unsupported pending-delivery data for " + playerId);
            }
            return false;
        }
        pending.add(stack.clone());
        ledger.set(path, pending);
        ledger.set(tx + ".player", playerId.toString());
        ledger.set(tx + ".item", stack.clone());
        Map<String, Object> pruned = pruneOldestTransactions(txSection);
        if (save()) return true;
        ledger.set(path, previousValue);
        ledger.set(tx, null);
        restoreTransactions(txSection, pruned);
        return false;
    }

    public record DeliveryReadResult(List<ItemStack> items, Object rawStored, boolean corrupt) {}

    public DeliveryReadResult readPendingDeliveries(UUID playerId) {
        if (playerId == null) {
            return new DeliveryReadResult(List.of(), null, false);
        }
        String path = "pending-delivery." + playerId;
        Object stored = ledger.get(path);
        List<?> raw = ledger.getList(path);
        List<ItemStack> pending = new ArrayList<>();
        boolean entryCorrupt = false;
        if (raw != null) {
            for (Object value : raw) {
                if (value instanceof ItemStack stack && !stack.getType().isAir() && stack.getAmount() > 0) {
                    pending.add(stack.clone());
                } else {
                    entryCorrupt = true;
                }
            }
        } else if (stored instanceof ItemStack legacy && !legacy.getType().isAir() && legacy.getAmount() > 0) {
            pending.add(legacy.clone());
        } else if (stored != null) {
            entryCorrupt = true;
        }
        if (entryCorrupt || (stored != null && pending.isEmpty() && (raw == null || !raw.isEmpty()))) {
            return new DeliveryReadResult(List.of(), stored, true);
        }
        return new DeliveryReadResult(pending, stored, false);
    }

    public int pendingDeliveryCount(UUID playerId) {
        if (playerId == null || !claimReview(playerId).isEmpty()) return 0;
        DeliveryReadResult result = readPendingDeliveries(playerId);
        return result.corrupt() ? 0 : result.items().size();
    }

    public int rawPendingDeliveryCount(UUID playerId) {
        if (playerId == null) return 0;
        DeliveryReadResult result = readPendingDeliveries(playerId);
        return result.corrupt() ? -1 : result.items().size();
    }

    public boolean finalizeClaim(UUID playerId, List<ItemStack> remaining, Object previousStored) {
        if (corrupt || playerId == null) return false;
        String path = "pending-delivery." + playerId;
        String reviewPath = "recovery.claim-review." + playerId;
        ledger.set(path, remaining.isEmpty() ? null : remaining);
        ledger.set(reviewPath, null);
        if (save()) return true;
        ledger.set(path, previousStored);
        ledger.set(reviewPath, "CLAIM_PENDING");
        return false;
    }

    public boolean resolveClaimReview(UUID playerId, boolean delivered) {
        if (corrupt || playerId == null) return false;
        String reviewPath = "recovery.claim-review." + playerId;
        String deliveryPath = "pending-delivery." + playerId;
        String previousReview = ledger.getString(reviewPath, "");
        Object previousDelivery = ledger.get(deliveryPath);
        if (previousReview.isEmpty()) return false;
        if (!delivered && "CLAIM_DATA_CORRUPT".equals(previousReview)) {
            return false;
        }
        if (delivered) ledger.set(deliveryPath, null);
        ledger.set(reviewPath, null);
        if (save()) return true;
        ledger.set(reviewPath, previousReview);
        if (delivered) ledger.set(deliveryPath, previousDelivery);
        return false;
    }

    // -------------------------------------------------------------------------
    // Admin diagnostics helpers
    // -------------------------------------------------------------------------

    public Set<UUID> pendingRefundPlayers() {
        return uuidsInSection("recovery.refund");
    }

    public Set<UUID> refundReviewPlayers() {
        return uuidsInSection("recovery.refund-review");
    }

    public Set<UUID> claimReviewPlayers() {
        return uuidsInSection("recovery.claim-review");
    }

    public Set<UUID> pendingDeliveryPlayers() {
        return uuidsInSection("pending-delivery");
    }

    private Set<UUID> uuidsInSection(String sectionPath) {
        ConfigurationSection section = ledger.getConfigurationSection(sectionPath);
        if (section == null) return Collections.emptySet();
        Set<UUID> result = new LinkedHashSet<>();
        for (String key : section.getKeys(false)) {
            try {
                result.add(UUID.fromString(key));
            } catch (IllegalArgumentException ignored) {
                // Skip non-UUID keys.
            }
        }
        return Collections.unmodifiableSet(result);
    }
}

package network.clasherbid.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class HistoryStoreTest {

    @Test
    void recordsIdempotentlyCapsAtMaxEntriesAndPersists(@TempDir Path tempDir) {
        Logger logger = Logger.getLogger("HistoryStoreTest");
        HistoryStore store = new HistoryStore(tempDir.toFile(), logger);
        store.load();
        assertFalse(store.isCorrupt());

        assertTrue(store.record("Netherite Sword", "Alex", "$1,000", "tx-1"));
        assertTrue(store.record("Netherite Sword", "Alex", "$1,000", "tx-1"));
        assertEquals(1, store.entries().size());

        for (int i = 2; i <= 30; i++) {
            assertTrue(store.record("Item " + i, "Player" + i, "$" + (i * 100), "tx-" + i));
        }
        assertEquals(HistoryStore.MAX_ENTRIES, store.entries().size());
        assertTrue(store.entries().get(0).startsWith("Item 30 | Player30 | $3000"));

        HistoryStore reloaded = new HistoryStore(tempDir.toFile(), logger);
        reloaded.load();
        assertFalse(reloaded.isCorrupt());
        assertEquals(HistoryStore.MAX_ENTRIES, reloaded.entries().size());
        // Duplicate transaction id stays idempotent across restarts.
        assertTrue(reloaded.record("Item 30", "Player30", "$3000", "tx-30"));
        assertEquals(HistoryStore.MAX_ENTRIES, reloaded.entries().size());
    }

    @Test
    void corruptHistoryFileSetsCorruptFlagAndRefusesOverwrite(@TempDir Path tempDir) throws IOException {
        Path historyPath = tempDir.resolve("auction-history.yml");
        String corruptYaml = "entries:\n  - [unclosed\n\tbad: :\n";
        Files.writeString(historyPath, corruptYaml, StandardCharsets.UTF_8);

        HistoryStore store = new HistoryStore(tempDir.toFile(), Logger.getLogger("HistoryCorruptTest"));
        store.load();

        assertTrue(store.isCorrupt());
        assertTrue(store.entries().isEmpty());
        assertFalse(store.record("Diamond", "Steve", "$500", "tx-corrupt"));
        assertEquals(corruptYaml, Files.readString(historyPath, StandardCharsets.UTF_8));
    }

    @Test
    void rejectsNullOrBlankTransactionIds(@TempDir Path tempDir) {
        HistoryStore store = new HistoryStore(tempDir.toFile(), Logger.getLogger("HistoryValidationTest"));
        store.load();

        assertFalse(store.record("Diamond", "Steve", "$500", null));
        assertFalse(store.record("Diamond", "Steve", "$500", "   "));
        assertTrue(store.entries().isEmpty());
    }

    @Test
    void prunesTransactionIdsFifoAtMaxAndRollsBackOnSaveFailure(@TempDir Path tempDir) throws IOException {
        Logger logger = Logger.getLogger("HistoryPruneTest");
        HistoryStore store = new HistoryStore(tempDir.toFile(), logger);
        store.load();

        int total = HistoryStore.MAX_TRANSACTION_RECORDS + 3;
        for (int i = 1; i <= total; i++) {
            assertTrue(store.record("Item " + i, "Winner", "$100", "htx-" + i));
        }

        org.bukkit.configuration.file.YamlConfiguration saved =
                org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(tempDir.resolve("auction-history.yml").toFile());
        var txList = saved.getStringList("transactions");
        assertEquals(HistoryStore.MAX_TRANSACTION_RECORDS, txList.size());
        assertFalse(txList.contains("htx-1"), "Oldest history transaction ID should prune FIFO");
        assertFalse(txList.contains("htx-3"));
        assertTrue(txList.contains("htx-4"));
        assertTrue(txList.contains("htx-" + total));

        // Block history file so next record fails and rolls back both entries and pruned tx IDs.
        Path histPath = tempDir.resolve("auction-history.yml");
        Files.deleteIfExists(histPath);
        Files.createDirectory(histPath);
        Path lockFile = histPath.resolve("lock.txt");
        Files.writeString(lockFile, "lock", StandardCharsets.UTF_8);

        assertFalse(store.record("FailItem", "Nobody", "$1", "htx-fail"));
        // Verify htx-4 was rolled back (still considered recorded -> idempotent true without writing)
        assertTrue(store.record("Item 4", "Winner", "$100", "htx-4"));
        assertFalse(store.entries().get(0).startsWith("FailItem"));

        Files.deleteIfExists(lockFile);
        Files.deleteIfExists(histPath);
    }
}

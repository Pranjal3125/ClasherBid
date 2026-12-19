package network.clasherbid.storage;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

final class YamlAtomicStorageTest {
    private static final Logger LOGGER = Logger.getLogger("YamlAtomicStorageTest");

    @Test
    void loadSafelyReportsMissingValidAndCorruptFiles(@TempDir Path tempDir) throws IOException {
        File missing = tempDir.resolve("missing.yml").toFile();
        YamlAtomicStorage.LoadResult missingRes = YamlAtomicStorage.loadSafely(missing, LOGGER);
        assertFalse(missingRes.exists());
        assertFalse(missingRes.corrupt());
        assertTrue(missingRes.yaml().getKeys(false).isEmpty());

        Path validPath = tempDir.resolve("valid.yml");
        Files.writeString(validPath, "minimum-increment: 250.0\npayout-player: Alex\n", StandardCharsets.UTF_8);
        YamlAtomicStorage.LoadResult validRes = YamlAtomicStorage.loadSafely(validPath.toFile(), LOGGER);
        assertTrue(validRes.exists());
        assertFalse(validRes.corrupt());
        assertEquals(250.0, validRes.yaml().getDouble("minimum-increment"), 0.0001);
        assertEquals("Alex", validRes.yaml().getString("payout-player"));

        Path corruptPath = tempDir.resolve("corrupt.yml");
        String badYaml = "recovery:\n  refund: [unclosed\n\tbad: :\n";
        Files.writeString(corruptPath, badYaml, StandardCharsets.UTF_8);
        YamlAtomicStorage.LoadResult corruptRes = YamlAtomicStorage.loadSafely(corruptPath.toFile(), LOGGER);
        assertTrue(corruptRes.exists());
        assertTrue(corruptRes.corrupt());
        assertTrue(corruptRes.yaml().getKeys(false).isEmpty());
        // Original corrupt file remains untouched on disk.
        assertEquals(badYaml, Files.readString(corruptPath, StandardCharsets.UTF_8));
    }

    @Test
    void saveAtomicallyCreatesDirectoriesReplacesTargetAndLeavesNoTmp(@TempDir Path tempDir) {
        File nestedTarget = tempDir.resolve("nested/state.yml").toFile();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("active", true);
        yaml.set("amount", 1500.0);

        assertTrue(YamlAtomicStorage.saveAtomically(yaml, nestedTarget, LOGGER, "save failed"));
        assertTrue(nestedTarget.exists());
        assertFalse(new File(nestedTarget.getParentFile(), "state.yml.tmp").exists());

        YamlAtomicStorage.LoadResult loaded = YamlAtomicStorage.loadSafely(nestedTarget, LOGGER);
        assertTrue(loaded.exists());
        assertFalse(loaded.corrupt());
        assertTrue(loaded.yaml().getBoolean("active"));
        assertEquals(1500.0, loaded.yaml().getDouble("amount"), 0.0001);
    }

    @Test
    void saveAtomicallyCleansUpTmpFileWhenMoveFails(@TempDir Path tempDir) throws IOException {
        Path blockingDir = tempDir.resolve("blocked.yml");
        Files.createDirectory(blockingDir);
        // Non-empty directory causes Files.move(..., REPLACE_EXISTING) to fail with DirectoryNotEmptyException.
        Files.writeString(blockingDir.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);

        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("key", "value");

        boolean saved = YamlAtomicStorage.saveAtomically(yaml, blockingDir.toFile(), LOGGER, "expected failure");
        assertFalse(saved);
        assertFalse(Files.exists(tempDir.resolve("blocked.yml.tmp")), ".tmp file must be cleaned up on failure");
        assertTrue(Files.isDirectory(blockingDir));
    }
}

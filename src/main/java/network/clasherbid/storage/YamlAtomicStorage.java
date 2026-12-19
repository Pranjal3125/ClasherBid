package network.clasherbid.storage;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Atomic YAML reader/writer that detects corrupt YAML files without silent data loss
 * and writes to a sibling temporary file before replacing the target file.
 */
public final class YamlAtomicStorage {
    public record LoadResult(YamlConfiguration yaml, boolean exists, boolean corrupt) {}

    private YamlAtomicStorage() {}

    public static LoadResult loadSafely(File target, Logger logger) {
        if (target == null || !target.exists()) {
            return new LoadResult(new YamlConfiguration(), false, false);
        }
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(target);
            return new LoadResult(yaml, true, false);
        } catch (IOException | InvalidConfigurationException | RuntimeException ex) {
            if (logger != null) {
                logger.log(Level.SEVERE, "Failed to parse YAML file safely: " + target.getAbsolutePath(), ex);
            }
            return new LoadResult(new YamlConfiguration(), true, true);
        }
    }

    public static boolean saveAtomically(YamlConfiguration yaml, File target, Logger logger, String failureMessage) {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            if (logger != null) {
                logger.severe("Could not create data directory: " + parent.getAbsolutePath());
            }
            return false;
        }
        File temp = new File(parent, target.getName() + ".tmp");
        try {
            yaml.save(temp);
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailure) {
                try {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException fallbackFailure) {
                    fallbackFailure.addSuppressed(atomicFailure);
                    throw fallbackFailure;
                }
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            if (logger != null) {
                logger.log(Level.SEVERE, failureMessage, ex);
            }
            return false;
        } finally {
            try {
                Files.deleteIfExists(temp.toPath());
            } catch (IOException cleanupEx) {
                if (logger != null) {
                    logger.log(Level.WARNING, "Could not remove temporary file: " + temp.getAbsolutePath(), cleanupEx);
                }
            }
        }
    }
}

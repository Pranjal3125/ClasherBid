package network.clasherbid.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class PluginConfigTest {

    @Test
    void clampsAndValidatesConfiguredValues() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("minimum-increment", -50.0);
        yaml.set("bid-cooldown-seconds", 99999);
        yaml.set("allow-self-outbid", true);
        yaml.set("custom-bid-timeout-seconds", 2);
        yaml.set("quick-bid-increments", List.of(250.0, -10.0, 1000.0, 5000.0, 10000.0));
        yaml.set("anti-sniping.enabled", true);
        yaml.set("anti-sniping.trigger-seconds", -5);
        yaml.set("anti-sniping.extend-seconds", 5000);
        yaml.set("countdown-alerts.enabled", true);
        yaml.set("countdown-alerts.seconds", List.of(30, 5, 60, -1));
        yaml.set("payout-player", "  ServerBank  ");

        PluginConfig config = new PluginConfig(yaml);
        assertEquals(100.0, config.minimumIncrement(), 0.0001);
        assertEquals(3600L, config.bidCooldownSeconds());
        assertTrue(config.allowSelfOutbid());
        assertEquals(5L, config.customBidTimeoutSeconds());
        assertEquals(List.of(250.0, 1000.0, 5000.0), config.quickBidIncrements());
        assertEquals(0L, config.antiSnipingTriggerSeconds());
        assertEquals(3600L, config.antiSnipingExtendSeconds());
        assertEquals(List.of(5L, 30L, 60L), List.copyOf(config.countdownAlertSeconds()));
        assertEquals("ServerBank", config.payoutPlayer());
    }

    @Test
    void defaultsAreSafeWhenConfigIsEmpty() {
        PluginConfig config = new PluginConfig(new YamlConfiguration());
        assertEquals(100.0, config.minimumIncrement(), 0.0001);
        assertEquals(1_000_000_000_000.0, config.maxBidAmount(), 0.0001);
        assertEquals(0.01, config.minimumBidPrecision(), 0.00001);
        assertEquals(2L, config.bidCooldownSeconds());
        assertFalse(config.allowSelfOutbid());
        assertEquals(30L, config.customBidTimeoutSeconds());
        assertEquals(List.of(500.0, 1000.0, 5000.0), config.quickBidIncrements());
        assertTrue(config.antiSnipingEnabled());
        assertEquals(15L, config.antiSnipingTriggerSeconds());
        assertEquals(30L, config.antiSnipingExtendSeconds());
        assertEquals(20, config.antiSnipingMaxExtensions());
        assertTrue(config.countdownAlertsEnabled());
        assertEquals(List.of(5L, 10L, 30L, 60L), List.copyOf(config.countdownAlertSeconds()));
        assertEquals(5, config.payoutRetryMaxAttempts());
        assertEquals(60L, config.payoutRetryDelaySeconds());
        assertTrue(config.soundsEnabled());
        assertEquals("", config.payoutPlayer());
    }

    @Test
    void clampsNewBoundedOptionalSettingsAndHandlesNonFiniteInputs() {
        YamlConfiguration low = new YamlConfiguration();
        low.set("max-bid-amount", 0.25);
        low.set("minimum-bid-precision", -0.5);
        low.set("anti-sniping.max-extensions", -3);
        low.set("payout-retry.max-attempts", 0);
        low.set("payout-retry.delay-seconds", 1);

        PluginConfig lowCfg = new PluginConfig(low);
        assertEquals(1.0, lowCfg.maxBidAmount(), 0.0001);
        assertEquals(0.0, lowCfg.minimumBidPrecision(), 0.00001);
        assertEquals(0, lowCfg.antiSnipingMaxExtensions());
        assertEquals(1, lowCfg.payoutRetryMaxAttempts());
        assertEquals(5L, lowCfg.payoutRetryDelaySeconds());

        YamlConfiguration high = new YamlConfiguration();
        high.set("max-bid-amount", 9e18);
        high.set("minimum-bid-precision", 25.0);
        high.set("anti-sniping.max-extensions", 5000);
        high.set("payout-retry.max-attempts", 999);
        high.set("payout-retry.delay-seconds", 99999);

        PluginConfig highCfg = new PluginConfig(high);
        assertEquals(10_000_000_000_000.0, highCfg.maxBidAmount(), 0.0001);
        assertEquals(1.0, highCfg.minimumBidPrecision(), 0.00001);
        assertEquals(1000, highCfg.antiSnipingMaxExtensions());
        assertEquals(100, highCfg.payoutRetryMaxAttempts());
        assertEquals(3600L, highCfg.payoutRetryDelaySeconds());

        YamlConfiguration nonFinite = new YamlConfiguration();
        nonFinite.set("max-bid-amount", Double.NaN);
        nonFinite.set("minimum-bid-precision", Double.POSITIVE_INFINITY);

        PluginConfig fallbackCfg = new PluginConfig(nonFinite);
        assertEquals(1_000_000_000_000.0, fallbackCfg.maxBidAmount(), 0.0001);
        assertEquals(0.01, fallbackCfg.minimumBidPrecision(), 0.00001);
    }

    @Test
    void remainsBackwardCompatibleWithLegacyConfigOmittingNewKeys() throws Exception {
        YamlConfiguration legacy = new YamlConfiguration();
        legacy.loadFromString("""
                minimum-increment: 250.0
                bid-cooldown-seconds: 5
                allow-self-outbid: true
                custom-bid-timeout-seconds: 45
                quick-bid-increments:
                  - 100
                  - 500
                  - 2000
                anti-sniping:
                  enabled: true
                  trigger-seconds: 10
                  extend-seconds: 20
                  broadcast: false
                countdown-alerts:
                  enabled: true
                  seconds:
                    - 30
                    - 10
                sounds:
                  enabled: false
                payout-player: "Treasury"
                """);

        PluginConfig config = new PluginConfig(legacy);
        assertEquals(250.0, config.minimumIncrement(), 0.0001);
        assertEquals(5L, config.bidCooldownSeconds());
        assertTrue(config.allowSelfOutbid());
        assertEquals(45L, config.customBidTimeoutSeconds());
        assertEquals(List.of(100.0, 500.0, 2000.0), config.quickBidIncrements());
        assertFalse(config.antiSnipingBroadcast());
        assertEquals(List.of(10L, 30L), List.copyOf(config.countdownAlertSeconds()));
        assertFalse(config.soundsEnabled());
        assertEquals("Treasury", config.payoutPlayer());

        // New optional keys default safely when omitted.
        assertEquals(1_000_000_000_000.0, config.maxBidAmount(), 0.0001);
        assertEquals(0.01, config.minimumBidPrecision(), 0.00001);
        assertEquals(20, config.antiSnipingMaxExtensions());
        assertEquals(5, config.payoutRetryMaxAttempts());
        assertEquals(60L, config.payoutRetryDelaySeconds());
    }

    @Test
    void bundledConfigYmlLoadsWithExpectedProductionDefaults() throws Exception {
        YamlConfiguration bundled = new YamlConfiguration();
        try (InputStream in = PluginConfig.class.getResourceAsStream("/config.yml")) {
            assertNotNull(in, "Bundled config.yml should exist on classpath");
            bundled.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }

        PluginConfig config = new PluginConfig(bundled);
        assertEquals(100.0, config.minimumIncrement(), 0.0001);
        assertEquals(1_000_000_000_000.0, config.maxBidAmount(), 0.0001);
        assertEquals(0.01, config.minimumBidPrecision(), 0.00001);
        assertEquals(20, config.antiSnipingMaxExtensions());
        assertEquals(5, config.payoutRetryMaxAttempts());
        assertEquals(60L, config.payoutRetryDelaySeconds());
    }
}

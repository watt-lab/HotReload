package lab.watt.hotreload.core;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HotReloadConfigDisabledPluginsTest {

    @Test
    void defaultsToEmptySet() {
        assertTrue(HotReloadConfig.load().disabledPlugins().isEmpty());
    }

    @Test
    void parsesCommaAndSemicolonNormalizesAndIgnoresBlankItems() {
        System.setProperty("hotreload.disabled-plugins", " Spring , ; MYBATIS-PLUS ;; , Ecosystem ");
        try {
            assertEquals(Set.of("spring", "mybatis-plus", "ecosystem"),
                    HotReloadConfig.load().disabledPlugins());
        } finally {
            System.clearProperty("hotreload.disabled-plugins");
        }
    }

    @Test
    void ignoresBlankAndIllegalItems() {
        System.setProperty("hotreload.disabled-plugins", "  ; , spring boot ; spring ");
        try {
            assertEquals(Set.of("spring"), HotReloadConfig.load().disabledPlugins());
        } finally {
            System.clearProperty("hotreload.disabled-plugins");
        }
    }

    @Test
    void blankValueYieldsEmptySet() {
        System.setProperty("hotreload.disabled-plugins", "  ");
        try {
            assertTrue(HotReloadConfig.load().disabledPlugins().isEmpty());
        } finally {
            System.clearProperty("hotreload.disabled-plugins");
        }
    }
}

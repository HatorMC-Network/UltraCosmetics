package be.isach.ultracosmetics.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every bundled messages file must be valid YAML. Values containing ": " or ending in ":" need quotes.
 */
class MessagesYamlTest {
    private static final Path MESSAGES = Path.of("src", "main", "resources", "messages");

    static List<Path> messageFiles() throws IOException {
        try (Stream<Path> files = Files.list(MESSAGES)) {
            return files.filter(file -> file.toString().endsWith(".yml")).sorted().toList();
        }
    }

    @ParameterizedTest
    @MethodSource("messageFiles")
    void parses(Path file) throws IOException, InvalidConfigurationException {
        YamlConfiguration config = new YamlConfiguration();
        config.loadFromString(Files.readString(file, StandardCharsets.UTF_8));
        assertFalse(config.getKeys(false).isEmpty());
        assertTrue(config.isString("Cosmetic-Deferred-In-Vanish"));
    }
}

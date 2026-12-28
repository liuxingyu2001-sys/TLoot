package com.tloot.storage;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class YamlStorageTest {
    @TempDir Path directory;

    @Test
    void unreadableOrMalformedSnapshotCannotBecomeEmptySave() throws Exception {
        Path file = directory.resolve("data.yml");
        assertTrue(YamlStorage.readSnapshot(file).getKeys(false).isEmpty());
        for (String bad : new String[] {"treasures: [", "treasures: 123", "treasure: {}"}) {
            Files.writeString(file, bad);
            assertThrows(IllegalStateException.class, () -> YamlStorage.readSnapshot(file));
            assertEquals(bad, Files.readString(file));
        }
        assertThrows(IllegalStateException.class, () -> YamlStorage.readSnapshot(directory));
    }

    @Test
    void partialWriteNeverTruncatesLastGoodSnapshot() throws Exception {
        Path file = directory.resolve("data.yml");
        YamlConfiguration snapshot = new YamlConfiguration();
        snapshot.set("treasures.ABC.id", "ABC");
        YamlStorage.replaceSnapshot(file, snapshot);
        YamlConfiguration broken = new YamlConfiguration() {
            @Override public void save(java.io.File target) throws IOException {
                Files.writeString(target.toPath(), "treasures: [");
                throw new IOException("simulated write failure");
            }
        };
        assertThrows(IOException.class, () -> YamlStorage.replaceSnapshot(file, broken));
        assertEquals("ABC", YamlStorage.readSnapshot(file).getString("treasures.ABC.id"));
        try (var paths = Files.list(directory)) {
            assertEquals(1L, paths.count());
        }
        YamlStorage.replaceSnapshot(file, new YamlConfiguration());
        assertTrue(YamlStorage.readSnapshot(file).getKeys(false).isEmpty());
    }
}

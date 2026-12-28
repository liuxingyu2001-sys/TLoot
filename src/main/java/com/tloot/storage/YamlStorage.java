package com.tloot.storage;

import com.tloot.TLoot;
import com.tloot.data.Treasure;
import com.tloot.util.TreasureBlocks;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * YAML 文件存储。
 *
 * 优化点：原实现对每次 {@link #save} / {@link #delete} 都同步重写整份文件，
 * 玩家参与寻宝时会触发一次全量序列化 + 磁盘写入（O(n²)，主线程阻塞）。
 * 现在改为「标记脏数据 + 定时批量落盘」，并在异步线程写文件。
 */
public class YamlStorage implements StorageBackend {

    /** 脏数据落盘间隔（tick），5 秒 */
    private static final long FLUSH_INTERVAL_TICKS = 100L;

    private final TLoot plugin;
    private final File dataFile;
    private final Path receipts;
    private Supplier<Collection<Treasure>> treasuresSupplier;

    private final ReentrantLock writeLock = new ReentrantLock();
    private volatile boolean dirty = false;
    private volatile boolean flushing = false;
    /** 写入序号：异步写入完成时若已有更新的快照在写，则不再清除 flushing 标记 */
    private final AtomicLong writeSequence = new AtomicLong();
    /** 插件关闭后禁止任何异步写入，避免旧快照覆盖 close() 写出的最终数据 */
    private volatile boolean closed = false;
    private BukkitTask flushTask;

    public YamlStorage(TLoot plugin) {
        this.plugin = plugin;
        this.dataFile = new File(plugin.getDataFolder(), "data.yml");
        this.receipts = plugin.getDataFolder().toPath().resolve("claims");
    }

    public void setTreasuresSupplier(Supplier<Collection<Treasure>> supplier) {
        this.treasuresSupplier = supplier;
    }

    @Override
    public void init() {
        if (flushTask != null) {
            return;
        }
        flushTask = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            if (dirty) {
                flush();
            }
        }, FLUSH_INTERVAL_TICKS, FLUSH_INTERVAL_TICKS);
    }

    // loadConfiguration 会吞掉读取和解析错误并返回空配置，随后关服会把原文件覆盖为空。
    static YamlConfiguration readSnapshot(Path file) {
        YamlConfiguration config = new YamlConfiguration();
        if (Files.notExists(file)) return config;
        try {
            config.load(file.toFile());
        } catch (IOException | InvalidConfigurationException e) {
            throw new IllegalStateException("无法加载 " + file + "，请检查文件格式和访问权限", e);
        }
        if (!config.getKeys(false).isEmpty() && !config.isConfigurationSection("treasures")) {
            throw new IllegalStateException(file + " 缺少有效的 treasures 节点");
        }
        return config;
    }

    private Path changes() {
        return dataFile.toPath().resolveSibling(dataFile.getName() + ".changes");
    }

    // A durable per-treasure delta bridges the interval between aggregate snapshots.
    private void change(String id, Treasure treasure) {
        var delta = new YamlConfiguration();
        delta.set("key", id);
        if (treasure != null) delta.set("value", treasure.serialize());
        else delta.set("deleted", true);
        try {
            Path dir = Files.createDirectories(changes());
            String name = java.util.UUID.nameUUIDFromBytes(id.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".yml";
            replaceSnapshot(dir.resolve(name), delta);
            dirty = true;
        } catch (IOException failure) {
            throw new IllegalStateException("宝藏增量存档失败 " + id, failure);
        }
    }

    private void replay(FileConfiguration snapshot) {
        if (Files.notExists(changes())) return;
        try (var entries = Files.newDirectoryStream(changes(), "*.yml")) {
            for (Path file : entries) {
                var delta = readSnapshot(file);
                String id = delta.getString("key");
                if (id == null || id.isBlank() || id.contains(".")) throw new IOException("Invalid key " + file);
                String path = "treasures." + id;
                if (delta.getBoolean("deleted")) snapshot.set(path, null);
                else {
                    var section = delta.getConfigurationSection("value");
                    if (section == null || !id.equals(section.getString("id"))) throw new IOException("Invalid record " + file);
                    snapshot.createSection(path, section.getValues(false));
                }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("宝藏增量恢复失败", failure);
        }
    }

    @Override
    public Map<String, Treasure> loadAll() {
        Map<String, Treasure> result = new LinkedHashMap<>();
        FileConfiguration dataConfig = readSnapshot(dataFile.toPath());
        replay(dataConfig);
        ConfigurationSection treasuresSection = dataConfig.getConfigurationSection("treasures");
        if (treasuresSection == null) {
            return result;
        }

        int skipped = 0;
        for (String id : treasuresSection.getKeys(false)) {
            ConfigurationSection treasureSection = treasuresSection.getConfigurationSection(id);
            if (treasureSection == null) {
                continue;
            }

            Map<String, Object> data = new HashMap<>();
            for (String key : treasureSection.getKeys(false)) {
                data.put(key, treasureSection.get(key));
            }

            // deserialize 内部已兜底异常并返回 null；过期数据由调用方过滤
            Treasure treasure = Treasure.deserialize(data);
            if (treasure == null) {
                skipped++;
                continue;
            }
            if (treasure.isExpired() || !Files.notExists(new ClaimLedger(treasure.getId(),
                    treasure.getCreateTime()).receipt(receipts))) {
                // 记录已过期但箱子可能still残留在世界里：登记后在区块加载时回收
                TreasureBlocks.scheduleCleanup(treasure.getLocation());
                skipped++;
                continue;
            }
            result.put(id, treasure);
        }

        if (skipped > 0) {
            plugin.getLogger().info("已跳过 " + skipped + " 条过期或损坏的宝藏记录（残留宝箱将在区块加载时清理）");
        }
        return result;
    }

    @Override
    public CompletableFuture<Payment> reserve(String key, java.util.UUID attempt, java.util.UUID buyer, int amount) {
        try {
            Path dir = Files.createDirectories(dataFile.toPath().resolveSibling("payment-review"));
            Path file = dir.resolve(java.util.UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".pending");
            Files.writeString(file, attempt + " " + key + " " + buyer + " " + amount, StandardOpenOption.CREATE_NEW);
            return CompletableFuture.completedFuture(Payment.NEW);
        } catch (java.nio.file.FileAlreadyExistsException pending) {
            return CompletableFuture.completedFuture(Payment.BLOCKED);
        } catch (IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override
    public void settle(String key, java.util.UUID attempt, boolean membership, Treasure created) {
        Path file = dataFile.toPath().resolveSibling("payment-review")
                .resolve(java.util.UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".pending");
        try {
            if (Files.readString(file).startsWith(attempt + " ")) Files.delete(file);
        } catch (IOException failure) {
            plugin.getLogger().severe("宝藏交易待核账 " + key + " " + failure);
        }
    }

    @Override
    public void save(Treasure treasure) {
        if (closed) throw new IllegalStateException("Storage unavailable");
        change(treasure.getId(), treasure);
    }

    @Override
    public void delete(String id) {
        change(id, null);
    }

    @Override
    public CompletableFuture<Boolean> claim(Treasure treasure, UUID recipient, boolean cancel) {
        ClaimLedger key = new ClaimLedger(treasure.getId(), treasure.getCreateTime());
        YamlConfiguration snapshot = new YamlConfiguration();
        snapshot.set("recipient", recipient.toString());
        snapshot.set("operation", cancel ? "CANCEL" : "CLAIM");
        snapshot.set("treasure", treasure.serialize());
        String serialized = snapshot.saveToString();
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                result.complete(key.reserveFile(receipts, serialized));
            } catch (IOException | RuntimeException error) {
                result.completeExceptionally(error);
            }
        });
        return result;
    }

    @Override
    public void recordDelivery(Treasure treasure, String result) {
        Path receipt = new ClaimLedger(treasure.getId(), treasure.getCreateTime()).receipt(receipts);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                Files.writeString(receipt.resolveSibling(receipt.getFileName() + ".result"),
                        result, StandardOpenOption.CREATE_NEW);
            } catch (IOException error) {
                plugin.getLogger().severe("领取结果写入失败，请人工核对 " + receipt + " " + result + " " + error.getMessage());
            }
        });
    }

    @Override
    public void saveAll(Collection<Treasure> treasures) {
        writeToDisk(new ArrayList<>(treasures));
    }

    private void flush() {
        if (flushing || closed) {
            return;
        }
        Supplier<Collection<Treasure>> supplier = treasuresSupplier;
        if (supplier == null) {
            return;
        }

        Collection<Treasure> snapshot = supplier.get();
        dirty = false;
        writeToDisk(snapshot instanceof ArrayList<Treasure> list ? list : new ArrayList<>(snapshot));
    }

    private FileConfiguration buildConfig(Collection<Treasure> treasures) {
        FileConfiguration dataConfig = new YamlConfiguration();
        for (Treasure treasure : treasures) {
            String path = "treasures." + treasure.getId();
            try {
                for (Map.Entry<String, Object> entry : treasure.serialize().entrySet()) {
                    dataConfig.set(path + "." + entry.getKey(), entry.getValue());
                }
            } catch (RuntimeException e) {
                // 单条数据损坏时跳过该条，避免整份存档写入失败甚至中断定时落盘任务
                plugin.getLogger().warning("宝藏 " + treasure.getId() + " 序列化失败，已跳过: " + e.getMessage());
            }
        }
        return dataConfig;
    }

    private void writeToDisk(Collection<Treasure> treasures) {
        if (closed) {
            return;
        }
        FileConfiguration dataConfig = buildConfig(treasures);

        if (dataFile.getParentFile() != null && !dataFile.getParentFile().exists()
                && !dataFile.getParentFile().mkdirs()) {
            plugin.getLogger().severe("无法创建数据目录: " + dataFile.getParentFile());
            return;
        }

        flushing = true;
        long sequence = writeSequence.incrementAndGet();

        // 文件 IO 放到异步线程，避免大存档阻塞服务器主线程；
        // 插件正在关闭时调度器已不可用，直接同步写入
        if (closed || !plugin.isEnabled()) {
            writeSync(dataConfig, true);
            flushing = false;
            return;
        }

        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                writeSync(dataConfig, false);
            } finally {
                // 期间若有更新的写入启动，则由那次写入负责复位标记
                if (writeSequence.get() == sequence) {
                    flushing = false;
                }
            }
        });
    }

    /**
     * 实际写文件。用锁串行化：定时任务的异步写入与关闭时的同步写入可能并发，
     * 若旧快照后写入完成，会用过期数据覆盖新数据。
     */
    private void writeSync(FileConfiguration dataConfig, boolean force) {
        writeLock.lock();
        try {
            // 关闭后的异步写入直接丢弃：close() 会用最新快照同步写一次
            if (closed && !force) {
                return;
            }
            replaceSnapshot(dataFile.toPath(), dataConfig);
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().severe("无法保存宝藏数据: " + e.getMessage());
            dirty = true; // 保存失败，下一轮重试
        } finally {
            writeLock.unlock();
        }
    }

    static void replaceSnapshot(Path file, FileConfiguration config) throws IOException {
        Path temp = Files.createTempFile(file.toAbsolutePath().getParent(), "tloot-", ".tmp");
        try {
            config.save(temp.toFile());
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public void discardOnClose() {
        treasuresSupplier = null;
    }

    @Override
    public void close() {
        if (flushTask != null) {
            flushTask.cancel();
            flushTask = null;
        }
        // 标记关闭后，任何尚未执行的异步写入都会在拿到锁时被丢弃，保证最终快照一定是 close() 写出的这份
        closed = true;
        if (treasuresSupplier != null) {
            writeToDiskSync(new ArrayList<>(treasuresSupplier.get()));
        }
    }

    private void writeToDiskSync(Collection<Treasure> treasures) {
        writeLock.lock();
        try {
            var snapshot = buildConfig(treasures);
            for (Treasure t : treasures) {
                if (!snapshot.contains("treasures." + t.getId() + ".id")) {
                    plugin.getLogger().severe("宝藏快照不完整，保留增量存档");
                    return;
                }
            }
            replaceSnapshot(dataFile.toPath(), snapshot);
            if (Files.isDirectory(changes())) {
                try (var entries = Files.newDirectoryStream(changes(), "*.yml")) {
                    for (Path file : entries) {
                        if (file.getFileName().toString().matches("[a-f0-9-]{36}[.]yml")) Files.deleteIfExists(file);
                    }
                }
            }
        } catch (IOException failure) {
            plugin.getLogger().severe("宝藏关服快照保存或增量清理失败 " + failure);
        } finally {
            writeLock.unlock();
        }
    }
}

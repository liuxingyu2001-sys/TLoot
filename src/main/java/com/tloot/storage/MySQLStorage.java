package com.tloot.storage;

import com.tloot.TLoot;
import com.tloot.data.Treasure;
import com.tloot.util.TreasureBlocks;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class MySQLStorage implements StorageBackend {

    private final TLoot plugin;
    private final String host;
    private final int port;
    private final String database;
    private final String username;
    private final String password;
    private final String tablePrefix;
    private final int poolSize;

    private static final String UPSERT_SQL =
            "INSERT INTO %s (id, owner_uuid, owner_name, world, x, y, z, guaranteed_coins, ticket_price,"
                    + " create_time, expire_time, items, commands, participants, doom) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE "
                    + "owner_uuid=VALUES(owner_uuid), owner_name=VALUES(owner_name), world=VALUES(world), "
                    + "x=VALUES(x), y=VALUES(y), z=VALUES(z), guaranteed_coins=VALUES(guaranteed_coins), "
                    + "ticket_price=VALUES(ticket_price), create_time=VALUES(create_time), "
                    + "expire_time=VALUES(expire_time), items=VALUES(items), commands=VALUES(commands), "
                    + "participants=VALUES(participants), doom=VALUES(doom)";

    private HikariDataSource dataSource;
    /** Bounded queue rejects writes on overload instead of silently losing a creation or deletion. */
    private ExecutorService executor;

    private void enqueue(Runnable task) {
        try {
            executor.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 队列满（2048 条待写）或已在关闭流程中：抛出明确异常，
            // 由调用方决定是回滚（创建宝藏）还是仅记录日志（参与者落库）
            throw new IllegalStateException("存储队列已满或已关闭，写入被拒绝", e);
        }
    }

    public MySQLStorage(TLoot plugin, String host, int port, String database,
                        String username, String password, String tablePrefix, int poolSize) {
        this.plugin = plugin;
        this.host = host;
        this.port = port;
        this.database = database;
        this.username = username;
        this.password = password;
        this.tablePrefix = tablePrefix;
        this.poolSize = poolSize;
    }

    @Override
    public void init() {
        executor = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(2048),
                new ThreadPoolExecutor.AbortPolicy());

        createDatabase();

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + database + "?useSSL=false&allowPublicKeyRetrieval=true&autoReconnect=true");
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(poolSize);
        config.setMinimumIdle(2);
        config.setConnectionTimeout(10000);
        config.setIdleTimeout(300000);
        config.setMaxLifetime(600000);
        config.setPoolName("TLoot-HikariPool");
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");

        dataSource = new HikariDataSource(config);
        createTable();
        plugin.getLogger().info("MySQL 存储已连接: " + host + ":" + port + "/" + database);
    }

    private void createDatabase() {
        String url = "jdbc:mysql://" + host + ":" + port + "/?useSSL=false&allowPublicKeyRetrieval=true";
        try (Connection conn = java.sql.DriverManager.getConnection(url, username, password);
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("CREATE DATABASE IF NOT EXISTS `" + database + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        } catch (SQLException e) {
            plugin.getLogger().severe("无法自动创建数据库: " + e.getMessage());
        }
    }

    private void createTable() {
        String sql = "CREATE TABLE IF NOT EXISTS " + tablePrefix + "treasures (" +
                "id VARCHAR(8) PRIMARY KEY," +
                "owner_uuid VARCHAR(36) NOT NULL," +
                "owner_name VARCHAR(16) NOT NULL," +
                "world VARCHAR(64) NOT NULL," +
                "x DOUBLE NOT NULL," +
                "y DOUBLE NOT NULL," +
                "z DOUBLE NOT NULL," +
                "guaranteed_coins INT NOT NULL," +
                "ticket_price INT NOT NULL," +
                "create_time BIGINT NOT NULL," +
                "expire_time BIGINT NOT NULL," +
                "items LONGTEXT," +
                "commands TEXT," +
                "participants TEXT," +
                "doom TINYINT(1) NOT NULL DEFAULT 0" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin";

        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);
            ensureDoomColumn(conn);
            stmt.executeUpdate("CREATE TABLE IF NOT EXISTS " + tablePrefix + "payments ("
                    + "payment_key VARCHAR(190) PRIMARY KEY, attempt CHAR(36), buyer CHAR(36),"
                    + "amount INT, paid INT DEFAULT 0) ENGINE=InnoDB");
            stmt.executeUpdate(ClaimLedger.schema(tablePrefix) + " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin");
        } catch (SQLException e) {
            throw new IllegalStateException("无法创建宝藏数据表", e);
        }
    }

    /**
     * 旧版本的数据表没有 doom 列；MySQL 不支持 ADD COLUMN IF NOT EXISTS，
     * 通过 INFORMATION_SCHEMA 判断后再补列，升级后无需手动改表。
     */
    private void ensureDoomColumn(Connection conn) throws SQLException {
        String table = tablePrefix + "treasures";
        String check = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = 'doom'";
        try (PreparedStatement ps = conn.prepareStatement(check)) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    return;
                }
            }
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("ALTER TABLE " + table + " ADD COLUMN doom TINYINT(1) NOT NULL DEFAULT 0");
            plugin.getLogger().info("已为旧数据表补充 doom 列（厄运宝藏）");
        } catch (SQLException e) {
            throw new IllegalStateException("旧数据表升级失败，请手动执行: ALTER TABLE " + table
                    + " ADD COLUMN doom TINYINT(1) NOT NULL DEFAULT 0", e);
        }
    }

    @Override
    public CompletableFuture<Payment> reserve(String key, UUID attempt, UUID buyer, int amount) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection c = dataSource.getConnection();
                 var insert = c.prepareStatement("INSERT INTO " + tablePrefix
                         + "payments (payment_key,attempt,buyer,amount) VALUES (?,?,?,?)")) {
                insert.setString(1, key);
                insert.setString(2, attempt.toString());
                insert.setString(3, buyer.toString());
                insert.setInt(4, amount);
                try {
                    insert.executeUpdate();
                    return Payment.NEW;
                } catch (SQLException duplicate) {
                    if (duplicate.getErrorCode() != 1062) throw duplicate;
                }
                try (var lookup = c.prepareStatement("SELECT paid FROM " + tablePrefix
                        + "payments WHERE payment_key=? AND buyer=?")) {
                    lookup.setString(1, key);
                    lookup.setString(2, buyer.toString());
                    try (var rows = lookup.executeQuery()) {
                        return rows.next() && rows.getInt(1) == 1 ? Payment.PAID : Payment.BLOCKED;
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException(key, e);
            }
        }, executor);
    }

    @Override
    public void settle(String key, UUID attempt, boolean membership, Treasure created) {
        enqueue(() -> {
            String sql = (membership ? "UPDATE " + tablePrefix + "payments SET paid=1" : "DELETE FROM " + tablePrefix + "payments")
                    + " WHERE payment_key=? AND attempt=?"
                    + (created == null ? "" : " AND EXISTS (SELECT 1 FROM " + tablePrefix + "treasures WHERE id=? AND create_time=?)");
            try (Connection c = dataSource.getConnection(); var ps = c.prepareStatement(sql)) {
                ps.setString(1, key);
                ps.setString(2, attempt.toString());
                if (created != null) {
                    ps.setString(3, created.getId());
                    ps.setLong(4, created.getCreateTime());
                }
                if (ps.executeUpdate() != 1) plugin.getLogger().severe("宝藏交易待核账 " + key + " " + attempt);
            } catch (SQLException failure) {
                plugin.getLogger().severe("宝藏交易结算失败 " + key + " " + failure);
            }
        });
    }

    @Override
    public Map<String, Treasure> loadAll() {
        Map<String, Treasure> result = new HashMap<>();
        if (dataSource == null) {
            plugin.getLogger().severe("数据库尚未初始化，无法加载宝藏数据");
            return result;
        }
        String sql = ClaimLedger.activeQuery(tablePrefix, true);

        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {

            int skipped = 0;
            int expired = 0;
            while (rs.next()) {
                try {
                    Treasure treasure = fromResultSet(rs);
                    if (treasure == null) {
                        continue;
                    }
                    if (treasure.isExpired()) {
                        // 记录已过期但箱子可能仍残留在世界里：登记后在区块加载时回收
                        TreasureBlocks.scheduleCleanup(treasure.getLocation());
                        expired++;
                        continue;
                    }
                    result.put(treasure.getId(), treasure);
                } catch (Exception e) {
                    // 单行数据损坏（例如 uuid 字段被手工改坏）不应让整份宝藏数据加载失败
                    skipped++;
                    plugin.getLogger().warning("跳过一条无法解析的宝藏记录: " + e.getMessage());
                }
            }
            if (skipped > 0) {
                plugin.getLogger().warning("共跳过 " + skipped + " 条损坏的宝藏记录");
            }
            if (expired > 0) {
                plugin.getLogger().info("已清理 " + expired + " 条过期宝藏记录（残留宝箱将在区块加载时清理）");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("无法加载宝藏数据", e);
        }
        return result;
    }

    @Override
    public void save(Treasure treasure) {
        if (dataSource == null || executor == null || treasure == null) {
            return;
        }

        // 提前在调用线程（主线程）完成数据快照，避免异步线程读取可变对象
        final String itemsBase64;
        try {
            itemsBase64 = itemStacksToBase64(treasure.getItems());
        } catch (RuntimeException e) {
            // 不能写入 NULL：那会把数据库里原有的奖励物品覆盖掉
            throw new IllegalStateException("无法序列化宝藏物品: " + treasure.getId(), e);
        }
        String commands = String.join("\n", treasure.getCommands());
        String participants = joinParticipants(treasure.getParticipants());
        // 坐标也在主线程取好：getLocation() 可能惰性补全世界（Bukkit.getWorld），不能放到异步线程
        Location location = treasure.getLocation();
        final double x = location != null ? location.getX() : 0;
        final double y = location != null ? location.getY() : 0;
        final double z = location != null ? location.getZ() : 0;

        enqueue(() -> {
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(upsertSql())) {
                bind(ps, treasure, x, y, z, itemsBase64, commands, participants);
                ps.executeUpdate();
            } catch (SQLException e) {
                plugin.getLogger().severe("无法保存宝藏 " + treasure.getId() + ": " + e.getMessage());
            }
        });
    }

    @Override
    public CompletableFuture<Boolean> claim(Treasure treasure, UUID recipient, boolean cancel) {
        ClaimLedger key = new ClaimLedger(treasure.getId(), treasure.getCreateTime());
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        enqueue(() -> {
            try (Connection connection = dataSource.getConnection()) {
                boolean acquired = key.reserve(connection, tablePrefix, recipient, cancel);
                result.complete(acquired);
                // 即使下方清理失败，加载查询仍排除已领取记录。
                try (var ps = connection.prepareStatement("DELETE FROM " + tablePrefix
                        + "treasures WHERE id=? AND create_time=?")) {
                    ps.setString(1, key.id());
                    ps.setLong(2, key.created());
                    ps.executeUpdate();
                }
            } catch (SQLException | RuntimeException error) {
                if (!result.completeExceptionally(error)) {
                    plugin.getLogger().warning("清理已领取宝藏失败 " + key + ": " + error.getMessage());
                }
            }
        });
        return result;
    }

    @Override
    public void recordDelivery(Treasure treasure, String result) {
        ClaimLedger key = new ClaimLedger(treasure.getId(), treasure.getCreateTime());
        enqueue(() -> {
            try (Connection connection = dataSource.getConnection()) {
                key.record(connection, tablePrefix, result);
            } catch (SQLException error) {
                plugin.getLogger().severe("领取结果写入失败，请人工核对 " + key + " " + result + " " + error.getMessage());
            }
        });
    }

    @Override
    public void delete(String id) {
        if (dataSource == null || executor == null || id == null) {
            return;
        }

        enqueue(() -> {
            String sql = "DELETE FROM " + tablePrefix + "treasures WHERE id = ?";
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, id);
                ps.executeUpdate();
            } catch (SQLException e) {
                plugin.getLogger().severe("无法删除宝藏 " + id + ": " + e.getMessage());
            }
        });
    }

    @Override
    public void saveAll(Collection<Treasure> treasures) {
        if (dataSource == null || executor == null || treasures == null || treasures.isEmpty()) {
            return;
        }

        List<Treasure> snapshot = new ArrayList<>(treasures.size());
        List<double[]> locations = new ArrayList<>(treasures.size());
        List<String> itemsData = new ArrayList<>(treasures.size());
        List<String> commandsData = new ArrayList<>(treasures.size());
        List<String> participantsData = new ArrayList<>(treasures.size());
        for (Treasure treasure : treasures) {
            try {
                String serialized = itemStacksToBase64(treasure.getItems());
                Location location = treasure.getLocation();
                snapshot.add(treasure);
                locations.add(new double[]{
                        location != null ? location.getX() : 0,
                        location != null ? location.getY() : 0,
                        location != null ? location.getZ() : 0});
                itemsData.add(serialized);
                commandsData.add(String.join("\n", treasure.getCommands()));
                participantsData.add(joinParticipants(treasure.getParticipants()));
            } catch (RuntimeException e) {
                plugin.getLogger().severe("宝藏 " + treasure.getId() + " 的物品无法序列化，已跳过该记录: "
                        + e.getMessage());
            }
        }

        if (snapshot.isEmpty()) {
            return;
        }

        enqueue(() -> {
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(upsertSql())) {
                boolean originalAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    for (int i = 0; i < snapshot.size(); i++) {
                        double[] loc = locations.get(i);
                        bind(ps, snapshot.get(i), loc[0], loc[1], loc[2],
                                itemsData.get(i), commandsData.get(i), participantsData.get(i));
                        ps.addBatch();
                    }
                    ps.executeBatch();
                    conn.commit();
                } catch (SQLException e) {
                    conn.rollback();
                    throw e;
                } finally {
                    conn.setAutoCommit(originalAutoCommit);
                }
            } catch (SQLException e) {
                plugin.getLogger().severe("无法批量保存宝藏数据: " + e.getMessage());
            }
        });
    }

    private String upsertSql() {
        return UPSERT_SQL.formatted(tablePrefix + "treasures");
    }

    private static String joinParticipants(List<UUID> participants) {
        List<String> participantStrs = new ArrayList<>(participants.size());
        for (UUID uuid : participants) {
            participantStrs.add(uuid.toString());
        }
        return String.join(",", participantStrs);
    }

    private static void bind(PreparedStatement ps, Treasure treasure,
                             double x, double y, double z,
                             String itemsBase64, String commands, String participants) throws SQLException {
        ps.setString(1, treasure.getId());
        ps.setString(2, treasure.getOwnerUuid().toString());
        ps.setString(3, treasure.getOwnerName());
        ps.setString(4, treasure.getWorldName());

        ps.setDouble(5, x);
        ps.setDouble(6, y);
        ps.setDouble(7, z);

        ps.setInt(8, treasure.getGuaranteedCoins());
        ps.setInt(9, treasure.getTicketPrice());
        ps.setLong(10, treasure.getCreateTime());
        ps.setLong(11, treasure.getExpireTime());
        ps.setString(12, itemsBase64);
        ps.setString(13, commands);
        ps.setString(14, participants);
        ps.setBoolean(15, treasure.isDoom());
    }

    @Override
    public void close() {
        if (executor == null) {
            if (dataSource != null && !dataSource.isClosed()) {
                dataSource.close();
            }
            return;
        }

        executor.shutdown();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
        }
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }

    private Treasure fromResultSet(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        UUID ownerUuid = UUID.fromString(rs.getString("owner_uuid"));
        String ownerName = rs.getString("owner_name");
        String worldName = rs.getString("world");
        double x = rs.getDouble("x");
        double y = rs.getDouble("y");
        double z = rs.getDouble("z");
        int guaranteedCoins = rs.getInt("guaranteed_coins");
        int ticketPrice = rs.getInt("ticket_price");
        long createTime = rs.getLong("create_time");
        long expireTime = rs.getLong("expire_time");
        String itemsBase64 = rs.getString("items");
        String commandsStr = rs.getString("commands");
        String participantsStr = rs.getString("participants");
        boolean doom = rs.getBoolean("doom");

        World world = Bukkit.getWorld(worldName);
        Location location = new Location(world, x, y, z);

        List<ItemStack> items = itemStacksFromBase64(itemsBase64);

        List<String> commands = new ArrayList<>();
        if (commandsStr != null && !commandsStr.isEmpty()) {
            for (String cmd : commandsStr.split("\n")) {
                if (!cmd.isEmpty()) {
                    commands.add(cmd);
                }
            }
        }

        Treasure treasure = new Treasure(id, ownerUuid, ownerName, worldName, location,
                guaranteedCoins, ticketPrice, items, commands, expireTime, createTime, doom);

        if (participantsStr != null && !participantsStr.isEmpty()) {
            for (String uuidStr : participantsStr.split(",")) {
                if (!uuidStr.isEmpty()) {
                    treasure.addParticipant(UUID.fromString(uuidStr.trim()));
                }
            }
        }

        return treasure;
    }

    public static String itemStacksToBase64(List<ItemStack> items) {
        try {
            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            BukkitObjectOutputStream dataOutput = new BukkitObjectOutputStream(outputStream);
            dataOutput.writeInt(items.size());
            for (ItemStack item : items) {
                dataOutput.writeObject(item);
            }
            dataOutput.close();
            return Base64.getEncoder().encodeToString(outputStream.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException("无法序列化物品", e);
        }
    }

    public static List<ItemStack> itemStacksFromBase64(String data) {
        List<ItemStack> items = new ArrayList<>();
        if (data == null || data.isEmpty()) {
            return items;
        }
        try {
            ByteArrayInputStream inputStream = new ByteArrayInputStream(Base64.getDecoder().decode(data));
            BukkitObjectInputStream dataInput = new BukkitObjectInputStream(inputStream);
            int size = dataInput.readInt();
            for (int i = 0; i < size; i++) {
                ItemStack item = (ItemStack) dataInput.readObject();
                if (item != null) {
                    items.add(item);
                }
            }
            dataInput.close();
        } catch (IOException | ClassNotFoundException e) {
            throw new RuntimeException("无法反序列化物品", e);
        }
        return items;
    }
}

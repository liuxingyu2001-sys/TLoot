package com.tloot.storage;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** 宝藏短 ID 会复用，领取凭据须同时绑定创建时间。凭据在发奖前提交，结果未知时禁止自动重发。 */
record ClaimLedger(String id, long created) {
    ClaimLedger {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("无效的宝藏编号");
    }

    Path receipt(Path directory) {
        return directory.resolve(id + "-" + created + ".yml");
    }

    boolean reserveFile(Path directory, String snapshot) throws IOException {
        Files.createDirectories(directory);
        try {
            Files.writeString(receipt(directory), snapshot, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            return true;
        } catch (FileAlreadyExistsException duplicate) {
            return false;
        }
    }

    static String schema(String prefix) {
        return "CREATE TABLE IF NOT EXISTS " + prefix + "claims (id VARCHAR(8) NOT NULL, create_time BIGINT NOT NULL,"
                + " recipient VARCHAR(36) NOT NULL, guaranteed_coins INT NOT NULL, items LONGTEXT, commands TEXT,"
                + " delivery TEXT NOT NULL, PRIMARY KEY(id, create_time))";
    }

    static String activeQuery(String prefix, boolean mysql) {
        // 编号由 ASCII 字符组成。MySQL 按字节匹配，避免不同表的默认排序规则冲突（1267）。
        String id = mysql ? "CAST(t.id AS BINARY)" : "t.id";
        return "SELECT t.* FROM " + prefix + "treasures t WHERE NOT EXISTS (SELECT 1 FROM "
                + prefix + "claims c WHERE c.id=" + id + " AND c.create_time=t.create_time)";
    }

    boolean reserve(Connection connection, String prefix, UUID recipient) throws SQLException {
        return reserve(connection, prefix, recipient, false);
    }

    boolean reserve(Connection connection, String prefix, UUID recipient, boolean cancel) throws SQLException {
        // 单条 INSERT SELECT 由主键仲裁并发领取。仅在数据库已确认持久化宝藏后允许抢占。
        String sql = "INSERT INTO " + prefix + "claims (id,create_time,recipient,guaranteed_coins,items,commands,delivery)"
                + " SELECT id,create_time,?,guaranteed_coins,items,commands,? FROM " + prefix
                + "treasures WHERE id=? AND create_time=?"
                + (cancel ? " AND owner_uuid=? AND (participants IS NULL OR participants='')" : "");
        try (var ps = connection.prepareStatement(sql)) {
            ps.setString(1, recipient.toString());
            ps.setString(2, cancel ? "CANCEL_PENDING" : "PENDING");
            ps.setString(3, id);
            ps.setLong(4, created);
            if (cancel) ps.setString(5, recipient.toString());
            if (ps.executeUpdate() == 1) return true;
        } catch (SQLException error) {
            if (!exists(connection, prefix)) throw error;
            return false;
        }
        if (exists(connection, prefix)) return false;
        throw new SQLException("未找到已保存的宝藏或取消条件已改变 " + id);
    }

    private boolean exists(Connection connection, String prefix) throws SQLException {
        try (var ps = connection.prepareStatement("SELECT 1 FROM " + prefix + "claims WHERE id=? AND create_time=?")) {
            ps.setString(1, id);
            ps.setLong(2, created);
            try (var rows = ps.executeQuery()) {
                return rows.next();
            }
        }
    }

    void record(Connection connection, String prefix, String result) throws SQLException {
        try (var ps = connection.prepareStatement("UPDATE " + prefix + "claims SET delivery=?"
                + " WHERE id=? AND create_time=? AND delivery IN ('PENDING','CANCEL_PENDING')")) {
            ps.setString(1, result);
            ps.setString(2, id);
            ps.setLong(3, created);
            if (ps.executeUpdate() != 1) throw new SQLException("未找到待核销凭据 " + id);
        }
    }
}

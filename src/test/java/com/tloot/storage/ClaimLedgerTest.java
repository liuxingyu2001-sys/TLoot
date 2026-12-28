package com.tloot.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ClaimLedgerTest {
    @TempDir Path dir;
    private final ClaimLedger key = new ClaimLedger("ABCDE123", 42);

    @Test void fileSurvivesRestartAndShortIdCanBeReused() throws Exception {
        assertTrue(key.reserveFile(dir, "a"));
        assertFalse(new ClaimLedger("ABCDE123", 42).reserveFile(dir, "b"));
        assertEquals("a", Files.readString(key.receipt(dir)));
        assertTrue(new ClaimLedger("ABCDE123", 43).reserveFile(dir, "b"));
        assertThrows(IllegalArgumentException.class, () -> new ClaimLedger("../a", 1));
        assertThrows(java.io.IOException.class, () -> key.reserveFile(key.receipt(dir), "c"));
    }

    @Test void fileRaceHasExactlyOneWinner() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var ready = new CountDownLatch(1);
            var first = pool.submit(() -> { ready.await(); return key.reserveFile(dir, "A"); });
            var second = pool.submit(() -> { ready.await(); return key.reserveFile(dir, "B"); });
            ready.countDown();
            assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertFalse(Files.readString(key.receipt(dir)).isBlank());
        }
    }

    @Test void duplicateAndMissingSqlRowsCannotGrantAndStaleSaveDoesNotResurrect() throws Exception {
        String url = "jdbc:sqlite:" + dir.resolve("db");
        UUID winner = UUID.randomUUID();
        try (var con = DriverManager.getConnection(url); var st = con.createStatement()) {
            st.execute("CREATE TABLE t_treasures (id TEXT, create_time BIGINT, guaranteed_coins INT, items TEXT, commands TEXT)");
            st.execute(ClaimLedger.schema("t_"));
            assertThrows(SQLException.class, () -> key.reserve(con, "t_", winner));
            st.execute("INSERT INTO t_treasures VALUES ('ABCDE123',42,100,'item','cmd')");
            assertTrue(key.reserve(con, "t_", winner));
            assertFalse(key.reserve(con, "t_", UUID.randomUUID()));
            st.execute("DELETE FROM t_treasures");
            assertFalse(key.reserve(con, "t_", UUID.randomUUID()));
            st.execute("INSERT INTO t_treasures VALUES ('ABCDE123',42,100,'item','cmd')");
            assertFalse(st.executeQuery(ClaimLedger.activeQuery("t_", false)).next());
            key.record(con, "t_", "DELIVERED");
            assertThrows(SQLException.class, () -> key.record(con, "t_", "OTHER"));
        }
        try (var con = DriverManager.getConnection(url); var st = con.createStatement()) {
            assertFalse(key.reserve(con, "t_", UUID.randomUUID()));
            var result = st.executeQuery("SELECT * FROM t_claims");
            assertTrue(result.next());
            assertEquals(winner.toString(), result.getString("recipient"));
            assertEquals("DELIVERED", result.getString("delivery"));
            assertFalse(result.next());
        }
    }

    @Test void ownerCancellationCompetesWithClaimAndRejectsStaleParticipants() throws Exception {
        try (var con = DriverManager.getConnection("jdbc:sqlite::memory:"); var st = con.createStatement()) {
            st.execute(ClaimLedger.schema("t_"));
            st.execute("CREATE TABLE t_treasures(id TEXT,create_time BIGINT,guaranteed_coins INT,"
                    + "items TEXT,commands TEXT,owner_uuid TEXT,participants TEXT)");
            UUID owner = UUID.randomUUID();
            st.execute("INSERT INTO t_treasures VALUES ('ABCDE123',42,100,'rewards','cmd','" + owner + "','player')");
            assertThrows(SQLException.class, () -> key.reserve(con, "t_", owner, true));
            st.execute("UPDATE t_treasures SET participants=''");
            assertThrows(SQLException.class, () -> key.reserve(con, "t_", UUID.randomUUID(), true));
            assertTrue(key.reserve(con, "t_", owner, true));
            assertFalse(key.reserve(con, "t_", owner, true));
            assertFalse(key.reserve(con, "t_", UUID.randomUUID(), false));
            key.record(con, "t_", "CANCEL_RETURNED");
            assertThrows(SQLException.class, () -> key.record(con, "t_", "CANCEL_RETURNED"));
            st.execute("UPDATE t_treasures SET create_time=43");
            var second = new ClaimLedger("ABCDE123", 43);
            assertTrue(second.reserve(con, "t_", UUID.randomUUID(), false));
            assertFalse(second.reserve(con, "t_", owner, true));
        }
    }
}

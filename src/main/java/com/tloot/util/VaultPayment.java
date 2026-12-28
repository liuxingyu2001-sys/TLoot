package com.tloot.util;

import com.tloot.TLoot;
import org.bukkit.Bukkit;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Optional Vault extension. Once submission starts, never fall back to a second transfer. */
public final class VaultPayment {
    private VaultPayment() {}

    public enum Result { PAID, REJECTED, UNKNOWN }

    /** Orders remain bound to the original wallet, including refunds after a delayed callback. */
    public static boolean isCurrent(Economy vault) {
        if (vault == null) return false;
        try {
            var service = Bukkit.getServicesManager().getRegistration(Economy.class);
            return service != null && service.getProvider() == vault && service.getPlugin().isEnabled();
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    public static CompletionStage<Result> transfer(Economy vault, OfflinePlayer player, double amount, boolean deposit) {
        if (!isCurrent(vault)) return CompletableFuture.completedFuture(Result.REJECTED);
        if (vault == null || player == null || !Double.isFinite(amount) || amount <= 0) {
            return CompletableFuture.completedFuture(Result.REJECTED);
        }
        Method confirmed = null;
        try {
            Method probe;
            try {
                probe = vault.getClass().getMethod("supportsConfirmedTransfers");
            } catch (NoSuchMethodException legacy) {
                probe = null;
            }
            if (probe != null) {
                Object support = probe.invoke(vault);
                if (!(support instanceof Boolean)) return CompletableFuture.completedFuture(Result.REJECTED);
                if (Boolean.TRUE.equals(support)) {
                    confirmed = vault.getClass().getMethod("transferConfirmedAsync", UUID.class, double.class, boolean.class);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return CompletableFuture.completedFuture(Result.REJECTED);
        }

        try {
            if (confirmed == null) {
                EconomyResponse response = deposit ? vault.depositPlayer(player, amount) : vault.withdrawPlayer(player, amount);
                return CompletableFuture.completedFuture(classify(response, amount));
            }
            Object submitted = confirmed.invoke(vault, player.getUniqueId(), amount, deposit);
            if (submitted instanceof CompletionStage<?> stage) {
                return stage.handle((response, error) -> error == null ? classify(response, amount) : Result.UNKNOWN);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError uncertain) {
            // The provider may already have committed before throwing.
        }
        return CompletableFuture.completedFuture(Result.UNKNOWN);
    }

    public static CompletableFuture<Result> onMain(TLoot plugin, Economy vault, OfflinePlayer player,
                                                      double amount, boolean deposit, String reference) {
        if (amount == 0) return CompletableFuture.completedFuture(Result.PAID);
        var completed = new CompletableFuture<Result>();
        var log = plugin.getLogger();
        String detail = " 玩家=" + player.getUniqueId() + " 金额=" + amount + " 入账=" + deposit + " " + reference;
        transfer(vault, player, amount, deposit).whenComplete((result, failure) -> {
            Result outcome = failure == null ? result : Result.UNKNOWN;
            if (outcome == Result.UNKNOWN || (deposit && outcome == Result.REJECTED)) {
                log.severe("转账未确认，请人工核账" + detail);
            }
            try {
                if (Bukkit.isPrimaryThread()) completed.complete(outcome);
                else Bukkit.getScheduler().runTask(plugin, () -> { completed.complete(outcome); });
            } catch (RuntimeException stopped) {
                log.severe("款项回调调度失败，请人工核账" + detail + " 结果=" + outcome);
            }
        });
        return completed;
    }

    private static Result classify(Object value, double requested) {
        if (!(value instanceof EconomyResponse response)) return Result.UNKNOWN;
        if (response.transactionSuccess()) {
            return Double.compare(requested, response.amount) == 0 ? Result.PAID : Result.UNKNOWN;
        }
        return response.type == EconomyResponse.ResponseType.FAILURE ? Result.REJECTED : Result.UNKNOWN;
    }
}

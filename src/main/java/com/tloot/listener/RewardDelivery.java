package com.tloot.listener;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** 各类奖励独立记录，外部服务抛错时结果未知，不重复尝试。 */
public record RewardDelivery(boolean itemsConfirmed, boolean coinsConfirmed, List<Integer> unconfirmedCommands) {
    public static RewardDelivery run(Runnable items, int coins, BooleanSupplier deposit,
                              List<String> commands, Predicate<String> dispatch) {
        boolean itemsOk = tryOnce(() -> {
            items.run();
            return true;
        });
        boolean coinsOk = coins <= 0 || tryOnce(deposit);
        List<Integer> failures = new ArrayList<>();
        for (int i = 0; i < commands.size(); i++) {
            String command = commands.get(i);
            if (!tryOnce(() -> dispatch.test(command))) failures.add(i + 1);
        }
        return new RewardDelivery(itemsOk, coinsOk, List.copyOf(failures));
    }

    /** Deliver items and commands while the original player is online. Only settle the ledger after credit. */
    public static CompletableFuture<RewardDelivery> confirmed(Runnable items, Supplier<CompletableFuture<Boolean>> deposit,
                                                             List<String> commands, Predicate<String> dispatch) {
        boolean delivered = tryOnce(() -> {
            items.run();
            return true;
        });
        CompletableFuture<Boolean> receipt;
        try {
            receipt = java.util.Objects.requireNonNull(deposit.get());
        } catch (RuntimeException error) {
            receipt = CompletableFuture.completedFuture(false);
        }
        List<Integer> failures = new ArrayList<>();
        for (int i = 0; i < commands.size(); i++) {
            String command = commands.get(i);
            if (!tryOnce(() -> dispatch.test(command))) failures.add(i + 1);
        }
        return receipt.handle((paid, error) -> new RewardDelivery(delivered,
                error == null && Boolean.TRUE.equals(paid), List.copyOf(failures)));
    }

    private static boolean tryOnce(BooleanSupplier action) {
        try {
            return action.getAsBoolean();
        } catch (RuntimeException error) {
            java.util.logging.Logger.getLogger("TLoot").log(java.util.logging.Level.SEVERE, "奖励执行异常", error);
            return false;
        }
    }

    public boolean complete() {
        return itemsConfirmed && coinsConfirmed && unconfirmedCommands.isEmpty();
    }
}

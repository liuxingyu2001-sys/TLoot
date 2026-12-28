package com.tloot.storage;

import com.tloot.data.Treasure;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public interface StorageBackend {

    enum Payment { NEW, BLOCKED, PAID }

    default CompletableFuture<Payment> reserve(String key, UUID attempt, UUID buyer, int amount) {
        return CompletableFuture.completedFuture(Payment.BLOCKED);
    }

    default void settle(String key, UUID attempt, boolean membership, Treasure created) {
        throw new IllegalStateException("No payment ledger");
    }

    void init();

    Map<String, Treasure> loadAll();

    void save(Treasure treasure);

    void delete(String id);

    /** true 表示本次取得唯一领取权，false 表示已有领取记录，异常时不得发奖。 */
    CompletableFuture<Boolean> claim(Treasure treasure, UUID recipient, boolean cancel);

    void recordDelivery(Treasure treasure, String result);

    void saveAll(Collection<Treasure> treasures);

    void close();
}

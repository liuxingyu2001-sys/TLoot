package com.tloot.listener;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RewardDeliveryTest {
    @Test void failedDepositNeverReportsSuccessOrRepeatsItems() {
        var calls = new ArrayList<String>();
        var receipt = RewardDelivery.run(() -> calls.add("items"), 5, () -> false, List.of("first", "second"),
                cmd -> { calls.add(cmd); return !cmd.equals("second"); });
        assertFalse(receipt.coinsConfirmed());
        assertTrue(receipt.itemsConfirmed());
        assertFalse(receipt.complete());
        assertEquals(List.of(2), receipt.unconfirmedCommands());
        assertEquals(List.of("items", "first", "second"), calls);
    }

    @Test void zeroCoinsSkipsProvider() {
        assertTrue(RewardDelivery.run(() -> {}, 0, () -> fail("unexpected deposit"), List.of(), cmd -> true).complete());
    }

    @Test void oneProviderThrowingDoesNotSkipOtherRewards() {
        var receipt = RewardDelivery.run(() -> {throw new RuntimeException("full");},
                100, () -> true, List.of("cmd"), cmd -> true);
        assertTrue(receipt.coinsConfirmed());
        assertFalse(receipt.itemsConfirmed());
        assertFalse(receipt.complete());
    }
    @Test void deliveryReceiptsWaitForCreditWithoutReplayingOtherEffects() {
        for (String result : List.of("paid", "declined", "unknown")) {
            var calls = new ArrayList<String>();
            var credit = new java.util.concurrent.CompletableFuture<Boolean>();
            var receipt = RewardDelivery.confirmed(() -> calls.add("items"), () -> {
                calls.add("credit");
                return credit;
            }, List.of("cmd"), calls::add);
            assertFalse(receipt.isDone());
            if (result.equals("unknown")) credit.completeExceptionally(new IllegalStateException());
            else credit.complete(result.equals("paid"));
            assertEquals(result.equals("paid"), receipt.getNow(null).complete());
            assertEquals(List.of("items", "credit", "cmd"), calls);
        }
    }
}

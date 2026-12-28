package com.tloot.data;

import com.tloot.TLoot;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class TreasurePaymentTest {
    private static void register(org.mockito.MockedStatic<Bukkit> bukkit, Economy wallet) {
        var services = mock(org.bukkit.plugin.ServicesManager.class);
        var owner = mock(org.bukkit.plugin.Plugin.class);
        when(owner.isEnabled()).thenReturn(true);
        when(services.getRegistration(Economy.class)).thenReturn(new org.bukkit.plugin.RegisteredServiceProvider<>(
                Economy.class, wallet, org.bukkit.plugin.ServicePriority.Normal, owner));
        bukkit.when(Bukkit::getServicesManager).thenReturn(services);
    }

    @Test void shortSuccessFromOrdinaryWalletStaysUnknown() {
        try (var bukkit = mockStatic(Bukkit.class)) {
            var wallet = mock(Economy.class);
            var user = mock(Player.class);
            register(bukkit, wallet);
            var shortPay = new EconomyResponse(1, 0, EconomyResponse.ResponseType.SUCCESS, "");
            var fullPay = new EconomyResponse(100, 0, EconomyResponse.ResponseType.SUCCESS, "");
            when(wallet.withdrawPlayer(user, 100)).thenReturn(shortPay);
            when(wallet.depositPlayer(user, 100)).thenReturn(fullPay);
            assertEquals(com.tloot.util.VaultPayment.Result.UNKNOWN,
                    com.tloot.util.VaultPayment.transfer(wallet, user, 100, false).toCompletableFuture().getNow(null));
            assertEquals(com.tloot.util.VaultPayment.Result.PAID,
                    com.tloot.util.VaultPayment.transfer(wallet, user, 100, true).toCompletableFuture().getNow(null));
            verify(wallet).withdrawPlayer(user, 100);
            verify(wallet).depositPlayer(user, 100);
        }
    }

    public interface Confirming extends Economy {
        boolean supportsConfirmedTransfers();
        CompletionStage<EconomyResponse> transferConfirmedAsync(UUID player, double amount, boolean deposit);
    }

    @Test void unregisteredProviderCannotChargeOrRefund() {
        try (var bukkit = mockStatic(Bukkit.class)) {
            var wallet = mock(Confirming.class);
            var user = mock(Player.class);
            register(bukkit, mock(Economy.class));
            for (boolean deposit : new boolean[]{false, true}) {
                assertEquals(com.tloot.util.VaultPayment.Result.REJECTED,
                        com.tloot.util.VaultPayment.transfer(wallet, user, 5, deposit).toCompletableFuture().getNow(null));
            }
            verifyNoInteractions(wallet);
        }
    }

    @Test void noTicketOrOwnerIncomeOnRefusalUnknownOrLateDisconnect() throws Exception {
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            for (var outcome : java.util.List.of("refused", "unknown", "offline")) {
                var plugin = mock(TLoot.class, RETURNS_DEEP_STUBS);
                var manager = new TreasureManager(plugin);
                when(plugin.getTreasureManager()).thenReturn(manager);
                var player = mock(Player.class, RETURNS_DEEP_STUBS);
                var id = UUID.randomUUID();
                when(player.getUniqueId()).thenReturn(id);
                when(player.isOnline()).thenReturn(true);
                var provider = mock(Confirming.class);
                register(bukkit, provider);
                when(plugin.getEconomy()).thenReturn(provider);
                when(provider.supportsConfirmedTransfers()).thenReturn(true);
                when(provider.getBalance(player)).thenReturn(500.0);
                var treasure = mock(Treasure.class);
                when(treasure.getOwnerUuid()).thenReturn(UUID.randomUUID());
                when(treasure.getTicketPrice()).thenReturn(50);
                when(treasure.getId()).thenReturn("test");
                var field = TreasureManager.class.getDeclaredField("treasures");
                field.setAccessible(true);
                ((java.util.Map<String,Treasure>) field.get(manager)).put("test", treasure);
                var debit = new CompletableFuture<EconomyResponse>();
                when(provider.transferConfirmedAsync(id, 50, false)).thenReturn(debit);
                when(provider.transferConfirmedAsync(id, 50, true)).thenReturn(new CompletableFuture<>());
                assertEquals(TreasureManager.JoinResult.PENDING, manager.joinTreasure(player, treasure));
                assertEquals(TreasureManager.JoinResult.PENDING, manager.joinTreasure(player, treasure));
                verify(provider).transferConfirmedAsync(id, 50, false);
                boolean offline = outcome.equals("offline");
                if (offline) when(player.isOnline()).thenReturn(false);
                if (outcome.equals("unknown")) debit.completeExceptionally(new IllegalStateException());
                else debit.complete(new EconomyResponse(50, 0, offline ? EconomyResponse.ResponseType.SUCCESS
                        : EconomyResponse.ResponseType.FAILURE, ""));
                if (outcome.equals("unknown")) {
                    assertEquals(TreasureManager.JoinResult.REVIEW, manager.joinTreasure(player, treasure));
                    verify(provider).transferConfirmedAsync(id, 50, false);
                } else if (outcome.equals("refused")) {
                    assertEquals(TreasureManager.JoinResult.CHARGE_FAILED, manager.joinTreasure(player, treasure));
                    verify(provider, times(2)).transferConfirmedAsync(id, 50, false);
                }
                verify(treasure, never()).addParticipant(id);
                verify(provider, never()).withdrawPlayer(player, 50);
                verify(provider, times(offline ? 1 : 0)).transferConfirmedAsync(any(), eq(50d), eq(true));
            }
        }
    }
}

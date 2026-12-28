package com.tloot.listener;

import com.tloot.TLoot;
import com.tloot.data.TreasureManager;
import com.tloot.item.TreasureSignItem;
import com.tloot.util.VaultPayment;
import org.bukkit.Material;
import org.bukkit.block.Chest;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.mockito.Mockito.*;

class CreationPaymentTest {
    @Test void uncertainChargeBlocksOnlyTheSameChest() {
        var plugin = mock(TLoot.class, RETURNS_DEEP_STUBS);
        var manager = mock(TreasureManager.class);
        when(plugin.getTreasureManager()).thenReturn(manager);
        var listener = new TreasureSignListener(plugin);
        var event = mock(PlayerInteractEvent.class, RETURNS_DEEP_STUBS);
        when(event.getAction()).thenReturn(Action.LEFT_CLICK_BLOCK);
        when(event.getHand()).thenReturn(EquipmentSlot.HAND);
        var player = event.getPlayer();
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.isOnline()).thenReturn(true);
        var sign = player.getInventory().getItemInMainHand();
        var block = event.getClickedBlock();
        when(block.getType()).thenReturn(Material.CHEST);
        when(block.getWorld().getUID()).thenReturn(UUID.randomUUID());
        when(block.getWorld().getName()).thenReturn("test");
        when(plugin.getConfigManager().isWorldAllowed("test")).thenReturn(true);
        var chest = mock(Chest.class, RETURNS_DEEP_STUBS);
        when(block.getState()).thenReturn(chest);
        var item = mock(ItemStack.class);
        when(item.getType()).thenReturn(Material.GOLD_INGOT);
        when(item.clone()).thenReturn(item);
        when(chest.getInventory().getContents()).thenReturn(new ItemStack[]{item});
        var economy = plugin.getEconomy();
        when(economy.getBalance(player)).thenReturn(200.0);
        try (var signs = mockStatic(TreasureSignItem.class);
             var payments = mockStatic(VaultPayment.class)) {
            signs.when(() -> TreasureSignItem.isTreasureSign(sign)).thenReturn(true);
            signs.when(() -> TreasureSignItem.getGuaranteedCoins(sign)).thenReturn(100);
            payments.when(() -> VaultPayment.onMain(eq(plugin), eq(economy), eq(player),
                    eq(100d), eq(false), anyString())).thenReturn(
                    CompletableFuture.completedFuture(VaultPayment.Result.UNKNOWN));
            listener.onPlayerInteract(event);
            listener.onPlayerInteract(event);
            verify(player).sendMessage(contains("请勿重复支付"));
            when(block.getX()).thenReturn(4);
            listener.onPlayerInteract(event);
            payments.verify(() -> VaultPayment.onMain(eq(plugin), eq(economy), eq(player),
                    eq(100d), eq(false), anyString()), times(2));
            verify(chest.getInventory(), never()).clear();
        }
    }
}

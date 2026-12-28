package com.tloot.listener;

import com.tloot.TLoot;
import com.tloot.util.Announcer;
import com.tloot.data.Treasure;
import com.tloot.data.TreasureManager;
import com.tloot.item.TreasureSignItem;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.milkbowl.vault.economy.Economy;
import com.tloot.util.VaultPayment;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;

public class TreasureSignListener implements Listener {

    private final TLoot plugin;
    private final java.util.Set<java.util.UUID> creating = new java.util.HashSet<>();
    private record Creation(java.util.UUID player, java.util.UUID world, int x, int y, int z) {}
    private final java.util.Set<Creation> creationReviews = new java.util.HashSet<>();

    public TreasureSignListener(TLoot plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.isCancelled()
                || event.getAction() != Action.LEFT_CLICK_BLOCK
                || event.getHand() != EquipmentSlot.HAND) {
            return;
        }

        Block clickedBlock = event.getClickedBlock();
        if (clickedBlock == null || clickedBlock.getType() != Material.CHEST) {
            return;
        }

        Player player = event.getPlayer();
        ItemStack itemInHand = player.getInventory().getItemInMainHand();
        if (!TreasureSignItem.isTreasureSign(itemInHand)) {
            return;
        }

        // 告示牌发起寻宝必须完全由本插件接管，先取消事件避免原版左键破坏/其它保护插件插手
        event.setCancelled(true);

        String worldName = clickedBlock.getWorld().getName();
        if (!plugin.getConfigManager().isWorldAllowed(worldName)) {
            player.sendMessage(ChatColor.RED + "这个世界不允许创建宝藏！");
            return;
        }

        TreasureManager treasureManager = plugin.getTreasureManager();
        if (treasureManager.findTreasureAtLocation(clickedBlock.getLocation()) != null) {
            player.sendMessage(ChatColor.RED + "这个箱子已经是宝藏了！");
            return;
        }

        int guaranteedCoins = TreasureSignItem.getGuaranteedCoins(itemInHand);
        int ticketPrice = TreasureSignItem.getTicketPrice(itemInHand);

        Economy economy = plugin.getEconomy();
        if (economy == null) {
            player.sendMessage(ChatColor.RED + "金币服务不可用，未创建宝藏。");
            return;
        }
        if (economy.getBalance(player) < guaranteedCoins) {
            player.sendMessage(plugin.getMessageManager().get("general.no-money"));
            return;
        }

        if (!(clickedBlock.getState() instanceof Chest chest)) {
            player.sendMessage(ChatColor.RED + "这个方块不是箱子！");
            return;
        }

        List<ItemStack> items = new ArrayList<>();
        for (ItemStack item : chest.getInventory().getContents()) {
            if (item != null && item.getType() != Material.AIR) {
                items.add(item.clone());
            }
        }

        if (items.isEmpty()) {
            player.sendMessage(plugin.getMessageManager().get("create.no-items"));
            return;
        }

        // 真正扣款成功后才创建宝藏；扣款失败立即中止，避免"没扣钱却生成了宝藏"
        var id = player.getUniqueId();
        var key = new Creation(id, clickedBlock.getWorld().getUID(), clickedBlock.getX(),
                clickedBlock.getY(), clickedBlock.getZ());
        if (creationReviews.contains(key)) {
            player.sendMessage("§c此箱子的押金尚未核清，请勿重复支付，请联系管理员。");
            return;
        }
        if (!creating.add(id)) return;
        ItemStack sign = itemInHand.clone();
        String reference = "宝藏创建 " + clickedBlock.getLocation();
        String paymentKey = "deposit:" + key.world() + ":" + key.x() + ":" + key.y() + ":" + key.z();
        var attempt = java.util.UUID.randomUUID();
        var ledger = treasureManager.paymentStore();
        Runnable release = () -> ledger.settle(paymentKey, attempt, false, null);
        treasureManager.reservePayment(paymentKey, attempt, id, guaranteedCoins).thenCompose(reservation -> {
            if (reservation != com.tloot.storage.StorageBackend.Payment.NEW) {
                if (player.isOnline()) player.sendMessage("§c此箱子已有待核账押金。");
                return java.util.concurrent.CompletableFuture.<VaultPayment.Result>completedFuture(null);
            }
            if (!player.isOnline() || plugin.getTreasureManager() != treasureManager
                    || ledger != treasureManager.paymentStore()) {
                release.run();
                return java.util.concurrent.CompletableFuture.<VaultPayment.Result>completedFuture(null);
            }
            return VaultPayment.onMain(plugin, economy, player, guaranteedCoins, false, reference);
        }).thenAccept(outcome -> {
            if (outcome == null) return;
            if (outcome == VaultPayment.Result.REJECTED) release.run();
            if (outcome != VaultPayment.Result.PAID) {
                if (outcome == VaultPayment.Result.UNKNOWN) creationReviews.add(key);
                if (player.isOnline()) player.sendMessage(outcome == VaultPayment.Result.UNKNOWN
                        ? "§c扣款结果不明，请联系管理员核账。" : "§c扣款失败，未创建宝藏。");
                return;
            }
            ItemStack inHand = player.isOnline() ? player.getInventory().getItemInMainHand() : null;
            if (!sign.equals(inHand) || plugin.getTreasureManager() != treasureManager
                    || player.getWorld() != clickedBlock.getWorld()
                    || !clickedBlock.getWorld().isChunkLoaded(clickedBlock.getX() >> 4, clickedBlock.getZ() >> 4)
                    || clickedBlock.getType() != Material.CHEST || !(clickedBlock.getState() instanceof Chest current)
                    || !plugin.getConfigManager().isWorldAllowed(worldName)
                    || !items.equals(java.util.Arrays.stream(current.getInventory().getContents())
                            .filter(item -> item != null && item.getType() != Material.AIR).toList())) {
                refund(player, economy, guaranteedCoins, reference, key, release);
                return;
            }

            Treasure treasure;
            try {
                treasure = treasureManager.createTreasure(
                        player.getUniqueId(),
                        player.getName(),
                        clickedBlock.getLocation(),
                        guaranteedCoins,
                        ticketPrice,
                        items
                );
            } catch (Exception e) {
                plugin.getLogger().warning("创建宝藏失败 " + e);
                refund(player, economy, guaranteedCoins, reference, key, release);
                return;
            }

            current.getInventory().clear();
            consumeSign(player, inHand);
            ledger.settle(paymentKey, attempt, false, treasure);
            player.sendMessage(plugin.getMessageManager().get("create.success"));
            player.sendMessage(ChatColor.GREEN + "保底金币: " + ChatColor.GOLD + guaranteedCoins);
            player.sendMessage(ChatColor.GREEN + "参与费用: " + ChatColor.GOLD + ticketPrice);
            broadcastTreasureCreated(treasure);
        }).whenComplete((ignored, failure) -> {
            if (failure != null) creationReviews.add(key);
            creating.remove(id);
            if (failure != null) plugin.getLogger().severe("宝藏创建流程异常，请核账 " + reference + " 玩家=" + id + " " + failure);
        });
    }

    private void refund(Player player, Economy economy, int coins, String reference, Creation key, Runnable release) {
        creationReviews.add(key);
        VaultPayment.onMain(plugin, economy, player, coins, true, reference + " 退款").thenAccept(outcome -> {
            if (outcome == VaultPayment.Result.PAID) { release.run(); creationReviews.remove(key); }
            if (player.isOnline()) player.sendMessage(outcome == VaultPayment.Result.PAID
                    ? "§e创建条件已变化，金币已退还。" : "§c创建中止，退款未确认，请联系管理员核账。");
        });
    }

    private void consumeSign(Player player, ItemStack itemInHand) {
        int remaining = itemInHand.getAmount() - 1;
        if (remaining <= 0) {
            player.getInventory().setItemInMainHand(null);
        } else {
            itemInHand.setAmount(remaining);
        }
    }

    private void broadcastTreasureCreated(Treasure treasure) {
        String worldDisplayName = plugin.getConfigManager().getWorldDisplayName(treasure.getWorldName());

        TextComponent message = new TextComponent(
                plugin.getMessageManager().get("prefix")
                        + plugin.getMessageManager().get("broadcast.player-created",
                        "owner", treasure.getOwnerName() == null ? "" : treasure.getOwnerName(),
                        "coins", String.valueOf(treasure.getGuaranteedCoins()),
                        "price", String.valueOf(treasure.getTicketPrice()),
                        "world", worldDisplayName));
        message.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/treasure join " + treasure.getId()));
        message.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new ComponentBuilder(plugin.getMessageManager().get("broadcast.hover-join")).create()));

        Announcer.announce(treasure.getOwnerUuid(), message);
    }
}

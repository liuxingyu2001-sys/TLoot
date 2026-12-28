package com.tloot.listener;

import com.tloot.TLoot;
import com.tloot.util.Announcer;
import com.tloot.data.Treasure;
import com.tloot.data.TreasureManager;
import com.tloot.item.PointerItem;
import net.md_5.bungee.api.chat.TextComponent;
import com.tloot.util.TreasureBlocks;
import com.tloot.util.TreasureLabel;
import net.milkbowl.vault.economy.Economy;
import com.tloot.util.VaultPayment;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.Map;

public class TreasureListener implements Listener {

    private final TLoot plugin;

    public TreasureListener(TLoot plugin) {
        this.plugin = plugin;
    }

    private TreasureManager treasureManager() {
        return plugin.getTreasureManager();
    }

    private boolean isTreasureChest(Block block) {
        return block != null
                && block.getType() == Material.CHEST
                && treasureManager().findTreasureAtLocation(block.getLocation()) != null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockBreak(BlockBreakEvent event) {
        if (isTreasureChest(event.getBlock())) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(plugin.getMessageManager().get("prefix") + "§c这个宝藏箱子不能被破坏！");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(this::isTreasureChest);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(this::isTreasureChest);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockBurn(BlockBurnEvent event) {
        if (isTreasureChest(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockIgnite(BlockIgniteEvent event) {
        if (isTreasureChest(event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerInteract(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        EquipmentSlot hand = event.getHand() != null ? event.getHand() : EquipmentSlot.HAND;
        // 指针在主手或副手都应当可用：玩家往往主手拿武器、副手放指针
        ItemStack item = hand == EquipmentSlot.OFF_HAND
                ? player.getInventory().getItemInOffHand()
                : player.getInventory().getItemInMainHand();

        if (event.getAction() == Action.RIGHT_CLICK_BLOCK) {
            Block clickedBlock = event.getClickedBlock();
            if (clickedBlock != null && clickedBlock.getType() == Material.CHEST
                    && handleChestClick(player, clickedBlock, event)) {
                return;
            }
        }

        if ((event.getAction() == Action.RIGHT_CLICK_AIR || event.getAction() == Action.RIGHT_CLICK_BLOCK)
                && PointerItem.isPointer(item)) {
            handlePointerUse(player, item, hand, event);
        }
    }

    private void handlePointerUse(Player player, ItemStack item, EquipmentSlot hand, PlayerInteractEvent event) {
        String treasureId = PointerItem.getTreasureId(item);
        if (treasureId == null) {
            return;
        }

        Treasure treasure = treasureManager().getTreasure(treasureId);

        if (treasure == null) {
            player.sendMessage(plugin.getMessageManager().get("expire.pointer-expired"));
            clearHandItem(player, hand);
            return;
        }

        if (treasure.isExpired()) {
            player.sendMessage(plugin.getMessageManager().get("expire.treasure-expired"));
            clearHandItem(player, hand);
            try {
                treasureManager().expireTreasure(treasureId);
            } catch (RuntimeException e) {
                plugin.getLogger().severe("清理过期宝藏失败: " + e.getMessage());
            }
            return;
        }

        if (!treasure.isWorldLoaded()) {
            player.sendMessage(ChatColor.RED + "该宝藏所在世界当前不可用！");
            return;
        }

        event.setCancelled(true);
        Location treasureLoc = treasure.getLocation();

        // 跨世界时 Location#distance 会抛 IllegalArgumentException，必须判断世界是否一致。
        // 指南针本身也只能指向同一维度，跨世界时不能假装"已指向"，否则玩家会跟着乱转。
        if (!player.getWorld().equals(treasureLoc.getWorld())) {
            player.sendMessage(ChatColor.RED + "该宝藏位于其它世界: " + ChatColor.AQUA
                    + plugin.getConfigManager().getWorldDisplayName(treasure.getWorldName()));
            player.sendMessage(ChatColor.GRAY + "请先前往该世界，指南针才能指向宝藏。");
            // 让 ActionBar 的跨世界提示立即出现，而不是等下个 tick
            plugin.getPointerListener().refreshNow(player);
            return;
        }

        // 立即重新下发指南针目标（重生/切世界后目标可能已被服务端重置成出生点）
        plugin.getPointerListener().refreshNow(player);
        player.sendMessage(ChatColor.GREEN + "指针已指向「" + TreasureLabel.plain(treasure) + "」，距离 "
                + (int) Math.round(player.getLocation().distance(treasureLoc)) + " 格");
        if (treasure.isDoom() && plugin.getDoomTreasureManager() != null
                && plugin.getDoomTreasureManager().isGuarded(treasure.getId())) {
            player.sendMessage(ChatColor.DARK_RED + "⚠ 厄运守卫尚未清除（剩余 "
                    + plugin.getDoomTreasureManager().remainingGuards(treasure.getId())
                    + " 只），全部击败后宝箱才会出现。");
        }
    }

    private void clearHandItem(Player player, EquipmentSlot hand) {
        if (hand == EquipmentSlot.OFF_HAND) {
            player.getInventory().setItemInOffHand(null);
        } else {
            player.getInventory().setItemInMainHand(null);
        }
    }

    /**
     * @return true 表示事件已被本插件处理（调用方不应再继续处理）
     */
    private boolean handleChestClick(Player player, Block chestBlock, PlayerInteractEvent event) {
        Treasure treasure = treasureManager().findTreasureAtLocation(chestBlock.getLocation());
        if (treasure == null) {
            return false;
        }

        event.setCancelled(true);
        if (treasure.isExpired()) {
            player.sendMessage(ChatColor.RED + "这个宝藏已经过期了！");
            try {
                treasureManager().expireTreasure(treasure.getId());
            } catch (RuntimeException e) {
                plugin.getLogger().severe("清理过期宝藏失败: " + e.getMessage());
            }
            return true;
        }

        if (!treasure.hasParticipant(player.getUniqueId())) {
            player.sendMessage(plugin.getMessageManager().get("claim.not-your-treasure"));
            event.setCancelled(true);
            return true;
        }

        // 防止客户端作弊/跨世界交互远程领取：校验实际距离
        Location treasureLoc = treasure.getLocation();
        if (!player.getWorld().equals(treasureLoc.getWorld())
                || player.getLocation().distanceSquared(treasureLoc)
                > Math.pow(plugin.getConfigManager().getClaimDistance() + 1.0, 2)) {
            player.sendMessage(plugin.getMessageManager().get("claim.too-far"));
            event.setCancelled(true);
            return true;
        }

        event.setCancelled(true);
        treasureManager().claimTreasureAsync(treasure, player, () -> deliver(player, treasure));
        return true;
    }

    private CompletableFuture<String> deliver(Player player, Treasure treasure) {
        String treasureId = treasure.getId();
        Economy economy = plugin.getEconomy();
        int coins = treasure.getGuaranteedCoins();
        return RewardDelivery.confirmed(() -> {
            List<ItemStack> items = treasure.getItems();
            Map<Integer, ItemStack> leftovers = player.getInventory().addItem(items.toArray(new ItemStack[0]));
            for (ItemStack leftover : leftovers.values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), leftover);
            }
        }, () -> VaultPayment.onMain(plugin, economy, player, coins, true, "宝藏奖励 #" + treasureId)
                .thenApply(value -> value == VaultPayment.Result.PAID),
                treasure.getCommands(), command -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                        command.replace("{player}", player.getName())))
                .thenApply(result -> reportDelivery(player, treasure, result));
    }

    private String reportDelivery(Player player, Treasure treasure, RewardDelivery result) {
        String treasureId = treasure.getId();
        int coins = treasure.getGuaranteedCoins();
        if (result.complete()) {
            player.sendMessage(plugin.getMessageManager().get("claim.success"));
        } else {
            plugin.getLogger().severe("宝藏奖励需人工核对 #" + treasureId + " 玩家=" + player.getUniqueId()
                    + " 应发金币=" + coins + " " + result);
            player.sendMessage(ChatColor.RED + "宝藏已登记，部分奖励未确认。请联系管理员核对 #" + treasureId);
        }
        if (coins > 0 && result.coinsConfirmed()) {
            player.sendMessage(plugin.getMessageManager().get("claim.coins", "coins", String.valueOf(coins)));
        }

        // 本服公告在此发出；其它子服的公告由 Redis 的 onTreasureClaimed 回调发出
        // （不能只依赖回调：Redis 默认关闭时回调根本不会触发，公告会完全消失）
        String announcement = plugin.getMessageManager().get("prefix")
                + plugin.getMessageManager().get("broadcast.claimed",
                "claimer", player.getName(), "owner", treasure.getOwnerName());
        // 只发本服；其它子服由 Redis 同步的 onTreasureClaimed 回调各自公告一次
        Announcer.announceText(announcement);
        return result.complete() ? "DELIVERED" : result.toString();
    }
}

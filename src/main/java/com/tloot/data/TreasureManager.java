package com.tloot.data;

import com.tloot.TLoot;
import com.tloot.util.Announcer;
import com.tloot.item.PointerItem;
import com.tloot.storage.StorageBackend;
import com.tloot.sync.RedisSyncManager;
import com.tloot.util.TreasureBlocks;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.milkbowl.vault.economy.Economy;
import com.tloot.util.VaultPayment;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class TreasureManager implements RedisSyncManager.SyncCallback {

    private static final UUID SYSTEM_OWNER_UUID = com.tloot.task.AutoTreasureTask.SYSTEM_OWNER_UUID;


    private final TLoot plugin;
    private final Map<String, Treasure> treasures;
    private final Map<String, String> locationIndex;

    private final java.util.Set<String> pendingClaims = new java.util.HashSet<>();
    private final java.util.Set<UUID> joining = new java.util.HashSet<>();
    private record Ticket(UUID buyer, String treasure) {}
    private final java.util.Set<Ticket> ticketReviews = new java.util.HashSet<>();
    private StorageBackend storage;
    private RedisSyncManager syncManager;

    public TreasureManager(TLoot plugin) {
        this.plugin = plugin;
        this.treasures = new ConcurrentHashMap<>();
        this.locationIndex = new ConcurrentHashMap<>();
    }

    public StorageBackend paymentStore() {
        return storage;
    }

    public CompletableFuture<StorageBackend.Payment> reservePayment(String key, UUID attempt, UUID buyer, int amount) {
        CompletableFuture<StorageBackend.Payment> result = new CompletableFuture<>();
        try {
            storage.reserve(key, attempt, buyer, amount).whenComplete((state, error) -> {
                Runnable callback = () -> {
                    if (error != null) result.completeExceptionally(error);
                    else result.complete(state);
                };
                if (Bukkit.isPrimaryThread()) callback.run();
                else Bukkit.getScheduler().runTask(plugin, callback);
            });
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    public void setStorage(StorageBackend storage) {
        this.storage = storage;
    }

    public void setSyncManager(RedisSyncManager syncManager) {
        this.syncManager = syncManager;
    }

    // ==================== 加载与保存 ====================

    public void loadTreasures() {
        if (storage == null) {
            return;
        }

        Map<String, Treasure> loaded;
        try {
            loaded = storage.loadAll();
        } catch (Exception e) {
            throw new IllegalStateException("加载宝藏数据失败" + (storage instanceof com.tloot.storage.YamlStorage ? "，请检查 data.yml 文件格式和访问权限" : ""), e);
        }

        treasures.clear();
        locationIndex.clear();
        for (Map.Entry<String, Treasure> entry : loaded.entrySet()) {
            index(entry.getValue());
        }
        plugin.getLogger().info("已加载 " + treasures.size() + " 个宝藏");
    }

    public void saveTreasures() {
        if (storage == null) {
            return;
        }
        try {
            storage.saveAll(new ArrayList<>(treasures.values()));
        } catch (Exception e) {
            plugin.getLogger().severe("保存宝藏数据失败: " + e.getMessage());
        }
    }

    /** 写入映射并返回是否成功（ID 或位置冲突时拒绝） */
    private boolean index(Treasure treasure) {
        if (treasure == null || treasure.getId() == null) {
            return false;
        }
        treasures.put(treasure.getId(), treasure);
        locationIndex.put(treasure.getLocationKey(), treasure.getId());
        return true;
    }

    /** 从内存中移除并同步清理位置索引，返回被移除的宝藏 */
    private Treasure unindex(String id) {
        Treasure treasure = treasures.remove(id);
        if (treasure != null) {
            // 仅当索引仍指向自己时才移除，避免误删同位置的新宝藏
            locationIndex.remove(treasure.getLocationKey(), treasure.getId());
        }
        return treasure;
    }

    // ==================== 创建与移除 ====================

    public Treasure createTreasure(UUID ownerUuid, String ownerName,
                                    Location location,
                                    int guaranteedCoins,
                                    int ticketPrice,
                                    List<ItemStack> items) {
        return createTreasure(ownerUuid, ownerName, location, guaranteedCoins, ticketPrice, items, null);
    }

    public Treasure createTreasure(UUID ownerUuid, String ownerName,
                                    Location location,
                                    int guaranteedCoins,
                                    int ticketPrice,
                                    List<ItemStack> items,
                                    List<String> commands) {
        return createTreasure(ownerUuid, ownerName, location, guaranteedCoins, ticketPrice, items, commands,
                plugin.getConfigManager().getExpireTime());
    }

    public Treasure createTreasure(UUID ownerUuid, String ownerName,
                                    Location location,
                                    int guaranteedCoins,
                                    int ticketPrice,
                                    List<ItemStack> items,
                                    List<String> commands,
                                    long expireTimeMillis) {
        return createTreasure(ownerUuid, ownerName, location, guaranteedCoins, ticketPrice, items, commands,
                expireTimeMillis, false);
    }

    /**
     * @param doom 是否创建「厄运宝藏」：守卫全部被击杀后才会出现宝箱
     */
    public Treasure createTreasure(UUID ownerUuid, String ownerName,
                                    Location location,
                                    int guaranteedCoins,
                                    int ticketPrice,
                                    List<ItemStack> items,
                                    List<String> commands,
                                    long expireTimeMillis,
                                    boolean doom) {
        // 同一坐标只允许存在一个宝藏，避免旧宝藏变成无法领取的“幽灵数据”
        Treasure occupant = findTreasureAtLocation(location);
        if (occupant != null) {
            throw new IllegalStateException("该位置已存在宝藏 #" + occupant.getId());
        }

        String id = generateId();
        while (treasures.containsKey(id)) {
            id = generateId();
        }

        Treasure treasure = new Treasure(id, ownerUuid, ownerName, location,
                guaranteedCoins, ticketPrice, items, commands, expireTimeMillis,
                System.currentTimeMillis(), doom);

        index(treasure);

        if (storage != null) {
            try {
                storage.save(treasure);
            } catch (RuntimeException e) {
                unindex(id);
                throw e;
            }
        }
        if (syncManager != null) {
            try {
                syncManager.publishCreate(treasure);
            } catch (RuntimeException e) {
                plugin.getLogger().warning("宝藏 #" + id + " 已创建，但 Redis 广播失败: " + e.getMessage());
            }
        }

        return treasure;
    }

    public void removeTreasure(String id) {
        removeTreasure(id, false);
    }

    /**
     * 移除宝藏（管理员取消、创建回滚等）。
     *
     * @param announce 是否全服公告「寻宝已被取消」；创建失败回滚等内部路径不应公告
     */
    public void removeTreasure(String id, boolean announce) {
        Treasure treasure = unindex(id);
        if (storage != null) {
            try {
                storage.delete(id);
            } catch (RuntimeException e) {
                // 数据已从内存移除，落库失败只影响重启后的残留，记录后继续清理世界中的箱子
                plugin.getLogger().warning("删除宝藏 #" + id + " 的存储记录失败: " + e.getMessage());
            }
        }
        if (syncManager != null) {
            try {
                syncManager.publishRemove(id);
            } catch (RuntimeException e) {
                plugin.getLogger().warning("宝藏 #" + id + " 已移除，但 Redis 广播失败: " + e.getMessage());
            }
        }
        if (treasure != null) {
            TreasureBlocks.removeChest(treasure.getLocation());
            cancelGuards(id);
            removePointers(treasure);
            if (announce) {
                broadcastCancelled(treasure);
            }
        }
    }

    public void claimTreasure(Treasure treasure, Player player, java.util.function.Supplier<String> delivery) {
        settleTreasure(treasure, player, false, () -> CompletableFuture.completedFuture(delivery.get()));
    }

    public void claimTreasureAsync(Treasure treasure, Player player, java.util.function.Supplier<CompletableFuture<String>> delivery) {
        settleTreasure(treasure, player, false, delivery);
    }

    private void settleTreasure(Treasure treasure, Player player, boolean cancel,
                                java.util.function.Supplier<CompletableFuture<String>> delivery) {
        String id = treasure.getId();
        if (storage == null || treasures.get(id) != treasure || !pendingClaims.add(id)) {
            player.sendMessage(ChatColor.RED + "宝藏正在结算或已不可领取。");
            return;
        }
        UUID recipient = player.getUniqueId();
        String name = player.getName();
        try {
            storage.claim(treasure, recipient, cancel).whenComplete((acquired, error) -> {
                if (!plugin.isEnabled()) return; // 已提交的凭据保持 PENDING，人工核对。
                Bukkit.getScheduler().runTask(plugin, () -> {
                    pendingClaims.remove(id);
                    if (error != null) {
                        plugin.getLogger().severe("宝藏领取未确认 #" + id + " 玩家=" + recipient + " " + error);
                        if (player.isOnline()) player.sendMessage(ChatColor.RED + "领取未确认，请稍后重试。");
                        return;
                    }
                    boolean current = treasures.get(id) == treasure;
                    if (current) {
                        unindex(id);
                        try {
                            TreasureBlocks.removeChest(treasure.getLocation());
                            cancelGuards(id);
                            removePointers(treasure);
                        } catch (RuntimeException ex) {
                            plugin.getLogger().warning("清理已领取宝藏失败 #" + id + " " + ex);
                        }
                    }
                    if (!Boolean.TRUE.equals(acquired)) {
                        if (player.isOnline()) player.sendMessage(ChatColor.RED + "该宝藏已有领取记录。");
                        return;
                    }
                    if (syncManager != null && current) {
                        try {
                            if (cancel) syncManager.publishRemove(id);
                            else syncManager.publishClaim(id, name, treasure.getOwnerName());
                        } catch (RuntimeException ex) {
                            plugin.getLogger().warning("宝藏领取已提交，但 Redis 广播失败 #" + id + " " + ex);
                        }
                    }
                    if (cancel && current) {
                        try {
                            broadcastCancelled(treasure);
                        } catch (RuntimeException ex) {
                            plugin.getLogger().warning("取消宝藏公告失败 #" + id + " " + ex);
                        }
                    }
                    if (!current || Bukkit.getPlayer(recipient) != player || !player.isOnline()) {
                        plugin.getLogger().severe("宝藏领取后会话已失效，未发奖，请人工补发 #" + id + " 玩家=" + recipient);
                        try {
                            storage.recordDelivery(treasure, cancel ? "CANCEL_NOT_DELIVERED" : "NOT_DELIVERED");
                        } catch (RuntimeException ex) {
                            plugin.getLogger().severe("未能记录补发状态 #" + id + " " + ex);
                        }
                        return;
                    }
                    try {
                        var claimedStorage = storage;
                        delivery.get().thenAccept(status -> claimedStorage.recordDelivery(treasure, status))
                                .exceptionally(failure -> {
                                    plugin.getLogger().severe("宝藏结算待核对 #" + id + " 玩家=" + recipient + " " + failure);
                                    return null;
                                });
                    } catch (RuntimeException ex) {
                        plugin.getLogger().severe("宝藏发奖需人工核对 #" + id + " 玩家=" + recipient + " " + ex);
                    }
                });
            });
        } catch (RuntimeException ex) {
            pendingClaims.remove(id);
            plugin.getLogger().severe("提交宝藏领取失败 #" + id + " " + ex);
            player.sendMessage(ChatColor.RED + "领取失败，请稍后重试。");
        }
    }

    public void expireTreasure(String id) {
        if (pendingClaims.contains(id)) return;
        Treasure treasure = treasures.get(id);
        if (treasure == null) return;
        if (storage != null) {
            try {
                storage.delete(id);
            } catch (RuntimeException e) {
                plugin.getLogger().warning("删除过期宝藏 #" + id + " 的存储记录失败: " + e.getMessage());
            }
        }
        unindex(id);
        TreasureBlocks.removeChest(treasure.getLocation());
        cancelGuards(id);
        if (syncManager != null) {
            try {
                syncManager.publishExpire(id);
            } catch (RuntimeException e) {
                plugin.getLogger().warning("宝藏 #" + id + " 已过期，但 Redis 广播失败: " + e.getMessage());
            }
        }
        removePointers(treasure);
    }

    /**
     * 发起者主动取消（无人参与时）：移除宝藏并把保底金币与箱内物品原样退还。
     *
     * <p>只有「没有参与者」时才允许走到这里，所以退还不会产生刷钱空间；
     * 管理员强制移除请用 {@link #removeTreasure(String, boolean)}，不退押金。</p>
     */
    public boolean cancelForOwner(Treasure treasure, Player owner, Runnable confirmed) {
        if (treasure == null || owner == null || treasures.get(treasure.getId()) != treasure
                || !treasure.getOwnerUuid().equals(owner.getUniqueId()) || treasure.getParticipantCount() > 0) {
            return false;
        }
        // 与领奖共用同一代宝藏的唯一凭据。多个子服同时取消时，只有取得凭据的一方退还资产。
        settleTreasure(treasure, owner, true, () -> {
            int refund = Math.max(0, treasure.getGuaranteedCoins());
            return com.tloot.listener.RewardDelivery.confirmed(() -> {
                ItemStack[] items = treasure.getItems().stream().map(ItemStack::clone).toArray(ItemStack[]::new);
                if (items.length > 0) {
                    for (ItemStack leftover : owner.getInventory().addItem(items).values()) {
                        owner.getWorld().dropItemNaturally(owner.getLocation(), leftover);
                    }
                }
            }, () -> VaultPayment.onMain(plugin, plugin.getEconomy(), owner, refund, true, "宝藏取消 #" + treasure.getId())
                    .thenApply(value -> value == VaultPayment.Result.PAID),
                    List.of(), ignored -> false).thenApply(result -> {
                if (result.complete()) {
                    if (owner.isOnline()) confirmed.run();
                    return "CANCEL_RETURNED";
                }
                plugin.getLogger().severe("取消宝藏退还未确认 #" + treasure.getId()
                        + " owner=" + owner.getUniqueId() + " " + result);
                owner.sendMessage(ChatColor.RED + "寻宝已取消，退还结果待核对，请联系管理员。编号 " + treasure.getId());
                return "CANCEL_REVIEW " + result;
            });
        });
        return true;
    }

    /** 宝藏消失后清掉守卫，避免野外残留 MythicMobs 怪物 */
    private void cancelGuards(String treasureId) {
        if (plugin.getDoomTreasureManager() != null) {
            plugin.getDoomTreasureManager().cancel(treasureId);
        }
    }

    private void broadcastCancelled(Treasure treasure) {
        String announcement = plugin.getMessageManager().get("prefix")
                + plugin.getMessageManager().get("broadcast.cancelled",
                "owner", treasure.getOwnerName() == null ? "未知" : treasure.getOwnerName(),
                "world", plugin.getConfigManager().getWorldDisplayName(treasure.getWorldName()));
        Announcer.announceText(announcement);
    }

    /**
     * 回收该宝藏对应的所有指针，防止宝藏消失后玩家背包里留下永久失效的指针。
     */
    private void removePointers(Treasure treasure) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            PointerItem.removePointers(player, treasure.getId());
        }
    }

    public void addParticipant(String treasureId, UUID participantUuid) {
        Treasure treasure = treasures.get(treasureId);
        if (treasure == null) {
            return;
        }
        if (!treasure.addParticipant(participantUuid)) {
            return; // 已是参与者，无需重复落库
        }

        if (storage != null) {
            try {
                storage.save(treasure);
            } catch (RuntimeException e) {
                if (joining.contains(participantUuid)) throw e;
                plugin.getLogger().warning("保存参与者数据失败（宝藏 #" + treasureId + "）: " + e.getMessage());
            }
        }
        if (syncManager != null) {
            try {
                syncManager.publishJoin(treasureId, participantUuid);
            } catch (RuntimeException e) {
                plugin.getLogger().warning("同步参与信息失败（宝藏 #" + treasureId + "）: " + e.getMessage());
            }
        }
    }

    // ==================== 参与寻宝（命令与 GUI 共用同一套校验/扣费逻辑） ====================

    public enum JoinResult {
        /** 首次参与成功，已扣费并发放指针 */
        SUCCESS,
        /** 已经参与过，补发了一个新指针（不重复扣费） */
        REJOIN_POINTER,
        /** 已经参与过，且背包里已有该宝藏的指针 */
        ALREADY_HAS_POINTER,
        NOT_FOUND,
        EXPIRED,
        OWNER,
        NO_SPACE,
        NO_MONEY,
        CHARGE_FAILED,
        PENDING,
        REVIEW,
        REFUNDED
    }

    /**
     * 参与寻宝：校验世界/费用/背包，扣费、记录参与者、发放指针，并把门票收入结算给发起者。
     *
     * <p>命令 {@code /treasure join} 与指南针 GUI 都走这里，避免两套实现行为不一致
     * （例如一边先扣费再检查背包、另一边先检查背包）。</p>
     */
    public JoinResult joinTreasure(Player player, Treasure treasure) {
        if (treasure == null || treasures.get(treasure.getId()) != treasure || pendingClaims.contains(treasure.getId())) {
            return JoinResult.NOT_FOUND;
        }
        if (treasure.isExpired()) {
            return JoinResult.EXPIRED;
        }

        UUID uuid = player.getUniqueId();
        if (treasure.getOwnerUuid().equals(uuid)) {
            return JoinResult.OWNER;
        }

        boolean alreadyJoined = treasure.hasParticipant(uuid);
        if (!alreadyJoined) {
            Ticket ticket = new Ticket(uuid, treasure.getId());
            if (ticketReviews.contains(ticket)) return JoinResult.REVIEW;
            if (player.getInventory().firstEmpty() == -1) {
                return JoinResult.NO_SPACE;
            }

            Economy economy = plugin.getEconomy();
            if (economy == null) {
                return JoinResult.CHARGE_FAILED;
            }
            int price = Math.max(0, treasure.getTicketPrice());
            if (economy.getBalance(player) < price) {
                return JoinResult.NO_MONEY;
            }

            if (!joining.add(uuid)) return JoinResult.PENDING;
            String reference = "门票 #" + treasure.getId();
            String key = "ticket:" + treasure.getId() + ":" + treasure.getCreateTime() + ":" + uuid;
            UUID attempt = UUID.randomUUID();
            StorageBackend ledger = storage;
            var outcome = reservePayment(key, attempt, uuid, price).thenCompose(reservation -> {
                if (reservation == StorageBackend.Payment.BLOCKED)
                    return CompletableFuture.completedFuture(JoinResult.REVIEW);
                if (!player.isOnline() || plugin.getTreasureManager() != this || storage != ledger
                        || treasures.get(treasure.getId()) != treasure || treasure.isExpired() || pendingClaims.contains(treasure.getId())) {
                    if (reservation == StorageBackend.Payment.NEW) ledger.settle(key, attempt, false, null);
                    return CompletableFuture.completedFuture(JoinResult.NOT_FOUND);
                }
                if (reservation == StorageBackend.Payment.PAID || treasure.hasParticipant(uuid)) {
                    if (reservation == StorageBackend.Payment.NEW) ledger.settle(key, attempt, true, null);
                    addParticipant(treasure.getId(), uuid);
                    return CompletableFuture.completedFuture(givePointer(player, treasure, true));
                }
                return VaultPayment.onMain(plugin, economy, player, price, false, reference)
                    .thenCompose(result -> {
                        if (result == VaultPayment.Result.UNKNOWN) return CompletableFuture.completedFuture(JoinResult.REVIEW);
                        if (result != VaultPayment.Result.PAID) {
                            ledger.settle(key, attempt, false, null);
                            return CompletableFuture.completedFuture(JoinResult.CHARGE_FAILED);
                        }
                        if (!player.isOnline() || plugin.getTreasureManager() != this
                                || treasures.get(treasure.getId()) != treasure || pendingClaims.contains(treasure.getId())
                                || treasure.isExpired() || treasure.hasParticipant(uuid)
                                || player.getInventory().firstEmpty() == -1) {
                            return VaultPayment.onMain(plugin, economy, player, price, true, reference + " 退票")
                                    .thenApply(refund -> {
                                        if (refund != VaultPayment.Result.PAID) return JoinResult.REVIEW;
                                        ledger.settle(key, attempt, false, null);
                                        return JoinResult.REFUNDED;
                                    });
                        }
                        addParticipant(treasure.getId(), uuid);
                        ledger.settle(key, attempt, true, null);
                        payOwnerIncome(treasure, player.getName(), price);
                        return CompletableFuture.completedFuture(givePointer(player, treasure, false));
                    });
            }).handle((status, error) -> {
                        if (error != null) ticketReviews.add(ticket);
                        joining.remove(uuid);
                        if (error == null) return status;
                        plugin.getLogger().severe("门票结算异常，请核账 " + reference + " 玩家=" + uuid + " " + error);
                        return JoinResult.REVIEW;
                    });
            JoinResult immediate = outcome.getNow(JoinResult.PENDING);
            if (immediate == JoinResult.PENDING) {
                outcome.thenAccept(status -> {
                    if (!player.isOnline()) return;
                    switch (status) {
                        case SUCCESS -> player.sendMessage(plugin.getMessageManager().get("join.success"));
                        case REFUNDED -> player.sendMessage("§e参与条件已变化，门票已退回。");
                        case CHARGE_FAILED -> player.sendMessage("§c门票扣款失败，未参与寻宝。");
                        default -> player.sendMessage("§c寻宝交易待核账，请联系管理员。");
                    }
                });
            }
            return immediate;
        }
        return givePointer(player, treasure, true);
    }

    private JoinResult givePointer(Player player, Treasure treasure, boolean alreadyJoined) {
        boolean hasPointer = hasPointer(player, treasure.getId());
        if (hasPointer) {
            return alreadyJoined ? JoinResult.ALREADY_HAS_POINTER : JoinResult.SUCCESS;
        }

        if (player.getInventory().firstEmpty() == -1) {
            // 首次参与已在扣费前检查过背包，这里只可能是老参与者背包已满
            return JoinResult.NO_SPACE;
        }
        for (ItemStack leftover : player.getInventory()
                .addItem(PointerItem.createPointer(treasure)).values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), leftover);
        }
        return alreadyJoined ? JoinResult.REJOIN_POINTER : JoinResult.SUCCESS;
    }

    private boolean hasPointer(Player player, String treasureId) {
        for (ItemStack item : player.getInventory().getContents()) {
            String id = PointerItem.getTreasureId(item);
            if (id != null && id.equals(treasureId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 门票收入结算给发起者：发起者已预先支付保底金币作为奖励，
     * 门票是发起者的收益，否则「发起寻宝」只会亏钱，没人愿意发起。
     * 系统宝藏没有发起者，门票作为系统回收（防止无限刷金币）。
     */
    private void payOwnerIncome(Treasure treasure, String payerName, int price) {
        if (price <= 0 || SYSTEM_OWNER_UUID.equals(treasure.getOwnerUuid())) {
            return;
        }
        if (!plugin.getConfigManager().isOwnerIncomeEnabled()) {
            return;
        }

        Economy economy = plugin.getEconomy();
        if (economy == null) {
            plugin.getLogger().severe("门票收入未发放，经济服务已变更，请核账 #" + treasure.getId()
                    + " 发起者=" + treasure.getOwnerUuid() + " 金额=" + price);
            return;
        }
        try {
            OfflinePlayer owner = Bukkit.getOfflinePlayer(treasure.getOwnerUuid());
            VaultPayment.onMain(plugin, economy, owner, price, true, "门票收入 #" + treasure.getId())
                    .thenAccept(result -> {
                        if (result != VaultPayment.Result.PAID) return;
                        Player online = owner.getPlayer();
                        if (online != null) {
                            online.sendMessage(plugin.getMessageManager().get("join.owner-income",
                                    "player", payerName, "amount", String.valueOf(price)));
                        }
                    });
        } catch (RuntimeException e) {
            plugin.getLogger().warning("结算门票收入时出错（宝藏 #" + treasure.getId() + "）: " + e.getMessage());
        }
    }

    // ==================== Redis 同步回调（来自其他服务器） ====================

    @Override
    public void onTreasureCreated(Treasure treasure) {
        if (treasure == null) {
            return;
        }

        Treasure occupant = findTreasureAtLocation(treasure.getLocation());
        if (occupant != null && !occupant.getId().equals(treasure.getId())) {
            plugin.getLogger().warning("忽略来自其他服务器的宝藏 #" + treasure.getId()
                    + "：位置已被 #" + occupant.getId() + " 占用");
            return;
        }

        index(treasure);

        String worldDisplayName = plugin.getConfigManager().getWorldDisplayName(treasure.getWorldName());
        boolean isSystem = SYSTEM_OWNER_UUID.equals(treasure.getOwnerUuid());
        // 厄运宝藏要用专属文案，否则其它子服会收到一条「普通系统寻宝」的公告
        boolean isDoom = treasure.isDoom() && plugin.getConfigManager().isDoomTreasureEnabled();
        String messageKey = isDoom
                ? "broadcast.doom-created"
                : (isSystem ? "broadcast.system-created" : "broadcast.player-created");

        String body = plugin.getMessageManager().get(messageKey,
                "owner", treasure.getOwnerName() == null ? "" : treasure.getOwnerName(),
                "coins", String.valueOf(treasure.getGuaranteedCoins()),
                "price", String.valueOf(treasure.getTicketPrice()),
                "world", worldDisplayName);

        TextComponent message = new TextComponent(plugin.getMessageManager().get("prefix") + body);
        message.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/treasure join " + treasure.getId()));
        message.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                new ComponentBuilder(plugin.getMessageManager().get(
                        isDoom ? "broadcast.hover-join-doom"
                                : (isSystem ? "broadcast.hover-join-system" : "broadcast.hover-join"))).create()));

        // 只发本服；跨服由 Redis 同步的 onTreasureCreated 回调在各子服各公告一次
        Announcer.announce(isSystem ? null : treasure.getOwnerUuid(), message);
    }

    @Override
    public void onTreasureRemoved(String treasureId) {
        Treasure treasure = unindex(treasureId);
        if (treasure != null) {
            TreasureBlocks.removeChest(treasure.getLocation());
            cancelGuards(treasureId);
            removePointers(treasure);
            broadcastCancelled(treasure);
        }
    }

    @Override
    public void onTreasureClaimed(String treasureId, String claimerName, String ownerName) {
        Treasure treasure = unindex(treasureId);
        if (treasure != null) {
            // 其他子服完成领取后，本服可能还留着同一个箱子，必须一并移除，否则会残留可被拾取的宝箱
            TreasureBlocks.removeChest(treasure.getLocation());
            cancelGuards(treasureId);
            removePointers(treasure);
        }

        String announcement = plugin.getMessageManager().get("prefix")
                + plugin.getMessageManager().get("broadcast.claimed", "claimer", claimerName, "owner", ownerName);
        Announcer.announceText(announcement);
    }

    @Override
    public void onTreasureExpired(String treasureId) {
        Treasure treasure = unindex(treasureId);
        if (treasure == null) {
            return;
        }

        TreasureBlocks.removeChest(treasure.getLocation());
        cancelGuards(treasureId);
        removePointers(treasure);

        Player owner = Bukkit.getPlayer(treasure.getOwnerUuid());
        if (owner != null) {
            owner.sendMessage(ChatColor.RED + "你的宝藏已过期！");
        }
        for (UUID participantUuid : treasure.participantsView()) {
            Player participant = Bukkit.getPlayer(participantUuid);
            if (participant != null) {
                participant.sendMessage(ChatColor.RED + "你参与的宝藏已过期！");
            }
        }
    }

    @Override
    public void onPlayerJoined(String treasureId, UUID participantUuid) {
        Treasure treasure = treasures.get(treasureId);
        if (treasure != null) {
            treasure.addParticipant(participantUuid);
        }
    }

    // ==================== 查询方法 ====================

    public Treasure findTreasureAtLocation(Location location) {
        String key = Treasure.locationKeyOf(location);
        if (key == null) {
            return null;
        }
        String id = locationIndex.get(key);
        return id != null ? treasures.get(id) : null;
    }

    public Treasure getTreasure(String id) {
        return id == null ? null : treasures.get(id);
    }

    public List<Treasure> getAllTreasures() {
        return new ArrayList<>(treasures.values());
    }

    /** 只读视图，供高频遍历（粒子任务、统计）使用，避免复制集合 */
    public Collection<Treasure> treasuresView() {
        return java.util.Collections.unmodifiableCollection(treasures.values());
    }

    public List<Treasure> getAvailableTreasures(UUID playerUuid) {
        List<Treasure> available = new ArrayList<>();
        for (Treasure treasure : treasures.values()) {
            if (!treasure.isExpired() && !treasure.getOwnerUuid().equals(playerUuid)) {
                available.add(treasure);
            }
        }
        // 新发起的排在前面（列表按创建时间倒序），方便玩家优先看到最新活动
        available.sort(Comparator.comparingLong(Treasure::getCreateTime).reversed());
        return available;
    }

    public List<Treasure> getTreasuresByOwner(UUID ownerUuid) {
        List<Treasure> owned = new ArrayList<>();
        for (Treasure treasure : treasures.values()) {
            if (treasure.getOwnerUuid().equals(ownerUuid) && !treasure.isExpired()) {
                owned.add(treasure);
            }
        }
        owned.sort(Comparator.comparingLong(Treasure::getCreateTime).reversed());
        return owned;
    }

    public List<Treasure> getTreasuresByParticipant(UUID participantUuid) {
        List<Treasure> participating = new ArrayList<>();
        for (Treasure treasure : treasures.values()) {
            if (treasure.hasParticipant(participantUuid) && !treasure.isExpired()) {
                participating.add(treasure);
            }
        }
        participating.sort(Comparator.comparingLong(Treasure::getCreateTime).reversed());
        return participating;
    }

    public int countSystemTreasures() {
        int count = 0;
        for (Treasure treasure : treasures.values()) {
            if (SYSTEM_OWNER_UUID.equals(treasure.getOwnerUuid()) && !treasure.isExpired()) {
                count++;
            }
        }
        return count;
    }

    // ==================== 过期清理 ====================

    public void cleanupExpiredTreasures() {
        List<Treasure> expired = new ArrayList<>();
        for (Treasure treasure : treasures.values()) {
            if (treasure.isExpired()) {
                expired.add(treasure);
            }
        }

        for (Treasure treasure : expired) {
            try {
                expireTreasure(treasure.getId());
            } catch (RuntimeException e) {
                plugin.getLogger().severe("清理过期宝藏 #" + treasure.getId() + " 失败: " + e.getMessage());
            }
        }
    }

    private String generateId() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }
}

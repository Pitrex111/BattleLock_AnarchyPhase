package com.jellypudding.battleLock.managers;

import com.jellypudding.battleLock.BattleLock;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class CombatLogManager {

    private final BattleLock plugin;
    private final CombatManager combatManager;
    private final DataManager dataManager;
    private final Map<UUID, Mannequin> combatLogNPCs;
    private final Map<Integer, UUID> entityPlayerMap;
    private final Map<UUID, ItemStack[]> playerInventories;
    private final Map<UUID, Boolean> processingNPCDeath;
    private final Map<UUID, ScheduledTask> scheduledTasks; 
    private final Map<UUID, Location> npcLocations;
    private final int logoutDespawnTime;
    private final NamespacedKey combatLogKey;

    public CombatLogManager(BattleLock plugin, CombatManager combatManager, DataManager dataManager) {
        this.plugin = plugin;
        this.combatManager = combatManager;
        this.dataManager = dataManager;
        this.combatLogNPCs = new ConcurrentHashMap<>();
        this.entityPlayerMap = new ConcurrentHashMap<>();
        this.playerInventories = new ConcurrentHashMap<>();
        this.processingNPCDeath = new ConcurrentHashMap<>();
        this.scheduledTasks = new ConcurrentHashMap<>();
        this.npcLocations = new ConcurrentHashMap<>();
        this.logoutDespawnTime = plugin.getConfig().getInt("combat-log-despawn-time", 30) * 20; 
        this.combatLogKey = new NamespacedKey(plugin, "combat_log_player_id");
    }

    private ItemStack addVanishing(ItemStack item) {
        if (item == null) return new ItemStack(Material.AIR);
        ItemStack ret = item.clone();
        if (ret.hasItemMeta()) {
            ItemMeta meta = ret.getItemMeta();
            meta.addEnchant(Enchantment.VANISHING_CURSE, 1, true);
            ret.setItemMeta(meta);
        }
        return ret;
    }

    public void createCombatLogNPC(Player player) {
        UUID playerId = player.getUniqueId();

        if (combatLogNPCs.containsKey(playerId)) {
            return;
        }

        ScheduledTask existingTask = scheduledTasks.remove(playerId);
        if (existingTask != null) {
            existingTask.cancel();
        }

        Location location = player.getLocation();
        
        // Deep clone inventory contents to avoid mutating active player items
        ItemStack[] rawContents = player.getInventory().getContents();
        ItemStack[] clonedInventory = new ItemStack[rawContents.length];
        for (int i = 0; i < rawContents.length; i++) {
            clonedInventory[i] = (rawContents[i] != null) ? rawContents[i].clone() : null;
        }
        playerInventories.put(playerId, clonedInventory);

        // Spawn entity on the location's region thread
        Mannequin npc = (Mannequin) location.getWorld().spawnEntity(location, EntityType.MANNEQUIN);

        npc.setProfile(ResolvableProfile.resolvableProfile(player.getPlayerProfile()));
        npc.customName(player.displayName());
        npc.setCustomNameVisible(true);
        npc.setInvulnerable(false);
        npc.setHealth(Math.min(player.getHealth(), 20.0));
        npc.getEquipment().setItemInMainHand(addVanishing(player.getEquipment().getItemInMainHand()));
        npc.getEquipment().setItemInOffHand(addVanishing(player.getEquipment().getItemInOffHand()));
        npc.getEquipment().setHelmet(addVanishing(player.getEquipment().getHelmet()));
        npc.getEquipment().setChestplate(addVanishing(player.getEquipment().getChestplate()));
        npc.getEquipment().setLeggings(addVanishing(player.getEquipment().getLeggings()));
        npc.getEquipment().setBoots(addVanishing(player.getEquipment().getBoots()));
        npc.getPersistentDataContainer().set(combatLogKey, PersistentDataType.STRING, playerId.toString());

        combatLogNPCs.put(playerId, npc);
        entityPlayerMap.put(npc.getEntityId(), playerId);
        npcLocations.put(playerId, location);

        // Schedule despawn on the region thread of the location
        ScheduledTask task = Bukkit.getRegionScheduler().runDelayed(plugin, location, scheduledTask -> {
            removeCombatLogNPC(playerId, false, null);
        }, logoutDespawnTime);
        
        scheduledTasks.put(playerId, task);

        plugin.getLogger().info(player.getName() + " logged out during combat! Created NPC at " +
                location.getBlockX() + ", " + location.getBlockY() + ", " + location.getBlockZ());
    }

    public void removeCombatLogNPC(UUID playerId, boolean died, String killerName) {
        if (!combatLogNPCs.containsKey(playerId)) {
            return;
        }

        ScheduledTask task = scheduledTasks.remove(playerId);
        if (task != null) {
            task.cancel();
        }

        Mannequin npc = combatLogNPCs.remove(playerId);
        int entityId = npc != null ? npc.getEntityId() : -1;

        // Retrieve and remove state immediately to prevent async race conditions
        ItemStack[] itemsToDrop = playerInventories.remove(playerId);
        Location dropLocation = (npc != null && npc.isValid()) ? npc.getLocation() : npcLocations.remove(playerId);

        if (died && itemsToDrop != null && dropLocation != null) {
            // Safely pass captured local array reference to Folia's region scheduler
            Bukkit.getRegionScheduler().run(plugin, dropLocation, t -> {
                for (ItemStack item : itemsToDrop) {
                    if (item != null && item.getType() != Material.AIR) {
                        dropLocation.getWorld().dropItemNaturally(dropLocation, item);
                    }
                }
            });

            dataManager.markNpcKilled(playerId);
        }

        if (npc != null && npc.isValid()) {
            npc.getScheduler().run(plugin, entityTask -> npc.remove(), null);
        }

        if (entityId != -1) {
            entityPlayerMap.remove(entityId);
        }
        processingNPCDeath.remove(playerId);
        npcLocations.remove(playerId);

        String playerName = Bukkit.getOfflinePlayer(playerId).getName();
        plugin.getLogger().info(playerName + "'s combat log NPC has been " + (died ? "killed" : "despawned"));
    }

    public void handlePlayerReturn(Player player) {
        UUID playerId = player.getUniqueId();

        if (combatLogNPCs.containsKey(playerId)) {
            // Capture inventory before removing the NPC to verify live state
            ItemStack[] storedInventory = playerInventories.get(playerId);
            boolean wasKilled = (storedInventory == null);

            removeCombatLogNPC(playerId, false, null);

            if (wasKilled) {
                player.getInventory().clear();
                player.setHealth(0.0);
                combatManager.untagPlayer(player);
                
                player.getScheduler().runDelayed(plugin, t -> {
                    player.sendMessage(Component.text("Your combat log NPC was killed while you were offline. You have lost your items.", NamedTextColor.RED));
                }, null, 20L);
                
                plugin.getLogger().info(player.getName() + " lost items due to a killed combat log NPC.");
            } else {
                player.getInventory().clear();
                player.getInventory().setContents(storedInventory);

                if (combatManager.isPlayerTagged(player)) {
                    int timeRemaining = combatManager.getTimeUntilTagExpires(player);
                    player.sendMessage(Component.text("Your combat log NPC has been removed. You are still in combat for " + timeRemaining + " more seconds.", NamedTextColor.RED));
                } else {
                    player.sendMessage(Component.text("Your combat log NPC has been removed. You are no longer in combat and may log out safely.", NamedTextColor.GREEN));
                }
            }
            return;
        }

        if (dataManager.wasNpcKilled(playerId)) {
            player.getInventory().clear();
            player.setHealth(0.0);
            combatManager.untagPlayer(player);
            
            player.getScheduler().runDelayed(plugin, t -> {
                player.sendMessage(Component.text("Your combat log NPC was killed while you were offline. You have lost your items.", NamedTextColor.RED));
            }, null, 20L);

            dataManager.removeKilledNpcRecord(playerId);
            plugin.getLogger().info(player.getName() + " lost items due to a killed combat log NPC (previous session).");
        }
    }

    public void handleNPCDeath(int entityId, String killerName) {
        if (!entityPlayerMap.containsKey(entityId)) {
            return;
        }

        UUID playerId = entityPlayerMap.get(entityId);

        if (processingNPCDeath.putIfAbsent(playerId, true) != null) {
            return;
        }

        removeCombatLogNPC(playerId, true, killerName);
    }

    public void removeAllCombatLogs() {
        for (ScheduledTask task : scheduledTasks.values()) {
            task.cancel();
        }

        for (UUID playerId : new HashMap<>(combatLogNPCs).keySet()) {
            removeCombatLogNPC(playerId, false, null);
        }

        scheduledTasks.clear();
        npcLocations.clear();
    }

    public boolean hasCombatLogNPC(UUID playerId) {
        return combatLogNPCs.containsKey(playerId);
    }

    public boolean isCombatLogNPC(int entityId) {
        return entityPlayerMap.containsKey(entityId);
    }

    public NamespacedKey getCombatLogKey() {
        return combatLogKey;
    }
}
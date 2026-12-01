package com.example.breachswap;

import org.bukkit.Bukkit;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class BreachSwapPlugin extends JavaPlugin implements Listener, TabCompleter {

    private record PendingHit(LivingEntity target, double baseDamage, int tick) {}

    private final Map<UUID, PendingHit> recentHits = new HashMap<>();
    // Players whose bonus hit is being applied right now (prevents re-triggering)
    private final Set<UUID> applyingBonus = new HashSet<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Bukkit.getPluginManager().registerEvents(this, this);
        var cmd = getCommand("breachwindow");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
    }

    private boolean isAllowedPlayer(Player player) {
        String allowed = getConfig().getString("allowed-player", ".CreemBoo");
        return allowed != null && player.getName().equalsIgnoreCase(allowed.trim());
    }

    private int getClampedWindowTicks() {
        int raw = getConfig().getInt("swap-window-ticks", 50);
        return Math.max(1, Math.min(60, raw));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        recentHits.remove(id);
        applyingBonus.remove(id);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player player)) return;
        if (applyingBonus.contains(player.getUniqueId())) return;
        if (!isAllowedPlayer(player)) return;
        if (!(event.getEntity() instanceof LivingEntity target)) return;

        ItemStack weapon = player.getInventory().getItemInMainHand();
        String typeName = weapon.getType().name();

        // Track melee hits from swords or axes
        if (!typeName.endsWith("_SWORD") && !typeName.endsWith("_AXE")) return;

        recentHits.put(player.getUniqueId(), new PendingHit(
                target,
                event.getDamage(),
                Bukkit.getCurrentTick()
        ));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHotbarSwap(PlayerItemHeldEvent event) {
        Player player = event.getPlayer();
        if (!isAllowedPlayer(player)) return;

        PendingHit hit = recentHits.remove(player.getUniqueId());
        if (hit == null) return;

        int maxTicks = getClampedWindowTicks();
        int elapsed = Bukkit.getCurrentTick() - hit.tick();
        if (elapsed < 0 || elapsed > maxTicks) return;

        ItemStack newItem = player.getInventory().getItem(event.getNewSlot());
        if (newItem == null || !newItem.getType().name().equals("MACE")) return;

        int breachLevel = newItem.getEnchantmentLevel(Enchantment.BREACH);
        if (breachLevel <= 0) return;

        LivingEntity target = hit.target();
        if (!target.isValid() || target.isDead()) return;

        applyBreachBonus(player, target, hit.baseDamage(), breachLevel);
    }

    private void applyBreachBonus(Player attacker, LivingEntity target, double baseDamage, int breachLevel) {
        if (baseDamage <= 0) return;

        AttributeInstance armorAttr = target.getAttribute(Attribute.ARMOR);
        AttributeInstance toughnessAttr = target.getAttribute(Attribute.ARMOR_TOUGHNESS);

        double armor = armorAttr != null ? armorAttr.getValue() : 0.0;
        double toughness = toughnessAttr != null ? toughnessAttr.getValue() : 0.0;
        if (armor <= 0) return;

        double normalDamage = calcArmorDamage(baseDamage, armor, toughness);

        // Breach reduces armor effectiveness by 15% per level
        double effectiveness = Math.max(0.0, 1.0 - (0.15 * breachLevel));
        double breachedDamage = calcArmorDamage(baseDamage, armor * effectiveness, toughness);

        double bonusDamage = breachedDamage - normalDamage;
        if (bonusDamage <= 0.05) return;

        // damage() applies armor again, so scale up to land the intended post-armor bonus
        double armorFactor = normalDamage / baseDamage;
        if (armorFactor <= 0) return;
        double rawBonus = bonusDamage / armorFactor;

        UUID id = attacker.getUniqueId();
        applyingBonus.add(id);
        try {
            int previousNoDamageTicks = target.getNoDamageTicks();
            target.setNoDamageTicks(0);
            target.damage(rawBonus, attacker);
            target.setNoDamageTicks(previousNoDamageTicks);
        } finally {
            applyingBonus.remove(id);
        }

        if (getConfig().getBoolean("feedback-effects", true)) {
            target.getWorld().spawnParticle(Particle.CRIT, target.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0.1);
            attacker.playSound(attacker.getLocation(), Sound.ITEM_MACE_SMASH_GROUND, 0.6f, 1.4f);
        }
    }

    private double calcArmorDamage(double damage, double armor, double toughness) {
        double defensePoints = Math.max(armor / 5.0, armor - (4.0 * damage) / (toughness + 8.0));
        double reduction = Math.min(20.0, defensePoints) / 25.0;
        return damage * (1.0 - reduction);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1) {
            try {
                int ticks = Integer.parseInt(args[0]);
                if (ticks < 1 || ticks > 60) {
                    sender.sendMessage("§cPlease enter a tick value between 1 and 60.");
                    return true;
                }
                getConfig().set("swap-window-ticks", ticks);
                saveConfig();
                sender.sendMessage("§aBreach swap window set to §f" + ticks + " ticks §7(" + (ticks * 50) + "ms)§a.");
            } catch (NumberFormatException e) {
                sender.sendMessage("§cUsage: /breachwindow <1-60> or /breachwindow player <username>");
            }
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("player")) {
            getConfig().set("allowed-player", args[1]);
            saveConfig();
            sender.sendMessage("§aAllowed breach swap player set to §f" + args[1] + "§a.");
            return true;
        }

        sender.sendMessage("§eUsage: /breachwindow <1-60> | /breachwindow player <username>");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return List.of("5", "10", "20", "40", "50", "60", "player");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("player")) {
            return List.of(".CreemBoo");
        }
        return List.of();
    }
}

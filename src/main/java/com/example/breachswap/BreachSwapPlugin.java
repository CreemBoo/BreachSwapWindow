package com.example.breachswap;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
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
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class BreachSwapPlugin extends JavaPlugin implements Listener, TabCompleter {

    private record PendingHit(LivingEntity target, double baseDamage, int tick) {}
    private record ReachHit(LivingEntity target, double spearDamage, int tick) {}

    private final Map<UUID, PendingHit> recentHits = new HashMap<>();
    private final Map<UUID, ReachHit> reachHits = new HashMap<>();
    // Players whose extra damage is being applied right now (prevents re-triggering)
    private final Set<UUID> applyingBonus = new HashSet<>();
    // Highest Y reached since last touching the ground (survives wind charge launches)
    private final Map<UUID, Double> peakY = new HashMap<>();
    // Last real fall seen in the air: {blocks fallen, tick}. Covers late-registered hits/swaps.
    private final Map<UUID, double[]> fallMemory = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Bukkit.getPluginManager().registerEvents(this, this);
        var cmd = getCommand("breachwindow");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        Bukkit.getScheduler().runTaskTimer(this, this::trackFall, 1L, 1L);
    }

    private boolean isAllowedPlayer(Player player) {
        String allowed = getConfig().getString("allowed-player", ".CreemBoo");
        return allowed != null && player.getName().equalsIgnoreCase(allowed.trim());
    }

    private int getClampedWindowTicks() {
        int raw = getConfig().getInt("swap-window-ticks", 50);
        return Math.max(1, Math.min(60, raw));
    }

    private int getReachWindowTicks() {
        int raw = getConfig().getInt("reach-window-ticks", 40);
        return Math.max(1, Math.min(100, raw));
    }

    private boolean debug() {
        return getConfig().getBoolean("debug", false);
    }

    /** Looks an enchantment up by its vanilla key so a renamed constant can't break the build. */
    private int enchantLevel(ItemStack item, String key) {
        if (item == null) return 0;
        Enchantment ench = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(key));
        return ench == null ? 0 : item.getEnchantmentLevel(ench);
    }

    // ---------- Fall tracking (wind charges, Bedrock/Geyser, laggy registration) ----------

    private void trackFall() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!isAllowedPlayer(player)) continue;

            UUID id = player.getUniqueId();
            double y = player.getLocation().getY();

            if (onSolidGround(player) || player.isInWater() || player.isClimbing()
                    || player.isFlying() || player.isGliding()) {
                peakY.put(id, y);
            } else {
                double peak = Math.max(peakY.getOrDefault(id, y), y);
                peakY.put(id, peak);
                double fall = peak - y;
                if (fall > 1.5) {
                    fallMemory.put(id, new double[]{fall, Bukkit.getCurrentTick()});
                }
            }
        }
    }

    /** Checks for a solid block just under the player's feet (doesn't trust the client's ground flag). */
    private boolean onSolidGround(Player player) {
        Location below = player.getLocation().clone().subtract(0, 0.1, 0);
        return below.getBlock().getType().isSolid();
    }

    /** Blocks fallen: the largest of the server counter, our peak tracking, and the recent fall memory. */
    private double fallDistance(Player player) {
        UUID id = player.getUniqueId();
        double currentY = player.getLocation().getY();
        double peak = peakY.getOrDefault(id, currentY);
        double tracked = Math.max(0.0, peak - currentY);

        double remembered = 0.0;
        double[] mem = fallMemory.get(id);
        if (mem != null) {
            int age = Bukkit.getCurrentTick() - (int) mem[1];
            if (age <= getConfig().getInt("fall-memory-ticks", 10)) {
                remembered = mem[0];
            }
        }
        return Math.max(player.getFallDistance(), Math.max(tracked, remembered));
    }

    private void resetFall(Player player) {
        UUID id = player.getUniqueId();
        player.setFallDistance(0f);
        peakY.put(id, player.getLocation().getY());
        fallMemory.remove(id);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        recentHits.remove(id);
        reachHits.remove(id);
        applyingBonus.remove(id);
        peakY.remove(id);
        fallMemory.remove(id);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player player)) return;
        if (applyingBonus.contains(player.getUniqueId())) return;
        if (!isAllowedPlayer(player)) return;
        if (!(event.getEntity() instanceof LivingEntity target)) return;

        ItemStack weapon = player.getInventory().getItemInMainHand();
        String typeName = weapon.getType().name();
        UUID id = player.getUniqueId();

        // Spear: track long-range hits for the reach swap, and ignore Lunge's dash
        if (typeName.endsWith("_SPEAR")) {
            if (!getConfig().getBoolean("reach-swap-enabled", true)) return;

            if (getConfig().getBoolean("reach-ignore-lunge", true) && enchantLevel(weapon, "lunge") > 0) {
                cancelLunge(player);
            }

            double minDistance = getConfig().getDouble("reach-min-distance", 3.5);
            double distance = player.getLocation().distance(target.getLocation());
            if (debug()) {
                player.sendMessage("§7[BreachSwap] spear hit, distance=" + String.format("%.1f", distance)
                        + " (needs " + minDistance + ")");
            }
            if (distance >= minDistance) {
                reachHits.put(id, new ReachHit(target, event.getDamage(), Bukkit.getCurrentTick()));
            }
            return;
        }

        // Sword hits and axe hits are tracked for the mace swap
        if (!typeName.endsWith("_SWORD") && !typeName.endsWith("_AXE")) return;

        // Sword hit disables a blocking shield no matter what
        if (typeName.endsWith("_SWORD")
                && getConfig().getBoolean("shield-disable-enabled", true)
                && target instanceof Player victim
                && victim.isBlocking()) {
            victim.setCooldown(Material.SHIELD, Math.max(1, getConfig().getInt("shield-disable-ticks", 100)));
            victim.clearActiveItem();
            victim.getWorld().playSound(victim.getLocation(), Sound.ITEM_SHIELD_BREAK, 1.0f, 1.0f);
        }

        recentHits.put(id, new PendingHit(target, event.getDamage(), Bukkit.getCurrentTick()));
        if (debug()) {
            player.sendMessage("§7[BreachSwap] melee hit tracked, base damage="
                    + String.format("%.1f", event.getDamage()));
        }
    }

    /** Wipes Lunge's forward dash by zeroing horizontal speed for a few ticks after the hit. */
    private void cancelLunge(Player player) {
        for (int delay = 1; delay <= 3; delay++) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!player.isOnline()) return;
                Vector v = player.getVelocity();
                player.setVelocity(new Vector(0, v.getY(), 0));
            }, delay);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHotbarSwap(PlayerItemHeldEvent event) {
        Player player = event.getPlayer();
        if (!isAllowedPlayer(player)) return;

        UUID id = player.getUniqueId();
        int now = Bukkit.getCurrentTick();

        PendingHit hit = recentHits.remove(id);
        ReachHit reach = reachHits.get(id);

        ItemStack newItem = player.getInventory().getItem(event.getNewSlot());
        if (newItem == null) return;

        String newType = newItem.getType().name();
        boolean isMace = newType.equals("MACE");
        boolean isSword = newType.endsWith("_SWORD");

        if (isMace && debug()) {
            player.sendMessage("§7[BreachSwap] swapped to mace: melee hit tracked=" + (hit != null)
                    + (hit != null ? ", ticks since hit=" + (now - hit.tick()) : "")
                    + ", reach hit tracked=" + (reach != null));
        }

        // Sword/axe hit -> swap to mace: breach + density + wind burst
        if (hit != null && isMace) {
            int elapsed = now - hit.tick();
            if (elapsed >= 0 && elapsed <= getClampedWindowTicks()) {
                applyMaceSwap(player, hit.target(), hit.baseDamage(), newItem);
            } else if (debug()) {
                player.sendMessage("§7[BreachSwap] too slow: " + elapsed + " ticks (max "
                        + getClampedWindowTicks() + ")");
            }
        }

        // Spear reach hit -> swap to sword or mace: take that weapon's damage
        if (reach != null && (isMace || isSword)) {
            int elapsed = now - reach.tick();
            if (elapsed >= 0 && elapsed <= getReachWindowTicks()) {
                reachHits.remove(id);
                applyReachSwap(player, reach, newItem, isMace);
            } else if (elapsed > getReachWindowTicks()) {
                reachHits.remove(id);
            }
        }
    }

    private void applyMaceSwap(Player attacker, LivingEntity target, double baseDamage, ItemStack mace) {
        if (!target.isValid() || target.isDead()) return;

        double fall = fallDistance(attacker);
        int breachLevel = enchantLevel(mace, "breach");
        int densityLevel = enchantLevel(mace, "density");

        double maceDamage = weaponDamage(attacker, mace, true);
        double effectiveBase = baseDamage;
        double total = 0.0;

        // Density mace: deal the mace's full smash damage (fall bonus + density) minus the sword hit
        if (densityLevel > 0 && getConfig().getBoolean("density-swap-enabled", true)) {
            total += Math.max(0.0, maceDamage - baseDamage);
            effectiveBase = Math.max(baseDamage, maceDamage);
        }

        if (breachLevel > 0) {
            total += breachRawBonus(target, effectiveBase, breachLevel);
        }

        if (debug()) {
            attacker.sendMessage("§7[BreachSwap] fall=" + String.format("%.1f", fall)
                    + " density=" + densityLevel + " breach=" + breachLevel
                    + " mace dmg=" + String.format("%.1f", maceDamage)
                    + " extra=" + String.format("%.1f", total));
        }

        if (total > 0.05) {
            dealExtra(attacker, target, total);
        }

        windBurst(attacker, mace);
    }

    private void applyReachSwap(Player attacker, ReachHit reach, ItemStack newItem, boolean isMace) {
        LivingEntity target = reach.target();
        if (!target.isValid() || target.isDead()) return;

        double weaponDamage = weaponDamage(attacker, newItem, isMace);
        double total = weaponDamage - reach.spearDamage();

        if (isMace) {
            int breachLevel = enchantLevel(newItem, "breach");
            if (breachLevel > 0) {
                total += breachRawBonus(target, weaponDamage, breachLevel);
            }
        }

        if (debug()) {
            attacker.sendMessage("§7[BreachSwap] reach swap: weapon dmg=" + String.format("%.1f", weaponDamage)
                    + " spear dmg=" + String.format("%.1f", reach.spearDamage())
                    + " extra=" + String.format("%.1f", total));
        }

        if (total > 0.05) {
            dealExtra(attacker, target, total);
        }

        if (isMace) {
            windBurst(attacker, newItem);
        }
    }

    /** Launches the player upward based on the mace's Wind Burst level. */
    private void windBurst(Player player, ItemStack mace) {
        if (!getConfig().getBoolean("windburst-enabled", true)) return;
        int level = enchantLevel(mace, "wind_burst");
        if (level <= 0) return;

        double boost = getConfig().getDouble("windburst-base", 0.9)
                + getConfig().getDouble("windburst-per-level", 0.3) * level;

        Vector v = player.getVelocity();
        player.setVelocity(new Vector(v.getX(), boost, v.getZ()));
        resetFall(player);

        if (debug()) {
            player.sendMessage("§7[BreachSwap] wind burst " + level + " launch=" + String.format("%.2f", boost));
        }
    }

    /** Damage the item would deal in a normal hit (attribute damage + sharpness, plus mace smash/density). */
    private double weaponDamage(Player player, ItemStack item, boolean isMace) {
        double damage = 1.0; // player's bare-hand base
        var modifiers = item.getType().getDefaultAttributeModifiers(EquipmentSlot.HAND).get(Attribute.ATTACK_DAMAGE);
        for (AttributeModifier mod : modifiers) {
            if (mod.getOperation() == AttributeModifier.Operation.ADD_NUMBER) {
                damage += mod.getAmount();
            }
        }

        int sharpness = enchantLevel(item, "sharpness");
        if (sharpness > 0) {
            damage += 1.0 + 0.5 * (sharpness - 1);
        }

        if (isMace) {
            double fall = fallDistance(player);
            damage += smashBonus(fall);
            damage += densityBonus(enchantLevel(item, "density"), fall);
        }
        return damage;
    }

    /** Vanilla mace smash bonus: 4/block for first 3, 2/block for next 5, 1/block after. */
    private double smashBonus(double fall) {
        if (fall <= 1.5) return 0.0;
        double bonus = 4.0 * Math.min(fall, 3.0);
        bonus += 2.0 * Math.max(0.0, Math.min(fall - 3.0, 5.0));
        bonus += 1.0 * Math.max(0.0, fall - 8.0);
        return bonus;
    }

    /** Density adds 0.5 damage per block fallen per level. */
    private double densityBonus(int level, double fall) {
        if (level <= 0 || fall <= 1.5) return 0.0;
        return 0.5 * level * fall;
    }

    /** Extra pre-armor damage so the post-armor result equals the breach gain. Returns 0 if none. */
    private double breachRawBonus(LivingEntity target, double baseDamage, int breachLevel) {
        if (baseDamage <= 0) return 0.0;

        AttributeInstance armorAttr = target.getAttribute(Attribute.ARMOR);
        AttributeInstance toughnessAttr = target.getAttribute(Attribute.ARMOR_TOUGHNESS);

        double armor = armorAttr != null ? armorAttr.getValue() : 0.0;
        double toughness = toughnessAttr != null ? toughnessAttr.getValue() : 0.0;
        if (armor <= 0) return 0.0;

        double normalDamage = calcArmorDamage(baseDamage, armor, toughness);

        // Breach reduces armor effectiveness by 15% per level
        double effectiveness = Math.max(0.0, 1.0 - (0.15 * breachLevel));
        double breachedDamage = calcArmorDamage(baseDamage, armor * effectiveness, toughness);

        double bonusDamage = breachedDamage - normalDamage;
        if (bonusDamage <= 0.05) return 0.0;

        // damage() applies armor again, so scale up to land the intended post-armor bonus
        double armorFactor = normalDamage / baseDamage;
        if (armorFactor <= 0) return 0.0;
        return bonusDamage / armorFactor;
    }

    private void dealExtra(Player attacker, LivingEntity target, double rawDamage) {
        UUID id = attacker.getUniqueId();
        applyingBonus.add(id);
        try {
            int previousNoDamageTicks = target.getNoDamageTicks();
            target.setNoDamageTicks(0);
            target.damage(rawDamage, attacker);
            target.setNoDamageTicks(previousNoDamageTicks);
        } finally {
            applyingBonus.remove(id);
        }
        // The remembered fall is spent, so it can't power a second swap
        fallMemory.remove(id);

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

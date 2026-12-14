package com.chunkvault.autopilot;

import com.chunkvault.Lang;
import com.chunkvault.bot.WoodcutterBot;
import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Map;

public final class SafetyMonitor {

    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET
    };

    private static final SafetyMonitor INSTANCE = new SafetyMonitor();

    private int tickCounter;

    private int mlgArmedTicks;
    private boolean mlgActive;
    private boolean mlgPlacedWater;
    private int mlgClicks;
    private int mlgClickCooldown;
    private int mlgPickupDelay;
    private InteractionHand mlgHand = InteractionHand.MAIN_HAND;
    private boolean mlgSwappedThisFall;

    private BlockPos landingTarget;
    private String landingReason = "";
    private boolean eatingNow;
    private int eatPrevSlot = -1;
    private int eatTicks;
    private boolean repairSearchingLandNotified;
    private boolean restockSearchingLandNotified;
    private boolean autoLogSearchingLandNotified;

    private SafetyMonitor() {}

    public static SafetyMonitor get() {
        return INSTANCE;
    }

    public static void flashWindow(Minecraft mc) {
        try {
            if (mc != null && !mc.isWindowActive()) {
                flashWindow(mc.getWindow().handle());
            }
        } catch (Throwable ignored) {
        }
    }

    public static int swordDurabilityPercent(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        ItemStack best = findHotbarSword(player);
        if (best == null || !best.isDamageableItem() || best.getMaxDamage() <= 0) {
            return -1;
        }
        int rem = Math.max(0, best.getMaxDamage() - best.getDamageValue());
        return (int) Math.round(rem * 100.0 / best.getMaxDamage());
    }

    private static ItemStack findHotbarSword(LocalPlayer player) {
        int sel = player.getInventory().getSelectedSlot();
        ItemStack held = player.getInventory().getItem(sel);
        if (!held.isEmpty() && held.is(ItemTags.SWORDS)) {
            return held;
        }
        for (int i = 0; i < 9; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(ItemTags.SWORDS)) {
                return st;
            }
        }
        return null;
    }

    public void disarmMlg() {
        mlgArmedTicks = 0;
        if (!mlgActive && !mlgPlacedWater) {
            resetMlg();
        }
    }

    public void onDisconnect() {
        mlgArmedTicks = 0;
        resetMlg();
        landingTarget = null;
        landingReason = "";
        stopEating(Minecraft.getInstance());
        repairSearchingLandNotified = false;
        restockSearchingLandNotified = false;
        autoLogSearchingLandNotified = false;
        tickCounter = 0;
    }

    private void resetMlg() {
        mlgActive = false;
        mlgPlacedWater = false;
        mlgClicks = 0;
        mlgClickCooldown = 0;
        mlgPickupDelay = 0;
        mlgSwappedThisFall = false;
    }

    public void tick(Minecraft mc) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        tickCounter++;
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        ChunkVaultSettings s = ChunkVaultSettings.get();

        GhastAutopilot auto = GhastAutopilot.get();
        ElytraAutopilot elytra = ElytraAutopilot.get();
        boolean anyActive = auto.isActive() || elytra.isActive();
        if (anyActive) {
            mlgArmedTicks = 120;
        } else if (mlgArmedTicks > 0) {
            mlgArmedTicks--;
        }

        if (s.autopilotAutoMlg() && (anyActive || mlgArmedTicks > 0 || mlgActive || mlgPlacedWater)) {
            tickAutoMlg(mc, level, player, s);
        } else if (mlgActive || mlgPlacedWater) {
            resetMlg();
        }
        if (!anyActive) {
            landingTarget = null;
            landingReason = "";
            if (eatingNow) {
                stopEating(mc);
            }
            return;
        }
        boolean suppressAutoEat = (elytra.isActive()
                && (elytra.state() == ElytraAutopilot.State.REPAIR_XP
                || elytra.state() == ElytraAutopilot.State.RESTOCK_WORK
                || elytra.isLanding()))
                || com.chunkvault.bot.CombatGuard.isAnyKillAuraEngaged();
        if (s.autopilotAutoEat() && !mlgActive && !suppressAutoEat) {
            tickAutoEat(mc, player);
        } else if (eatingNow) {
            stopEating(mc);
        }
        if (elytra.isActive()) {
            tickElytraSafety(mc, level, player, s, elytra);
            return;
        }

        if (auto.state() == GhastAutopilot.State.LANDING && landingTarget != null) {
            tickLandingSafety(mc, level, player);
            return;
        }

        if (s.autopilotStopLowPlayerHp() && player.getHealth() <= 10.0f) {
            triggerAlert(mc, Lang.s("autopilot.alert.low_hp"));
            return;
        }

        HappyGhast ghast = GhastAutopilot.activeGhast(player);
        if (ghast != null && s.autopilotStopLowGhastHp() && ghast.getHealth() <= ghast.getMaxHealth() * 0.5f) {
            triggerAlert(mc, Lang.s("autopilot.alert.ghast_hp"));
            return;
        }

        if (s.autopilotStopForeignPlayer() && tickCounter % 10 == 0) {
            for (Player other : level.players()) {
                if (other != player && !other.isSpectator()) {
                    triggerAlert(mc, Lang.s("autopilot.alert.player_near", other.getName().getString()));
                    return;
                }
            }
        }

        if (tickCounter % 10 == 0) {
            checkEquipment(mc, level, player, s);
        }
    }

    private void tickElytraSafety(Minecraft mc, ClientLevel level, LocalPlayer player,
                                  ChunkVaultSettings s, ElytraAutopilot elytra) {
        ElytraAutopilot.State st = elytra.state();
        if (st == ElytraAutopilot.State.EMERGENCY_LAND) {
            return;
        }
        boolean groundedRepair = st == ElytraAutopilot.State.REPAIR_MINING
                || st == ElytraAutopilot.State.REPAIR_SURFACE
                || st == ElytraAutopilot.State.REPAIR_XP;
        if (s.autopilotStopLowPlayerHp() && player.getHealth() <= 10.0f) {
            if (groundedRepair) {
                elytra.stopWithAlert(Lang.s("autopilot.alert.low_hp"));
            } else {
                handleElytraEmergency(mc, level, player, Lang.s("autopilot.alert.low_hp"));
            }
            return;
        }
        if (s.autopilotStopForeignPlayer() && tickCounter % 10 == 0) {
            for (Player other : level.players()) {
                if (other != player && !other.isSpectator()) {
                    String msg = Lang.s("autopilot.alert.player_near", other.getName().getString());
                    if (groundedRepair) {
                        elytra.stopWithAlert(msg);
                    } else {
                        handleElytraEmergency(mc, level, player, msg);
                    }
                    return;
                }
            }
        }
        if (elytra.isRepairing() || elytra.isRestocking() || elytra.isAutoLogging()) {
            return;
        }
        int scanRadius = Math.max(256, Math.min(512, mc.options.getEffectiveRenderDistance() * 16));
        boolean overWater = isOverWater(level, player);

        int repairThreshold = ElytraAutopilot.elytraRepairThreshold();
        int oceanPreSeekThreshold = overWater ? (repairThreshold + 10) : repairThreshold;

        if (tickCounter % 5 == 0) {
            int rem = ElytraAutopilot.elytraRemainingDurability(player);
            if (rem > oceanPreSeekThreshold) {
                repairSearchingLandNotified = false;
            } else if (rem > repairThreshold) {
                // Over water and approaching threshold: steer toward distant dry land ONLY if no dry pad is nearby, without landing early
                boolean hasCapability = (ElytraAutopilot.hasXpRepairSource(player) && ElytraAutopilot.hasMendingElytra(player))
                        || (s.autopilotBaritoneRepair() && BaritoneBridge.isAvailable() && ElytraAutopilot.hasMendingElytra(player));
                if (hasCapability && findElytraLandingSpot(level, player, false, scanRadius, false) == null) {
                    BlockPos distant = findDistantLandInProjectMap(level, player, 3200);
                    if (distant != null) {
                        elytra.setLandSeekTarget(distant);
                    }
                }
            } else if (rem >= 0) {
                if (s.autopilotElytraAutoSwap() && trySwapSpareElytra(mc, player, repairThreshold + 5)) {
                    repairSearchingLandNotified = false;
                    elytra.clearLandSeekTarget();
                    player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.swapped")));
                } else {
                    tryStartBaritoneRepairOrEmergency(mc, level, player, s, elytra, rem, scanRadius);
                    if (elytra.isRepairing()) {
                        return;
                    }
                }
            }
        }
        if (tickCounter % 10 == 0) {
            int rockets = ElytraAutopilot.countSafeRockets(player);
            int rocketTrigger = overWater ? 28 : ElytraAutopilot.ROCKET_RESERVE;
            if (rockets > rocketTrigger) {
                restockSearchingLandNotified = false;
                autoLogSearchingLandNotified = false;
                if (ElytraAutopilot.elytraRemainingDurability(player) > oceanPreSeekThreshold) {
                    elytra.clearLandSeekTarget();
                }
            } else {
                boolean hasInvShulker = ElytraAutopilot.findFireworkShulkerSlot(player) >= 0;
                boolean canUseEchest = !elytra.isEnderChestExhausted()
                        && ElytraAutopilot.hasEnderChest(player)
                        && ElytraAutopilot.hasSilkTouchPickaxe(player, 15);
                boolean canCraftRockets = FireworkCrafter.canCraft(player);
                boolean botOwnsFlight = WoodcutterBot.get().isActive();
                if (s.autopilotAutoRestock() && (hasInvShulker || canUseEchest || canCraftRockets)) {
                    BlockPos spot = findElytraLandingSpot(level, player, false, scanRadius, rockets <= 6);
                    if (spot != null) {
                        restockSearchingLandNotified = false;
                        elytra.beginRestockLanding(spot, !hasInvShulker && canUseEchest);
                        return;
                    }
                    if (rockets > 3) {
                        if (!elytra.isGotoMode()) {
                            BlockPos distant = findDistantLandInProjectMap(level, player, 3200);
                            if (distant != null) {
                                elytra.setLandSeekTarget(distant);
                            }
                            if (!restockSearchingLandNotified) {
                                restockSearchingLandNotified = true;
                                if (distant != null) {
                                    player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                                            + Lang.s("autopilot.elytra.seeking_distant_land", distant.getX(), distant.getZ())));
                                } else {
                                    player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                                            + Lang.s("autopilot.elytra.restock.searching_land")));
                                }
                            }
                        }
                        return;
                    }
                }
                if (botOwnsFlight) {
                    if (rockets <= 3) {
                        handleElytraEmergency(mc, level, player, Lang.s("autopilot.elytra.alert.no_rockets"));
                    }
                    return;
                }
                boolean disconnectAfterSave = s.autopilotAutoLog();
                BlockPos spot = findElytraLandingSpot(level, player, false, scanRadius, rockets <= 6);
                if (spot != null) {
                    autoLogSearchingLandNotified = false;
                    elytra.beginAutoLogLanding(spot, disconnectAfterSave);
                    return;
                }
                if (rockets > 3) {
                    if (!elytra.isGotoMode()) {
                        BlockPos distant = findDistantLandInProjectMap(level, player, 3200);
                        if (distant != null) {
                            elytra.setLandSeekTarget(distant);
                        }
                        if (!autoLogSearchingLandNotified) {
                            autoLogSearchingLandNotified = true;
                            if (distant != null) {
                                player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                                        + Lang.s("autopilot.elytra.seeking_distant_land", distant.getX(), distant.getZ())));
                            } else {
                                player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                                        + Lang.s("autopilot.elytra.autolog.searching_land")));
                            }
                        }
                    }
                    return;
                }
                BlockPos fallback = findElytraLandingSpot(level, player, Level.OVERWORLD.equals(level.dimension()), scanRadius, true);
                if (fallback != null) {
                    elytra.beginAutoLogLanding(fallback, disconnectAfterSave);
                } else if (rockets == 0) {
                    elytra.beginAutoLogWaitSave(disconnectAfterSave);
                }
                return;
            }
        }
    }

    private void tryStartBaritoneRepairOrEmergency(Minecraft mc, ClientLevel level, LocalPlayer player,
                                                   ChunkVaultSettings s, ElytraAutopilot elytra,
                                                   int rem, int scanRadius) {
        boolean earlyOnly = rem > ElytraAutopilot.elytraRepairThreshold();
        boolean hasXp = ElytraAutopilot.hasXpRepairSource(player);
        boolean hasMending = ElytraAutopilot.hasMendingElytra(player);
        boolean xpCapable = hasXp && hasMending;
        boolean dimSupported = Level.OVERWORLD.equals(level.dimension()) || Level.NETHER.equals(level.dimension());
        boolean baritoneEnabled = s.autopilotBaritoneRepair() && dimSupported && BaritoneBridge.isAvailable();
        if (!xpCapable && !baritoneEnabled) {
            if (!earlyOnly) {
                if (hasXp && !hasMending) {
                    handleElytraEmergency(mc, level, player, Lang.s("autopilot.elytra.repair.no_mending"));
                } else {
                    handleElytraEmergency(mc, level, player, Lang.s("autopilot.elytra.alert.durability"));
                }
            }
            return;
        }
        if (!hasMending) {
            if (!earlyOnly) {
                handleElytraEmergency(mc, level, player, Lang.s("autopilot.elytra.repair.no_mending"));
            }
            return;
        }
        if (ElytraAutopilot.countSafeRockets(player) < 1) {
            if (!earlyOnly) {
                handleElytraEmergency(mc, level, player, Lang.s("autopilot.elytra.alert.no_rockets"));
            }
            return;
        }
        if (!xpCapable && !ElytraAutopilot.hasNonSilkPickaxe(player, 30)) {
            if (!earlyOnly) {
                handleElytraEmergency(mc, level, player, Lang.s("autopilot.elytra.repair.no_pickaxe"));
            }
            return;
        }
        BlockPos spot = findElytraLandingSpot(level, player, false, scanRadius, rem <= 12);
        if (spot != null) {
            repairSearchingLandNotified = false;
            elytra.beginRepairLanding(spot);
        } else if (rem > 4) {
            if (!elytra.isGotoMode()) {
                BlockPos distant = findDistantLandInProjectMap(level, player, 3200);
                if (distant != null) {
                    elytra.setLandSeekTarget(distant);
                }
                if (!repairSearchingLandNotified) {
                    repairSearchingLandNotified = true;
                    if (distant != null) {
                        player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                                + Lang.s("autopilot.elytra.seeking_distant_land", distant.getX(), distant.getZ())));
                    } else {
                        player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                                + Lang.s("autopilot.elytra.repair.searching_land")));
                    }
                }
            }
        } else {
            repairSearchingLandNotified = false;
            handleElytraEmergency(mc, level, player, Lang.s("autopilot.elytra.repair.no_land"));
        }
    }

    private void handleElytraEmergency(Minecraft mc, ClientLevel level, LocalPlayer player, String reason) {
        boolean allowWater = Level.OVERWORLD.equals(level.dimension());
        int scanRadius = Math.max(192, Math.min(384, mc.options.getEffectiveRenderDistance() * 16));
        BlockPos spot = findElytraLandingSpot(level, player, allowWater, scanRadius, true);
        if (spot != null) {
            ElytraAutopilot.get().beginEmergencyLanding(spot, reason);
        } else {
            ElytraAutopilot.get().beginOrbitAlert(reason);
        }
    }

    static boolean trySwapSpareElytra(Minecraft mc, LocalPlayer player, int minDurability) {
        if (mc.gameMode == null) {
            return false;
        }
        int bestSlot = -1;
        int bestRem = -1;
        for (int invSlot = 0; invSlot < 36; invSlot++) {
            ItemStack st = player.getInventory().getItem(invSlot);
            if (!st.isEmpty() && st.is(Items.ELYTRA) && st.isDamageableItem()) {
                int rem = st.getMaxDamage() - st.getDamageValue();
                if (rem >= minDurability && rem > bestRem) {
                    bestRem = rem;
                    bestSlot = invSlot;
                }
            }
        }
        if (bestSlot < 0) {
            return false;
        }
        int menuSlot = bestSlot < 9 ? (36 + bestSlot) : bestSlot;
        int cid = player.inventoryMenu.containerId;
        mc.gameMode.handleContainerInput(cid, menuSlot, 0, ContainerInput.PICKUP, player);
        mc.gameMode.handleContainerInput(cid, 6, 0, ContainerInput.PICKUP, player);
        mc.gameMode.handleContainerInput(cid, menuSlot, 0, ContainerInput.PICKUP, player);
        return true;
    }

    private static boolean isOverWater(ClientLevel level, LocalPlayer player) {
        if (!Level.OVERWORLD.equals(level.dimension())) {
            return false;
        }
        int cx = player.blockPosition().getX();
        int cz = player.blockPosition().getZ();
        int wet = 0;
        int checked = 0;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int ox = -16; ox <= 16; ox += 16) {
            for (int oz = -16; oz <= 16; oz += 16) {
                int x = cx + ox;
                int z = cz + oz;
                if (!level.hasChunk(x >> 4, z >> 4)) {
                    continue;
                }
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                if (y < level.getMinY() + 1) {
                    continue;
                }
                checked++;
                mpos.set(x, y, z);
                BlockState st = level.getBlockState(mpos);
                BlockState above = level.getBlockState(mpos.above());
                if (!st.getFluidState().isEmpty() || !above.getFluidState().isEmpty() || isIceBlock(st.getBlock())) {
                    wet++;
                }
            }
        }
        return checked > 0 && wet * 2 >= checked;
    }

    private static BlockPos findDistantLandInProjectMap(ClientLevel level, LocalPlayer player, int maxRadiusBlocks) {
        if (!ProjectMap.isOpen() || !Level.OVERWORLD.equals(level.dimension())) {
            return null;
        }
        String dim = level.dimension().identifier().toString();
        if (ProjectMap.chunkCount(dim) == 0) {
            return null;
        }
        int pcx = player.blockPosition().getX() >> 4;
        int pcz = player.blockPosition().getZ() >> 4;
        int maxR = Math.max(8, maxRadiusBlocks >> 4);
        BlockPos best = null;
        long bestDistSq = Long.MAX_VALUE;
        for (int r = 6; r <= maxR; r += 2) {
            for (int ox = -r; ox <= r; ox += 2) {
                for (int oz = -r; oz <= r; oz += 2) {
                    if (Math.abs(ox) != r && Math.abs(oz) != r) {
                        continue;
                    }
                    int cx = pcx + ox;
                    int cz = pcz + oz;
                    int wx = (cx << 4) + 8;
                    int wz = (cz << 4) + 8;
                    if (!RoutePlanner.isInsideSafeBorder(level, wx, wz, ElytraAutopilot.BORDER_MARGIN_ELYTRA + 16.0)) {
                        continue;
                    }
                    if (!ProjectMap.hasChunk(dim, cx, cz)) {
                        continue;
                    }
                    int[] px = ProjectMap.getChunkPixelsSync(dim, cx, cz);
                    if (px == null || !isDryMapChunk(px)) {
                        continue;
                    }
                    long dSq = (long) ox * ox + (long) oz * oz;
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        best = new BlockPos(wx, 128, wz);
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static boolean isDryMapChunk(int[] px) {
        int dry = 0;
        int valid = 0;
        for (int i = 0; i < px.length; i += 2) {
            int argb = px[i];
            if (argb == 0) {
                continue;
            }
            valid++;
            int r = (argb >> 16) & 0xFF;
            int g = (argb >> 8) & 0xFF;
            int b = argb & 0xFF;
            boolean water = b >= 115 && b > r + 35 && b > g + 10;
            boolean ice = b >= 220 && b > r + 40;
            if (!water && !ice) {
                dry++;
            }
        }
        return valid >= 40 && dry * 2 >= valid;
    }

    static BlockPos findLandingSpotNear(ClientLevel level, LocalPlayer player,
                                        BlockPos center, boolean allowWater, int maxRadius) {
        if (level == null || center == null) {
            return null;
        }
        if (Level.NETHER.equals(level.dimension())) {
            return findNetherLandingSpotNear(level, player, center, Math.max(maxRadius, 64));
        }
        int cx = center.getX();
        int cz = center.getZ();
        BlockPos wide = findElytraLandingSpotPass(level, cx, cz, false, maxRadius, 12);
        if (wide != null) {
            return wide;
        }
        BlockPos medium = findElytraLandingSpotPass(level, cx, cz, false, maxRadius, 6);
        if (medium != null) {
            return medium;
        }
        BlockPos tight = findElytraLandingSpotPass(level, cx, cz, false, maxRadius, 0);
        if (tight != null) {
            return tight;
        }
        if (allowWater) {
            BlockPos water = findElytraLandingSpotPass(level, cx, cz, true, maxRadius, 0);
            if (water != null) {
                return water;
            }
        }
        BlockPos dry = findAnyDryBlockSpot(level, cx, cz, maxRadius);
        if (dry != null) {
            return dry;
        }
        return findAnySafeSurfaceOrWaterSpot(level, cx, cz, Math.max(maxRadius, 80), allowWater);
    }

    /**
     * Precision landing finder for /cv goto: prioritizes landing as close as possible to {@code target}
     * (within 0..16 blocks) on safe dry ground (allowing grass/flowers and ignoring deep underground mobs),
     * falling back to nearby water or wider safe terrain only if the immediate area is unsafe/unloaded.
     */
    static BlockPos findGotoLandingSpot(ClientLevel level, LocalPlayer player, BlockPos target) {
        if (level == null || target == null) {
            return null;
        }
        if (Level.NETHER.equals(level.dimension())) {
            if (player != null && player.getY() >= 127.0) {
                return new BlockPos(target.getX(), 127, target.getZ());
            }
            BlockPos close = findNetherLandingSpotNear(level, player, target, 20);
            return close != null ? close : findNetherLandingSpotNear(level, player, target, 64);
        }
        int cx = target.getX();
        int cz = target.getZ();

        // Pass 1: safe dry 3x3 pad right at target (r=0..12, step 2)
        BlockPos pad = findGotoDryPad(level, cx, cz, 12);
        if (pad != null) {
            return pad;
        }
        // Pass 2: closest safe dry block or calm water right at target (r=0..16, step 2)
        BlockPos direct = findAnySafeSurfaceOrWaterSpot(level, cx, cz, 16, true, 2);
        if (direct != null) {
            return direct;
        }
        // Pass 3: wider fallback (r=0..48, step 4) for void/lava/mountain cliffs
        return findAnySafeSurfaceOrWaterSpot(level, cx, cz, 48, true, 4);
    }

    private static BlockPos findGotoDryPad(ClientLevel level, int cx, int cz, int maxRadius) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int r = 0; r <= maxRadius; r += 2) {
            for (int ox = -r; ox <= r; ox += 2) {
                for (int oz = -r; oz <= r; oz += 2) {
                    if (r > 0 && Math.abs(ox) != r && Math.abs(oz) != r) {
                        continue;
                    }
                    int x = cx + ox;
                    int z = cz + oz;
                    if (!level.hasChunk(x >> 4, z >> 4)
                            || !RoutePlanner.isInsideSafeBorder(level, x, z, ElytraAutopilot.BORDER_MARGIN_ELYTRA)) {
                        continue;
                    }
                    int surfY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                    if (surfY < level.getMinY() + 2) {
                        continue;
                    }
                    if (!isCompactDrySafePad(level, x, surfY, z, mpos)) {
                        continue;
                    }
                    double dSq = (double) ox * ox + (double) oz * oz;
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        best = new BlockPos(x, surfY, z);
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static boolean isCompactDrySafePad(ClientLevel level, int cx, int baseY, int cz, BlockPos.MutableBlockPos mpos) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int x = cx + dx;
                int z = cz + dz;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                if (Math.abs(y - baseY) > 2) {
                    return false;
                }
                mpos.set(x, y, z);
                BlockState floor = level.getBlockState(mpos);
                if (floor.isAir() || floor.getCollisionShape(level, mpos).isEmpty()
                        || !floor.getFluidState().isEmpty() || isHazardBlock(floor.getBlock())) {
                    return false;
                }
                for (int above = 1; above <= 4; above++) {
                    mpos.set(x, y + above, z);
                    BlockState air = level.getBlockState(mpos);
                    if (!isPassableLandingAir(air, air.getCollisionShape(level, mpos).isEmpty())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    static BlockPos findNetherLandingSpotNear(ClientLevel level, LocalPlayer player,
                                              BlockPos center, int maxRadius) {
        if (level == null || center == null) {
            return null;
        }
        if (player != null && player.getY() >= 127.0) {
            return new BlockPos(center.getX(), 127, center.getZ());
        }
        int cx = center.getX();
        int cz = center.getZ();
        int startY = player != null
                ? Math.min(120, Math.max(36, (int) Math.floor(player.getY()) + 4))
                : 112;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        int step = maxRadius <= 20 ? 2 : 4;
        for (int r = 0; r <= maxRadius; r += step) {
            for (int ox = -r; ox <= r; ox += step) {
                for (int oz = -r; oz <= r; oz += step) {
                    if (r > 0 && Math.abs(ox) != r && Math.abs(oz) != r) {
                        continue;
                    }
                    int x = cx + ox;
                    int z = cz + oz;
                    if (!level.hasChunk(x >> 4, z >> 4)) {
                        continue;
                    }
                    if (!RoutePlanner.isInsideSafeBorder(level, x, z, ElytraAutopilot.BORDER_MARGIN_ELYTRA)) {
                        continue;
                    }
                    for (int y = startY; y >= 33; y--) {
                        mpos.set(x, y, z);
                        BlockState floor = level.getBlockState(mpos);
                        if (floor.isAir() || !floor.getFluidState().isEmpty()
                                || floor.getCollisionShape(level, mpos).isEmpty()
                                || isHazardFloor(floor.getBlock())) {
                            continue;
                        }
                        boolean clear = true;
                        for (int dy = 1; dy <= 4; dy++) {
                            mpos.set(x, y + dy, z);
                            BlockState ab = level.getBlockState(mpos);
                            if (!isPassableLandingAir(ab, ab.getCollisionShape(level, mpos).isEmpty())) {
                                clear = false;
                                break;
                            }
                        }
                        if (!clear) continue;
                        if (!isNetherPadRingSafe(level, x, y, z, mpos)) continue;
                        double dSq = (double) ox * ox + (double) oz * oz;
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = new BlockPos(x, y, z);
                        }
                        break;
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static boolean isNetherPadRingSafe(ClientLevel level, int x, int y, int z, BlockPos.MutableBlockPos mpos) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                mpos.set(x + dx, y, z + dz);
                BlockState st = level.getBlockState(mpos);
                if (!st.getFluidState().isEmpty() || isHazardFloor(st.getBlock())) {
                    return false;
                }
                mpos.set(x + dx, y + 1, z + dz);
                BlockState ab = level.getBlockState(mpos);
                if (!ab.getFluidState().isEmpty() || isHazardFloor(ab.getBlock())) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isHazardFloor(Block b) {
        return b == Blocks.LAVA || b == Blocks.FIRE || b == Blocks.SOUL_FIRE
                || b == Blocks.MAGMA_BLOCK || b == Blocks.CACTUS || b == Blocks.CAMPFIRE
                || b == Blocks.SOUL_CAMPFIRE || b == Blocks.NETHER_PORTAL || b == Blocks.END_PORTAL;
    }

    private static BlockPos findAnySafeSurfaceOrWaterSpot(ClientLevel level, int cx, int cz,
                                                          int maxRadius, boolean allowWater) {
        return findAnySafeSurfaceOrWaterSpot(level, cx, cz, maxRadius, allowWater, 4);
    }

    private static BlockPos findAnySafeSurfaceOrWaterSpot(ClientLevel level, int cx, int cz,
                                                          int maxRadius, boolean allowWater, int step) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int r = 0; r <= maxRadius; r += step) {
            for (int ox = -r; ox <= r; ox += step) {
                for (int oz = -r; oz <= r; oz += step) {
                    if (r > 0 && Math.abs(ox) != r && Math.abs(oz) != r) {
                        continue;
                    }
                    int x = cx + ox;
                    int z = cz + oz;
                    if (!level.hasChunk(x >> 4, z >> 4)) continue;
                    if (!RoutePlanner.isInsideSafeBorder(level, x, z, ElytraAutopilot.BORDER_MARGIN_ELYTRA)) continue;
                    int surfY = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
                    if (surfY < level.getMinY() + 2) continue;
                    BlockPos cand = new BlockPos(x, surfY, z);
                    BlockState st = level.getBlockState(cand);
                    if (st.isAir() || isHazardFloor(st.getBlock())) continue;
                    boolean isWater = st.is(Blocks.WATER) || st.getFluidState().is(net.minecraft.tags.FluidTags.WATER);
                    if (isWater && !allowWater) continue;
                    if (!isWater && (!st.getFluidState().isEmpty() || st.getCollisionShape(level, cand).isEmpty() || isHazardBlock(st.getBlock()))) continue;
                    BlockState a1 = level.getBlockState(cand.above());
                    BlockState a2 = level.getBlockState(cand.above(2));
                    BlockState a3 = level.getBlockState(cand.above(3));
                    if (!isPassableLandingAir(a1, a1.getCollisionShape(level, cand.above()).isEmpty())
                            || !isPassableLandingAir(a2, a2.getCollisionShape(level, cand.above(2)).isEmpty())
                            || !isPassableLandingAir(a3, a3.getCollisionShape(level, cand.above(3)).isEmpty())) {
                        continue;
                    }
                    double dSq = (double) ox * ox + (double) oz * oz;
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        best = cand;
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static BlockPos findElytraLandingSpot(ClientLevel level, LocalPlayer player,
                                                  boolean allowWater, int maxRadius, boolean urgent) {
        if (Level.NETHER.equals(level.dimension())) {
            return null;
        }
        if (!allowWater) {
            BlockPos wide = findElytraLandingSpotPass(level, player, false, maxRadius, 12);
            if (wide != null) {
                return wide;
            }
            BlockPos medium = findElytraLandingSpotPass(level, player, false, maxRadius, 6);
            if (medium != null) {
                return medium;
            }
            BlockPos tight = findElytraLandingSpotPass(level, player, false, maxRadius, 0);
            if (tight != null) {
                return tight;
            }
            if (urgent) {
                return findAnyDryBlockSpot(level, player, maxRadius);
            }
            return null;
        }
        return findElytraLandingSpotPass(level, player, true, maxRadius, 0);
    }

    private static BlockPos findAnyDryBlockSpot(ClientLevel level, LocalPlayer player, int maxRadius) {
        return findAnyDryBlockSpot(level, player.blockPosition().getX(), player.blockPosition().getZ(), maxRadius);
    }

    private static BlockPos findAnyDryBlockSpot(ClientLevel level, int cx, int cz, int maxRadius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int r = 0; r <= maxRadius; r += 8) {
            for (int ox = -r; ox <= r; ox += 8) {
                for (int oz = -r; oz <= r; oz += 8) {
                    if (r > 0 && Math.abs(ox) != r && Math.abs(oz) != r) {
                        continue;
                    }
                    int x = cx + ox;
                    int z = cz + oz;
                    if (!level.hasChunk(x >> 4, z >> 4)) {
                        continue;
                    }
                    if (!RoutePlanner.isInsideSafeBorder(level, x, z, ElytraAutopilot.BORDER_MARGIN_ELYTRA)) {
                        continue;
                    }
                    int surfY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                    if (surfY < level.getMinY() + 2) {
                        continue;
                    }
                    BlockPos cand = new BlockPos(x, surfY, z);
                    BlockState st = level.getBlockState(cand);
                    if (st.isAir() || !st.getFluidState().isEmpty() || isIceBlock(st.getBlock())
                            || st.getCollisionShape(level, cand).isEmpty()) {
                        continue;
                    }
                    BlockState a1 = level.getBlockState(cand.above());
                    BlockState a2 = level.getBlockState(cand.above(2));
                    if (!a1.getFluidState().isEmpty() || !a2.getFluidState().isEmpty()
                            || !a1.getCollisionShape(level, cand.above()).isEmpty()
                            || !a2.getCollisionShape(level, cand.above(2)).isEmpty()) {
                        continue;
                    }
                    double dSq = (double) ox * ox + (double) oz * oz;
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        best = cand;
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static BlockPos findElytraLandingSpotPass(ClientLevel level, LocalPlayer player,
                                                      boolean allowWater, int maxRadius, int dryMargin) {
        return findElytraLandingSpotPass(level, player.blockPosition().getX(), player.blockPosition().getZ(),
                allowWater, maxRadius, dryMargin);
    }

    private static BlockPos findElytraLandingSpotPass(ClientLevel level, int cx, int cz,
                                                      boolean allowWater, int maxRadius, int dryMargin) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;

        for (int r = 0; r <= maxRadius; r += 8) {
            for (int ox = -r; ox <= r; ox += 8) {
                for (int oz = -r; oz <= r; oz += 8) {
                    if (r > 0 && Math.abs(ox) != r && Math.abs(oz) != r) {
                        continue;
                    }
                    int x = cx + ox;
                    int z = cz + oz;
                    if (!level.hasChunk(x >> 4, z >> 4)) {
                        continue;
                    }
                    if (!RoutePlanner.isInsideSafeBorder(level, x, z, ElytraAutopilot.BORDER_MARGIN_ELYTRA)) {
                        continue;
                    }
                    int surfY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                    if (surfY < level.getMinY() + 2) {
                        continue;
                    }
                    BlockPos candidate = new BlockPos(x, surfY, z);
                    boolean ok;
                    if (allowWater) {
                        ok = isFlatDrySafePad(level, candidate) || isCalmWaterPad(level, candidate);
                    } else {
                        ok = isFlatDrySafePad(level, candidate)
                                && (dryMargin <= 0 || hasDryMargin(level, candidate, dryMargin));
                    }
                    if (ok && !hasHostilesNear(level, candidate, 24.0)) {
                        double dSq = (double) ox * ox + (double) oz * oz;
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = candidate;
                        }
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static boolean hasDryMargin(ClientLevel level, BlockPos center, int radius) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int cx = center.getX();
        int cz = center.getZ();
        for (int dx = -radius; dx <= radius; dx += 3) {
            for (int dz = -radius; dz <= radius; dz += 3) {
                int x = cx + dx;
                int z = cz + dz;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                if (y < level.getMinY() + 1) {
                    return false;
                }
                mpos.set(x, y, z);
                BlockState st = level.getBlockState(mpos);
                if (st.is(Blocks.WATER) || st.is(Blocks.LAVA) || !st.getFluidState().isEmpty()
                        || isIceBlock(st.getBlock())) {
                    return false;
                }
                mpos.set(x, y + 1, z);
                BlockState above = level.getBlockState(mpos);
                if (above.is(Blocks.WATER) || above.is(Blocks.LAVA) || !above.getFluidState().isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isCalmWaterPad(ClientLevel level, BlockPos center) {
        int baseY = center.getY();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                mpos.set(center.getX() + dx, baseY, center.getZ() + dz);
                if (!level.getBlockState(mpos).is(Blocks.WATER)) {
                    return false;
                }
                for (int above = 1; above <= 5; above++) {
                    mpos.set(center.getX() + dx, baseY + above, center.getZ() + dz);
                    BlockState ab = level.getBlockState(mpos);
                    if (!isPassableLandingAir(ab, ab.getCollisionShape(level, mpos).isEmpty())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private void triggerAlert(Minecraft mc, String reason) {
        landingTarget = null;
        landingReason = "";
        GhastAutopilot.get().stopWithAlert(reason);
        flashWindow(mc);
    }

    private void checkEquipment(Minecraft mc, ClientLevel level, LocalPlayer player, ChunkVaultSettings s) {
        int threshold = s.autopilotSwordMinDurability();
        int swordSlot = findLowSwordHotbarSlot(player, threshold);
        if (swordSlot >= 0) {
            if (s.autopilotAutoSwapSword() && trySwapSpareSword(mc, player, swordSlot, threshold)) {
                player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.sword_swapped")));
                return;
            }
            handleWearAction(mc, level, player, s, Lang.s("autopilot.alert.sword_low"));
            return;
        }

        if (s.autopilotArmorCheck()) {
            for (EquipmentSlot slot : ARMOR_SLOTS) {
                ItemStack armor = player.getItemBySlot(slot);
                if (!armor.isEmpty() && armor.isDamageableItem() && armor.getMaxDamage() > 0) {
                    int rem = armor.getMaxDamage() - armor.getDamageValue();
                    if (rem * 100 <= armor.getMaxDamage() * 15) {
                        handleWearAction(mc, level, player, s, Lang.s("autopilot.alert.armor_low"));
                        return;
                    }
                }
            }
        }
    }

    private static int findLowSwordHotbarSlot(LocalPlayer player, int threshold) {
        int sel = player.getInventory().getSelectedSlot();
        ItemStack held = player.getInventory().getItem(sel);
        if (isLowSword(held, threshold)) {
            return sel;
        }
        for (int i = 0; i < 9; i++) {
            if (isLowSword(player.getInventory().getItem(i), threshold)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isLowSword(ItemStack stack, int threshold) {
        if (stack.isEmpty() || !stack.is(ItemTags.SWORDS) || !stack.isDamageableItem()) {
            return false;
        }
        return (stack.getMaxDamage() - stack.getDamageValue()) <= threshold;
    }

    private static boolean trySwapSpareSword(Minecraft mc, LocalPlayer player, int targetHotbar, int threshold) {
        if (mc.gameMode == null) {
            return false;
        }
        for (int slot = 9; slot < 36; slot++) {
            ItemStack st = player.getInventory().getItem(slot);
            if (!st.isEmpty() && st.is(ItemTags.SWORDS) && st.isDamageableItem()) {
                int rem = st.getMaxDamage() - st.getDamageValue();
                if (rem > threshold) {
                    mc.gameMode.handleContainerInput(
                            player.inventoryMenu.containerId,
                            slot,
                            targetHotbar,
                            ContainerInput.SWAP,
                            player
                    );
                    return true;
                }
            }
        }
        return false;
    }

    private void handleWearAction(Minecraft mc, ClientLevel level, LocalPlayer player,
                                  ChunkVaultSettings s, String reason) {
        if (!s.autopilotLandOnWear()) {
            triggerAlert(mc, reason);
            return;
        }
        BlockPos spot = findSafeLandingSpot(level, player);
        if (spot == null) {
            triggerAlert(mc, reason + " (" + Lang.s("autopilot.alert.no_landing") + ")");
            return;
        }
        landingTarget = spot;
        landingReason = reason;
        GhastAutopilot.get().beginLanding(spot.above(2));
        player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                + Lang.s("autopilot.landing_start", spot.getX(), spot.getY(), spot.getZ())));
    }

    private void tickLandingSafety(Minecraft mc, ClientLevel level, LocalPlayer player) {
        HappyGhast ghast = GhastAutopilot.activeGhast(player);
        if (ghast == null || landingTarget == null) {
            landingTarget = null;
            return;
        }
        if (tickCounter % 10 == 0) {
            if (hasHostilesNear(level, landingTarget, 24.0)) {
                GhastAutopilot.get().abortLandingToHover();
                triggerAlert(mc, Lang.s("autopilot.alert.mobs_landing"));
                return;
            }
        }
        double dx = landingTarget.getX() + 0.5 - ghast.getX();
        double dz = landingTarget.getZ() + 0.5 - ghast.getZ();
        double dy = ghast.getY() - (landingTarget.getY() + 1.5);
        if (Math.hypot(dx, dz) <= 3.0 && dy <= 1.2) {
            String reason = landingReason;
            landingTarget = null;
            landingReason = "";
            GhastAutopilot.get().stopWithAlert(reason.isEmpty() ? Lang.s("autopilot.landed") : reason);
            flashWindow(mc);
        }
    }

    private static BlockPos findSafeLandingSpot(ClientLevel level, LocalPlayer player) {
        if (Level.NETHER.equals(level.dimension())) {
            return null;
        }
        int cx = player.blockPosition().getX();
        int cz = player.blockPosition().getZ();
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;

        for (int r = 0; r <= 48; r += 4) {
            for (int ox = -r; ox <= r; ox += 4) {
                for (int oz = -r; oz <= r; oz += 4) {
                    if (r > 0 && Math.abs(ox) != r && Math.abs(oz) != r) {
                        continue;
                    }
                    int x = cx + ox;
                    int z = cz + oz;
                    if (!RoutePlanner.isInsideSafeBorder(level, x, z, RoutePlanner.BORDER_MARGIN)) {
                        continue;
                    }
                    int surfY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                    if (surfY < level.getMinY() + 2) {
                        continue;
                    }
                    BlockPos candidate = new BlockPos(x, surfY, z);
                    if (isFlatDrySafePad(level, candidate) && !hasHostilesNear(level, candidate, 24.0)) {
                        double dSq = (double) ox * ox + (double) oz * oz;
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = candidate;
                        }
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private static boolean isFlatDrySafePad(ClientLevel level, BlockPos center) {
        int baseY = center.getY();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int x = center.getX() + dx;
                int z = center.getZ() + dz;
                int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                if (Math.abs(y - baseY) > 1) {
                    return false;
                }
                mpos.set(x, y, z);
                BlockState floor = level.getBlockState(mpos);
                if (floor.isAir() || floor.getCollisionShape(level, mpos).isEmpty() || !floor.getFluidState().isEmpty()) {
                    return false;
                }
                if (isHazardBlock(floor.getBlock())) {
                    return false;
                }
                for (int above = 1; above <= 5; above++) {
                    mpos.set(x, y + above, z);
                    BlockState air = level.getBlockState(mpos);
                    if (!isPassableLandingAir(air, air.getCollisionShape(level, mpos).isEmpty())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    public static boolean isPassableLandingAir(BlockState state, boolean collisionEmpty) {
        if (state == null || state.isAir()) {
            return true;
        }
        if (!state.getFluidState().isEmpty()) {
            return false;
        }
        if (isHazardBlock(state.getBlock()) || isHazardFloor(state.getBlock())) {
            return false;
        }
        return collisionEmpty;
    }

    private static boolean isIceBlock(Block b) {
        return b == Blocks.ICE
                || b == Blocks.PACKED_ICE
                || b == Blocks.BLUE_ICE
                || b == Blocks.FROSTED_ICE;
    }

    private static boolean isHazardBlock(Block b) {
        return b == Blocks.LAVA
                || b == Blocks.WATER
                || b == Blocks.MAGMA_BLOCK
                || b == Blocks.CACTUS
                || b == Blocks.FIRE
                || b == Blocks.SOUL_FIRE
                || b == Blocks.CAMPFIRE
                || b == Blocks.SOUL_CAMPFIRE
                || b == Blocks.POWDER_SNOW
                || b == Blocks.SNOW_BLOCK
                || isIceBlock(b)
                || b == Blocks.SWEET_BERRY_BUSH
                || b == Blocks.WITHER_ROSE;
    }

    private static boolean hasHostilesNear(ClientLevel level, BlockPos center, double radius) {
        AABB box = new AABB(
                center.getX() - radius, center.getY() - 3, center.getZ() - radius,
                center.getX() + radius, center.getY() + 6, center.getZ() + radius
        );
        List<Monster> mobs = level.getEntitiesOfClass(Monster.class, box);
        return !mobs.isEmpty();
    }

    private void tickAutoMlg(Minecraft mc, ClientLevel level, LocalPlayer player, ChunkVaultSettings s) {
        if (mlgPlacedWater) {
            if (player.isInWater() || player.onGround()) {
                mlgPickupDelay++;
                if (s.autopilotMlgPickup()) {
                    player.setXRot(90.0f);
                }
                if (mlgPickupDelay >= 6) {
                    if (s.autopilotMlgPickup() && mc.gameMode != null) {
                        ItemStack stack = player.getItemInHand(mlgHand);
                        if (stack.is(Items.BUCKET)) {
                            mc.gameMode.useItem(player, mlgHand);
                        }
                    }
                    resetMlg();
                }
            } else {
                mlgPickupDelay++;
                if (mlgPickupDelay > 40) {
                    resetMlg();
                }
            }
            return;
        }

        boolean falling = !player.isPassenger()
                && !player.isFallFlying()
                && !player.isInWater()
                && !player.isCreative()
                && !player.isSpectator()
                && player.getDeltaMovement().y < -0.5
                && player.fallDistance > 3.5f;

        if (!falling) {
            if (mlgActive && (player.onGround() || player.isInWater() || player.isPassenger())) {
                resetMlg();
            }
            return;
        }

        if (!mlgActive) {
            mlgActive = true;
            mlgClicks = 0;
            mlgClickCooldown = 0;
            mlgPlacedWater = false;
            mlgPickupDelay = 0;
            mlgSwappedThisFall = false;
            if (GhastAutopilot.get().isActive()) {
                GhastAutopilot.get().stopWithAlert(Lang.s("autopilot.alert.fell"));
            }
            if (ElytraAutopilot.get().isActive()) {
                ElytraAutopilot.get().stopWithAlert(Lang.s("autopilot.alert.fell"));
            }
            flashWindow(mc);
        }

        boolean inNether = Level.NETHER.equals(level.dimension());
        Item[] candidates = inNether
                ? new Item[]{Items.POWDER_SNOW_BUCKET, Items.SLIME_BLOCK, Items.HAY_BLOCK, Items.COBWEB}
                : new Item[]{Items.WATER_BUCKET, Items.POWDER_SNOW_BUCKET, Items.SLIME_BLOCK, Items.HAY_BLOCK, Items.COBWEB};

        InteractionHand hand = equipMlgItem(mc, player, candidates);
        if (hand == null || mc.gameMode == null) {
            return;
        }
        mlgHand = hand;
        player.setXRot(90.0f);

        Vec3 eye = player.getEyePosition();
        Vec3 end = eye.add(0.0, -7.0, 0.0);
        BlockHitResult hit = level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
        if (hit.getType() != HitResult.Type.BLOCK) {
            return;
        }

        if (mlgClickCooldown > 0) {
            mlgClickCooldown--;
            return;
        }

        double distToGround = player.getY() - hit.getLocation().y;
        if (distToGround <= 4.5 && mlgClicks < 3 && !player.isInWater()) {
            ItemStack before = player.getItemInHand(hand);
            if (before.is(Items.BUCKET)) {
                mlgPlacedWater = true;
                mlgPickupDelay = 0;
                return;
            }
            boolean isWaterBucket = before.is(Items.WATER_BUCKET);
            if (isWaterBucket) {
                mc.gameMode.useItem(player, hand);
            } else {
                BlockHitResult topHit = new BlockHitResult(hit.getLocation(), Direction.UP, hit.getBlockPos(), false);
                mc.gameMode.useItemOn(player, hand, topHit);
            }
            mlgClicks++;
            mlgClickCooldown = 2;
            if (isWaterBucket && (player.getItemInHand(hand).is(Items.BUCKET) || player.isInWater() || mlgClicks >= 3)) {
                mlgPlacedWater = true;
                mlgPickupDelay = 0;
                player.playSound(SoundEvents.BUCKET_EMPTY, 1.0f, 1.0f);
            }
        }
    }

    private InteractionHand equipMlgItem(Minecraft mc, LocalPlayer player, Item[] candidates) {
        ItemStack off = player.getOffhandItem();
        for (Item item : candidates) {
            if (off.is(item)) {
                return InteractionHand.OFF_HAND;
            }
        }
        for (Item item : candidates) {
            for (int i = 0; i < 9; i++) {
                if (player.getInventory().getItem(i).is(item)) {
                    player.getInventory().setSelectedSlot(i);
                    return InteractionHand.MAIN_HAND;
                }
            }
        }
        if (!mlgSwappedThisFall && mc.gameMode != null) {
            int hotbar = player.getInventory().getSelectedSlot();
            for (Item item : candidates) {
                for (int slot = 9; slot < 36; slot++) {
                    if (player.getInventory().getItem(slot).is(item)) {
                        mc.gameMode.handleContainerInput(
                                player.inventoryMenu.containerId,
                                slot,
                                hotbar,
                                ContainerInput.SWAP,
                                player
                        );
                        mlgSwappedThisFall = true;
                        return InteractionHand.MAIN_HAND;
                    }
                }
            }
        }
        return null;
    }

    private void tickAutoEat(Minecraft mc, LocalPlayer player) {
        if (mc.gameMode == null) {
            return;
        }
        if (eatingNow) {
            eatTicks++;
            boolean stillHungry = player.getFoodData().getFoodLevel() < 20;
            ItemStack cur = player.getInventory().getItem(player.getInventory().getSelectedSlot());
            if (!stillHungry || !isSafeFood(cur) || eatTicks > 45) {
                stopEating(mc);
                return;
            }
            mc.options.keyUse.setDown(true);
            if (!player.isUsingItem()) {
                mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
            }
            return;
        }
        if (player.getFoodData().getFoodLevel() > 14 || player.isCreative() || player.isSpectator()) {
            return;
        }
        int foodSlot = findHotbarFoodSlot(player);
        if (foodSlot < 0) {
            return;
        }
        eatPrevSlot = player.getInventory().getSelectedSlot();
        player.getInventory().setSelectedSlot(foodSlot);
        eatingNow = true;
        eatTicks = 0;
        mc.options.keyUse.setDown(true);
        mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
    }

    private void stopEating(Minecraft mc) {
        if (!eatingNow) {
            return;
        }
        eatingNow = false;
        eatTicks = 0;
        if (mc != null) {
            mc.options.keyUse.setDown(false);
            if (mc.player != null && eatPrevSlot >= 0 && eatPrevSlot < 9) {
                mc.player.getInventory().setSelectedSlot(eatPrevSlot);
            }
        }
        eatPrevSlot = -1;
    }

    private static int findHotbarFoodSlot(LocalPlayer player) {
        for (int i = 0; i < 9; i++) {
            if (isSafeFood(player.getInventory().getItem(i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isSafeFood(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.has(DataComponents.FOOD)) {
            return false;
        }
        Item item = stack.getItem();
        return item != Items.ROTTEN_FLESH
                && item != Items.SPIDER_EYE
                && item != Items.POISONOUS_POTATO
                && item != Items.PUFFERFISH
                && item != Items.CHORUS_FRUIT
                && item != Items.SUSPICIOUS_STEW;
    }

    private static void flashWindow(long handle) {
        try {
            Class<?> sdl = Class.forName("org.lwjgl.sdl.SDLVideo");
            int briefly = sdl.getField("SDL_FLASH_BRIEFLY").getInt(null);
            sdl.getMethod("SDL_FlashWindow", long.class, int.class).invoke(null, handle, briefly);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> glfw = Class.forName("org.lwjgl.glfw.GLFW");
            glfw.getMethod("glfwRequestWindowAttention", long.class).invoke(null, handle);
        } catch (Throwable ignored) {
        }
    }
}

package com.chunkvault.autopilot;

import com.chunkvault.ChunkVaultClient;
import com.chunkvault.Lang;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.save.ContainerContentReader;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.ChunkVaultSettings;
import com.chunkvault.state.RecordingState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Fireworks;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;

public final class ElytraAutopilot {

    public enum State {
        IDLE,
        FLYING,
        AVOIDING,
        ORBIT_WAIT,
        EMERGENCY_LAND,
        REPAIR_LANDING,
        REPAIR_MINING,
        REPAIR_SURFACE,
        REPAIR_TAKEOFF,
        RESTOCK_LANDING,
        RESTOCK_WORK,
        AUTOLOG_LANDING,
        AUTOLOG_WAIT_SAVE,
        PAUSED_ALERT
    }

    private enum RestockStep {
        NONE,
        FIND_SPOT,
        PLACE_ECHEST,
        OPEN_ECHEST,
        TAKE_SHULKER_FROM_ECHEST,
        CLOSE_ECHEST_AFTER_TAKE,
        PLACE_SHULKER,
        OPEN_SHULKER,
        TAKE_ROCKETS,
        CLOSE_SHULKER,
        BREAK_SHULKER,
        PICKUP_SHULKER,
        OPEN_ECHEST_RETURN,
        PUT_SHULKER_IN_ECHEST,
        CLOSE_ECHEST_RETURN,
        BREAK_ECHEST,
        PICKUP_ECHEST,
        FINISH
    }

    public static final double BORDER_MARGIN_ELYTRA = 32.0;
    public static final int MIN_DURABILITY_START = 20;
    public static final int ROCKET_RESERVE = 16;
    private static final int RESTOCK_TARGET_ROCKETS = 256;

    private static final float MAX_YAW_STEP = 8.0f;
    private static final float MAX_PITCH_STEP = 5.0f;
    private static final int ROCKET_COOLDOWN_TICKS = 20;

    private static final int ECO_ROCKET_COOLDOWN_TICKS = 10;
    private static final float ECO_PITCH_STEP = 3.0f;
    private static final float ECO_YAW_STEP = 4.0f;
    private static final float ECO_CRUISE_PITCH = 20.0f;
    private static final float ECO_CLIMB_PITCH = -30.0f;
    private static final float ECO_FAR_CLIMB_PITCH = -40.0f;
    private static final double ECO_DOWN_BAND = 16.0;
    private static final double ECO_UP_BAND = 8.0;

    private static final float NETHER_CRUISE_PITCH = 12.0f;
    private static final float NETHER_CLIMB_PITCH = -24.0f;
    private static final double NETHER_DOWN_BAND = 8.0;
    private static final double NETHER_UP_BAND = 2.0;
    private static final double NETHER_MAX_Y = 121.0;

    private static final int TAKEOFF_TIMEOUT_TICKS = 120;
    private static final int TAKEOFF_BOOST_TICKS = 90;

    private static final ElytraAutopilot INSTANCE = new ElytraAutopilot();

    private volatile State state = State.IDLE;
    private volatile String alertReason = "";
    private volatile BlockPos currentTarget;
    private volatile BlockPos landSeekTarget;
    private volatile double smoothedSpeedBps;

    private boolean savedPauseValid;
    private boolean savedPauseOnLostFocus;
    private boolean ecoFpsApplied;

    private int rocketCooldown;
    private int deployCooldown;
    private int pendingRestoreSlot = -1;
    private boolean glideClimbing;
    private BlockPos landingTarget;
    private boolean orbitAlertActive;
    private int avoidHoldTicks;
    private boolean ecoRecover;
    private int ecoRocketsThisClimb;
    private float evadeHeading;
    private int evadeTicks;
    private boolean takeoffActive;
    private int takeoffTicks;
    private int takeoffBoostTicks;
    private double takeoffStartY;
    private int jumpCooldown;
    private volatile boolean jumpRequested;

    private double lastSpeedX;
    private double lastSpeedZ;
    private boolean hasLastSpeedPos;
    private volatile long flightStartMs;
    private volatile int rocketsFired;

    private int repairTicks;
    private int repairIdleTicks;
    private int mendingWaitTicks;
    private boolean repairFallbackTried;
    private boolean repairAlertAfterSurface;
    private String repairAlertReason = "";
    private boolean repairSurfaceStarted;
    private int repairSkyGotoAttempts;
    private int repairSurfaceTicks;
    private int repairSurfaceIdleTicks;
    private double repairLastX;
    private double repairLastY;
    private double repairLastZ;
    private int savedSilkHotbarSlot = -1;
    private int savedSilkInvSlot = -1;

    private RestockStep restockStep = RestockStep.NONE;
    private boolean restockUseEchest;
    private boolean restockTookFromEchest;
    private boolean enderChestExhausted;
    private BlockPos restockEchestPos;
    private BlockPos restockShulkerPos;
    private int restockStepTicks;
    private int restockTotalTicks;
    private boolean restockBreakingStarted;
    private int restockShulkerSlotBeforeBreak = -1;

    private int autoLogTicks;
    private boolean autoLogSaveTriggered;
    private volatile boolean autoLogSaveDone;

    private ElytraAutopilot() {}

    public static ElytraAutopilot get() {
        return INSTANCE;
    }

    public State state() {
        return state;
    }

    public String alertReason() {
        return alertReason;
    }

    public BlockPos currentTarget() {
        return currentTarget;
    }

    public BlockPos landSeekTarget() {
        return landSeekTarget;
    }

    public void setLandSeekTarget(BlockPos pos) {
        this.landSeekTarget = pos;
    }

    public void clearLandSeekTarget() {
        this.landSeekTarget = null;
    }

    public double smoothedSpeedBps() {
        return smoothedSpeedBps;
    }

    public boolean jumpInput() {
        boolean j = jumpRequested;
        jumpRequested = false;
        return j;
    }

    public double estimatedRocketsPerSecond() {
        long start = flightStartMs;
        int fired = rocketsFired;
        if (start > 0L && fired >= 3) {
            double elapsedSec = (System.currentTimeMillis() - start) / 1000.0;
            if (elapsedSec >= 15.0) {
                return Math.max(0.005, Math.min(1.0, fired / elapsedSec));
            }
        }
        return ChunkVaultSettings.get().autopilotElytraMode() == ElytraFlightMode.GLIDE_HYBRID ? 0.14 : 0.25;
    }

    public static String formatRocketEstimate(long count) {
        if (count < 1000L) {
            return "~" + count;
        }
        return String.format(java.util.Locale.ROOT, "~%.1fk", count / 1000.0);
    }

    public boolean isActive() {
        return state == State.FLYING
                || state == State.AVOIDING
                || state == State.ORBIT_WAIT
                || state == State.EMERGENCY_LAND
                || state == State.REPAIR_LANDING
                || state == State.REPAIR_MINING
                || state == State.REPAIR_SURFACE
                || state == State.REPAIR_TAKEOFF
                || state == State.RESTOCK_LANDING
                || state == State.RESTOCK_WORK
                || state == State.AUTOLOG_LANDING
                || state == State.AUTOLOG_WAIT_SAVE;
    }

    public boolean isFlying() {
        return state == State.FLYING
                || state == State.AVOIDING
                || state == State.ORBIT_WAIT
                || state == State.EMERGENCY_LAND
                || state == State.REPAIR_LANDING
                || state == State.REPAIR_TAKEOFF
                || state == State.RESTOCK_LANDING
                || state == State.AUTOLOG_LANDING;
    }

    public boolean isRepairing() {
        return state == State.REPAIR_LANDING
                || state == State.REPAIR_MINING
                || state == State.REPAIR_SURFACE
                || state == State.REPAIR_TAKEOFF;
    }

    public boolean isRestocking() {
        return state == State.RESTOCK_LANDING || state == State.RESTOCK_WORK;
    }

    public boolean isAutoLogging() {
        return state == State.AUTOLOG_LANDING || state == State.AUTOLOG_WAIT_SAVE;
    }

    public boolean isEnderChestExhausted() {
        return enderChestExhausted;
    }

    public static boolean hasEnchantment(ItemStack stack, ResourceKey<Enchantment> key) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        ItemEnchantments ench = stack.getEnchantments();
        for (Holder<Enchantment> holder : ench.keySet()) {
            if (holder.is(key) && ench.getLevel(holder) > 0) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasMendingElytra(LocalPlayer player) {
        if (player == null) {
            return false;
        }
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        return !chest.isEmpty() && chest.is(Items.ELYTRA) && hasEnchantment(chest, Enchantments.MENDING);
    }

    public static boolean hasNonSilkPickaxe(LocalPlayer player, int minDurability) {
        if (player == null) {
            return false;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(ItemTags.PICKAXES) && !hasEnchantment(st, Enchantments.SILK_TOUCH)) {
                if (!st.isDamageableItem() || (st.getMaxDamage() - st.getDamageValue()) > minDurability) {
                    return true;
                }
            }
        }
        return false;
    }

    public static int findSilkTouchPickaxeSlot(LocalPlayer player, int minDurability) {
        if (player == null) {
            return -1;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(ItemTags.PICKAXES) && hasEnchantment(st, Enchantments.SILK_TOUCH)) {
                if (!st.isDamageableItem() || (st.getMaxDamage() - st.getDamageValue()) > minDurability) {
                    return i;
                }
            }
        }
        return -1;
    }

    public static boolean hasSilkTouchPickaxe(LocalPlayer player, int minDurability) {
        return findSilkTouchPickaxeSlot(player, minDurability) >= 0;
    }

    public static int findEnderChestSlot(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(Items.ENDER_CHEST)) {
                return i;
            }
        }
        return -1;
    }

    public static boolean hasEnderChest(LocalPlayer player) {
        return findEnderChestSlot(player) >= 0;
    }

    public static boolean isFireworkShulker(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !ContainerContentReader.isShulkerStack(stack)) {
            return false;
        }
        ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
        if (contents == null) {
            return false;
        }
        return contents.nonEmptyItemCopyStream().anyMatch(ElytraAutopilot::isSafeFlightRocket);
    }

    public static int findFireworkShulkerSlot(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (isFireworkShulker(st)) {
                return i;
            }
        }
        return -1;
    }

    public static int countEmptyInventorySlots(LocalPlayer player) {
        if (player == null) {
            return 0;
        }
        int empty = 0;
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getItem(i).isEmpty()) {
                empty++;
            }
        }
        return empty;
    }

    public static int elytraRemainingDurability(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.isEmpty() || !chest.is(Items.ELYTRA) || !chest.isDamageableItem()) {
            return -1;
        }
        return Math.max(0, chest.getMaxDamage() - chest.getDamageValue());
    }

    public static int elytraDurabilityPercent(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.isEmpty() || !chest.is(Items.ELYTRA) || !chest.isDamageableItem() || chest.getMaxDamage() <= 0) {
            return -1;
        }
        int rem = Math.max(0, chest.getMaxDamage() - chest.getDamageValue());
        return (int) Math.round(rem * 100.0 / chest.getMaxDamage());
    }

    public static int elytraRepairThreshold() {
        int pct = ChunkVaultSettings.get().autopilotElytraRepairPercent();
        return Math.max(8, (int) Math.round(432.0 * pct / 100.0));
    }

    public static boolean hasUsableElytra(LocalPlayer player, int minDurability) {
        return elytraRemainingDurability(player) > minDurability;
    }

    public static boolean isSafeFlightRocket(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.FIREWORK_ROCKET)) {
            return false;
        }
        Fireworks fw = stack.get(DataComponents.FIREWORKS);
        return fw == null || fw.explosions().isEmpty();
    }

    public static int countSafeRockets(LocalPlayer player) {
        if (player == null) {
            return 0;
        }
        int total = 0;
        ItemStack off = player.getOffhandItem();
        if (isSafeFlightRocket(off)) {
            total += off.getCount();
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (isSafeFlightRocket(st)) {
                total += st.getCount();
            }
        }
        return total;
    }

    public boolean canStartBaritoneRepair(ClientLevel level, LocalPlayer player, ChunkVaultSettings s) {
        boolean dimSupported = Level.OVERWORLD.equals(level.dimension()) || Level.NETHER.equals(level.dimension());
        return s.autopilotBaritoneRepair()
                && dimSupported
                && BaritoneBridge.isAvailable()
                && hasMendingElytra(player)
                && hasNonSilkPickaxe(player, 30);
    }

    public boolean canStartRestock(LocalPlayer player, ChunkVaultSettings s) {
        if (!s.autopilotAutoRestock()) {
            return false;
        }
        return findFireworkShulkerSlot(player) >= 0
                || (!enderChestExhausted && hasEnderChest(player) && hasSilkTouchPickaxe(player, 15));
    }

    public boolean start() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            return false;
        }
        ChunkVaultSettings s = ChunkVaultSettings.get();
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.isEmpty() || !chest.is(Items.ELYTRA)) {
            if (!SafetyMonitor.trySwapSpareElytra(mc, player, 0)) {
                player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.elytra.need_elytra")));
                return false;
            }
        }
        if (!hasUsableElytra(player, elytraRepairThreshold())) {
            if (s.autopilotElytraAutoSwap() && SafetyMonitor.trySwapSpareElytra(mc, player, 25)) {
                player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.swapped")));
            } else if (!canStartBaritoneRepair(level, player, s)) {
                player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.elytra.low_durability")));
                return false;
            }
        }
        if (!ProjectMap.isOpen() || !AreaPlan.isActive()) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.need_area")));
            return false;
        }
        String dim = level.dimension().identifier().toString();
        if (!dim.equals(AreaPlan.dimension())) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.wrong_dim")));
            return false;
        }

        if (s.autopilotRouteMode() == RouteMode.STRUCTURES) {
            if (!s.autopilotStructureType().requiredDimension().equals(dim)) {
                String msgKey = s.autopilotStructureType() == StructureTargetType.STRONGHOLDS
                        ? "autopilot.structures.need_overworld" : "autopilot.structures.need_end";
                player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s(msgKey)));
                return false;
            }
            if (!s.autopilotStructureSeedSet()) {
                player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.structures.need_seed")));
                return false;
            }
        }

        boolean grounded = !player.isFallFlying() && (player.onGround() || player.isInWater());
        boolean needRepair = !hasUsableElytra(player, elytraRepairThreshold());
        int rockets = countSafeRockets(player);
        boolean needRestock = rockets <= ROCKET_RESERVE && canStartRestock(player, s);
        int ceilNeed = Level.NETHER.equals(level.dimension()) ? 16 : 8;
        boolean ceilingBlocked = grounded && !isCeilingClear(level, player.getX(), player.getY(), player.getZ(), ceilNeed);

        if (grounded && rockets < 1 && !needRestock) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.elytra.alert.no_rockets")));
            return false;
        }
        if (grounded && ceilingBlocked && !needRepair && !needRestock && !BaritoneBridge.isAvailable()) {
            player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.takeoff_blocked")));
            return false;
        }

        if (GhastAutopilot.get().isActive()) {
            GhastAutopilot.get().stop();
        }

        RoutePlanner.get().configure(s.autopilotRouteMode(), s.autopilotOverlap());
        RoutePlanner.get().reset();

        enderChestExhausted = false;
        alertReason = "";
        currentTarget = null;
        landSeekTarget = null;
        landingTarget = null;
        orbitAlertActive = false;
        avoidHoldTicks = 0;
        rocketCooldown = 0;
        deployCooldown = 0;
        pendingRestoreSlot = -1;
        glideClimbing = false;
        ecoRecover = false;
        ecoRocketsThisClimb = 0;
        evadeTicks = 0;
        takeoffActive = false;
        takeoffTicks = 0;
        takeoffBoostTicks = 0;
        jumpCooldown = 0;
        jumpRequested = false;
        hasLastSpeedPos = false;
        smoothedSpeedBps = 0.0;
        flightStartMs = System.currentTimeMillis();
        rocketsFired = 0;

        if (s.autopilotNoPauseBg() && !savedPauseValid) {
            savedPauseOnLostFocus = mc.options.pauseOnLostFocus;
            savedPauseValid = true;
            mc.options.pauseOnLostFocus = false;
        }

        if (grounded && needRestock) {
            restockUseEchest = findFireworkShulkerSlot(player) < 0;
            beginRestockWork(player);
            return true;
        }
        if (grounded && needRepair && canStartBaritoneRepair(level, player, s)) {
            beginRepairMining(mc, level, player);
            return true;
        }
        if (grounded && ceilingBlocked && BaritoneBridge.isAvailable()) {
            enterRepairSurface(mc, level, player);
            return true;
        }

        takeoffActive = grounded;
        if (!player.isFallFlying() && !player.onGround() && player.getDeltaMovement().y < -0.15) {
            sendStartFallFlying(mc, player);
        }

        state = State.FLYING;
        player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                + Lang.s("autopilot.elytra.started",
                Lang.s("autopilot.mode." + s.autopilotRouteMode().id()),
                s.autopilotTargetY(dim))));
        return true;
    }

    public void stop() {
        SafetyMonitor.get().disarmMlg();
        stopInternal(State.IDLE, "", true);
    }

    public void stopWithAlert(String reason) {
        stopInternal(State.PAUSED_ALERT, reason == null ? "" : reason, true);
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.6f);
            mc.player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.alert", alertReason)));
        }
        SafetyMonitor.flashWindow(mc);
    }

    public void beginOrbitAlert(String reason) {
        if (!isActive()) {
            return;
        }
        orbitAlertActive = true;
        alertReason = reason == null ? "" : reason;
        landingTarget = null;
        state = State.ORBIT_WAIT;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.6f);
            if (!alertReason.isEmpty()) {
                mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.alert", alertReason)));
            }
        }
        SafetyMonitor.flashWindow(mc);
    }

    public void beginEmergencyLanding(BlockPos spot, String reason) {
        if (spot == null) {
            beginOrbitAlert(reason);
            return;
        }
        landSeekTarget = null;
        landingTarget = spot;
        orbitAlertActive = false;
        alertReason = reason == null ? "" : reason;
        state = State.EMERGENCY_LAND;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.7f);
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s("autopilot.landing_start", spot.getX(), spot.getY(), spot.getZ())));
        }
        SafetyMonitor.flashWindow(mc);
    }

    public void beginRepairLanding(BlockPos spot) {
        if (spot == null) {
            beginOrbitAlert(Lang.s("autopilot.elytra.repair.no_land"));
            return;
        }
        landSeekTarget = null;
        landingTarget = spot;
        orbitAlertActive = false;
        alertReason = "";
        repairTicks = 0;
        repairIdleTicks = 0;
        mendingWaitTicks = 0;
        repairFallbackTried = false;
        repairAlertAfterSurface = false;
        repairAlertReason = "";
        repairSurfaceStarted = false;
        repairSkyGotoAttempts = 0;
        repairSurfaceTicks = 0;
        repairSurfaceIdleTicks = 0;
        restockStep = RestockStep.NONE;
        restockUseEchest = false;
        restockTookFromEchest = false;
        restockEchestPos = null;
        restockShulkerPos = null;
        restockStepTicks = 0;
        restockTotalTicks = 0;
        restockBreakingStarted = false;
        restockShulkerSlotBeforeBreak = -1;
        autoLogTicks = 0;
        autoLogSaveTriggered = false;
        autoLogSaveDone = false;
        state = State.REPAIR_LANDING;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.85f);
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s("autopilot.elytra.repair.landing", spot.getX(), spot.getY(), spot.getZ())));
        }
    }

    public void beginRestockLanding(BlockPos spot, boolean useEnderChest) {
        if (spot == null) {
            beginOrbitAlert(Lang.s("autopilot.elytra.restock.no_land"));
            return;
        }
        landSeekTarget = null;
        landingTarget = spot;
        orbitAlertActive = false;
        alertReason = "";
        restockStep = RestockStep.NONE;
        restockUseEchest = useEnderChest;
        restockTookFromEchest = false;
        restockEchestPos = null;
        restockShulkerPos = null;
        restockStepTicks = 0;
        restockTotalTicks = 0;
        restockBreakingStarted = false;
        restockShulkerSlotBeforeBreak = -1;
        state = State.RESTOCK_LANDING;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.9f);
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s("autopilot.elytra.restock.landing", spot.getX(), spot.getY(), spot.getZ())));
        }
    }

    public void beginAutoLogLanding(BlockPos spot) {
        if (spot == null) {
            beginAutoLogWaitSave();
            return;
        }
        landSeekTarget = null;
        landingTarget = spot;
        orbitAlertActive = false;
        alertReason = "";
        autoLogTicks = 0;
        autoLogSaveTriggered = false;
        autoLogSaveDone = false;
        state = State.AUTOLOG_LANDING;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.65f);
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s("autopilot.elytra.autolog.landing", spot.getX(), spot.getY(), spot.getZ())));
        }
        SafetyMonitor.flashWindow(mc);
    }

    public void beginAutoLogWaitSave() {
        landingTarget = null;
        orbitAlertActive = false;
        autoLogTicks = 0;
        autoLogSaveTriggered = false;
        autoLogSaveDone = false;
        state = State.AUTOLOG_WAIT_SAVE;
    }

    public void toggle() {
        if (isActive()) {
            stop();
        } else {
            start();
        }
    }

    public void onDisconnect() {
        enderChestExhausted = false;
        stopInternal(State.IDLE, "", false);
        RoutePlanner.get().reset();
    }

    private void stopInternal(State nextState, String reason, boolean notify) {
        State prevState = state;
        boolean wasActive = isActive();
        state = nextState;
        alertReason = reason;
        landSeekTarget = null;
        currentTarget = null;
        landingTarget = null;
        orbitAlertActive = false;
        avoidHoldTicks = 0;
        glideClimbing = false;
        ecoRecover = false;
        evadeTicks = 0;
        takeoffActive = false;
        takeoffBoostTicks = 0;
        jumpRequested = false;
        repairTicks = 0;
        repairIdleTicks = 0;
        mendingWaitTicks = 0;
        repairFallbackTried = false;
        repairAlertAfterSurface = false;
        repairAlertReason = "";
        repairSurfaceStarted = false;
        repairSkyGotoAttempts = 0;
        repairSurfaceTicks = 0;
        repairSurfaceIdleTicks = 0;

        if (prevState == State.REPAIR_MINING || prevState == State.REPAIR_SURFACE) {
            BaritoneBridge.stop();
        }

        Minecraft mc = Minecraft.getInstance();
        restoreSilkTouchPickaxe(mc);
        restorePendingSlot(mc);
        restoreBackgroundOptions(mc);

        if (notify && wasActive && nextState == State.IDLE && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.stopped")));
        }
    }

    private void restorePendingSlot(Minecraft mc) {
        if (pendingRestoreSlot >= 0 && pendingRestoreSlot < 9 && mc != null && mc.player != null) {
            mc.player.getInventory().setSelectedSlot(pendingRestoreSlot);
        }
        pendingRestoreSlot = -1;
    }

    private void restoreBackgroundOptions(Minecraft mc) {
        if (mc == null) {
            return;
        }
        if (savedPauseValid) {
            mc.options.pauseOnLostFocus = savedPauseOnLostFocus;
            savedPauseValid = false;
        }
        if (ecoFpsApplied) {
            mc.getFramerateLimitTracker().setFramerateLimit(mc.options.framerateLimit().get());
            ecoFpsApplied = false;
        }
    }

    private void updateEcoFps(Minecraft mc, ChunkVaultSettings s) {
        if (s.autopilotEcoFps() && !mc.isWindowActive()) {
            if (!ecoFpsApplied) {
                mc.getFramerateLimitTracker().setFramerateLimit(20);
                ecoFpsApplied = true;
            }
        } else if (ecoFpsApplied) {
            mc.getFramerateLimitTracker().setFramerateLimit(mc.options.framerateLimit().get());
            ecoFpsApplied = false;
        }
    }

    public void tick(Minecraft mc) {
        if (mc == null) {
            return;
        }
        restorePendingSlot(mc);
        if (!isActive()) {
            if (ecoFpsApplied || savedPauseValid) {
                restoreBackgroundOptions(mc);
            }
            return;
        }

        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            stopInternal(State.IDLE, "", false);
            return;
        }

        ChunkVaultSettings s = ChunkVaultSettings.get();
        updateEcoFps(mc, s);

        if (rocketCooldown > 0) {
            rocketCooldown--;
        }
        if (deployCooldown > 0) {
            deployCooldown--;
        }

        if (state == State.REPAIR_MINING) {
            tickRepairMining(mc, level, player);
            return;
        }
        if (state == State.REPAIR_SURFACE) {
            tickRepairSurface(mc, level, player);
            return;
        }
        if (state == State.RESTOCK_WORK) {
            tickRestockWork(mc, level, player);
            return;
        }
        if (state == State.AUTOLOG_WAIT_SAVE) {
            tickAutoLogWaitSave(mc, player);
            return;
        }

        if (player.isInWater() && !player.isFallFlying()) {
            if (state == State.REPAIR_LANDING) {
                beginRepairMining(mc, level, player);
                return;
            }
            if (state == State.RESTOCK_LANDING) {
                beginRestockWork(player);
                return;
            }
            if (state == State.AUTOLOG_LANDING) {
                beginAutoLogWaitSave();
                return;
            }
            if (state == State.EMERGENCY_LAND) {
                stopWithAlert(alertReason.isEmpty() ? Lang.s("autopilot.landed") : alertReason);
                return;
            }
        }

        if (player.onGround() && !player.isFallFlying()) {
            if (state == State.REPAIR_LANDING) {
                beginRepairMining(mc, level, player);
                return;
            }
            if (state == State.RESTOCK_LANDING) {
                beginRestockWork(player);
                return;
            }
            if (state == State.AUTOLOG_LANDING) {
                beginAutoLogWaitSave();
                return;
            }
            if (takeoffActive || state == State.REPAIR_TAKEOFF) {
                takeoffActive = true;
                tickTakeoffGround(player);
                return;
            }
            stopInternal(State.IDLE, "", true);
            return;
        }

        if (!player.isFallFlying()) {
            if (!player.onGround() && deployCooldown == 0) {
                double velY = player.getDeltaMovement().y;
                if (takeoffActive && velY < 0.08) {
                    sendStartFallFlying(mc, player);
                    deployCooldown = 3;
                } else if (!takeoffActive && velY < -0.15) {
                    sendStartFallFlying(mc, player);
                    deployCooldown = 6;
                }
            }
            return;
        }

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        if (hasLastSpeedPos) {
            double stepDist = Math.hypot(px - lastSpeedX, pz - lastSpeedZ);
            if (stepDist < 15.0) {
                double instBps = stepDist * 20.0;
                smoothedSpeedBps = smoothedSpeedBps <= 0.01 ? instBps : (smoothedSpeedBps * 0.85 + instBps * 0.15);
            }
        }
        lastSpeedX = px;
        lastSpeedZ = pz;
        hasLastSpeedPos = true;

        Vec3 vel = player.getDeltaMovement();
        double horizSpeedBps = Math.hypot(vel.x, vel.z) * 20.0;
        String dim = level.dimension().identifier().toString();
        int targetY = s.autopilotTargetY(dim);
        boolean nether = Level.NETHER.identifier().toString().equals(dim);

        if (takeoffActive || state == State.REPAIR_TAKEOFF) {
            takeoffActive = false;
            takeoffBoostTicks = TAKEOFF_BOOST_TICKS;
            takeoffStartY = py;
            state = State.FLYING;
            player.setXRot(-45.0f);
            tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
        }

        if ((state == State.EMERGENCY_LAND || state == State.REPAIR_LANDING
                || state == State.RESTOCK_LANDING || state == State.AUTOLOG_LANDING) && landingTarget != null) {
            tickEmergencyLanding(mc, level, player, px, py, pz, horizSpeedBps);
            return;
        }

        if (orbitAlertActive) {
            tickOrbit(mc, level, player, py, targetY, horizSpeedBps);
            return;
        }

        if (takeoffBoostTicks > 0) {
            takeoffBoostTicks--;
            state = State.FLYING;
            easePitch(player, -50.0f, 6.0f);
            if (player.getXRot() <= -30.0f && horizSpeedBps < 30.0) {
                tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
            }
            double needGain = nether ? 10.0 : 25.0;
            if (py - takeoffStartY >= needGain && horizSpeedBps >= 16.0) {
                takeoffBoostTicks = 0;
            }
            return;
        }

        RoutePlanner planner = RoutePlanner.get();
        planner.configure(s.autopilotRouteMode(), s.autopilotOverlap());
        BlockPos target;
        if (landSeekTarget != null) {
            double ldx = landSeekTarget.getX() + 0.5 - px;
            double ldz = landSeekTarget.getZ() + 0.5 - pz;
            if (ldx * ldx + ldz * ldz < 32.0 * 32.0) {
                landSeekTarget = null;
                target = planner.currentTarget(mc, level, px, pz, targetY);
            } else {
                target = new BlockPos(landSeekTarget.getX(), targetY, landSeekTarget.getZ());
            }
        } else {
            target = planner.currentTarget(mc, level, px, pz, targetY);
        }

        if (target == null) {
            if (planner.isWaitingForStructures()) {
                currentTarget = null;
                state = State.ORBIT_WAIT;
                tickOrbit(mc, level, player, py, targetY, horizSpeedBps);
                return;
            }
            if (planner.isCompleted()) {
                if (AreaPlan.isAutoStop() && RecordingState.get().isActive()) {
                    ChunkVaultClient.stopRecording();
                }
                if (Level.END.identifier().toString().equals(dim)) {
                    beginOrbitAlert(Lang.s("autopilot.completed"));
                } else {
                    stopInternal(State.IDLE, "", false);
                    player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.completed")));
                    SafetyMonitor.flashWindow(mc);
                }
                return;
            }
            stop();
            return;
        }

        currentTarget = target;

        double dx = target.getX() + 0.5 - px;
        double dz = target.getZ() + 0.5 - pz;
        float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float curYaw = player.getYRot();

        double curRad = Math.toRadians(curYaw);
        double curDirX = -Math.sin(curRad);
        double curDirZ = Math.cos(curRad);

        if (!RoutePlanner.isInsideSafeBorder(level, px + curDirX * BORDER_MARGIN_ELYTRA,
                pz + curDirZ * BORDER_MARGIN_ELYTRA, BORDER_MARGIN_ELYTRA)) {
            WorldBorder wb = level.getWorldBorder();
            double safeX = RoutePlanner.clampXToBorder(wb, px, BORDER_MARGIN_ELYTRA + 16.0);
            double safeZ = RoutePlanner.clampZToBorder(wb, pz, BORDER_MARGIN_ELYTRA + 16.0);
            float inwardYaw = (float) Math.toDegrees(Math.atan2(-(safeX - px), safeZ - pz));
            turnYawSmooth(player, inwardYaw, MAX_YAW_STEP);
            smoothPitch(player, -4.0f);
            if (horizSpeedBps < 18.0 || targetY - py > 6.0) {
                tryFireSafeRocket(mc, level, player);
            }
            state = State.AVOIDING;
            return;
        }

        boolean eco = s.autopilotElytraMode() == ElytraFlightMode.GLIDE_HYBRID;
        float nextYaw = eco
                ? computeEasedYaw(curYaw, desiredYaw, ECO_YAW_STEP)
                : computeSmoothYaw(curYaw, desiredYaw, MAX_YAW_STEP);
        double nextRad = Math.toRadians(nextYaw);
        double dirX = -Math.sin(nextRad);
        double dirZ = Math.cos(nextRad);

        if (!isAheadChunksLoaded(level, px, pz, dirX, dirZ)) {
            state = State.ORBIT_WAIT;
            tickOrbit(mc, level, player, py, targetY, horizSpeedBps);
            return;
        }

        double scanMax = nether ? Mth.clamp(horizSpeedBps * 1.6, 40.0, 72.0) : 42.0;
        double scanHalfW = nether ? 3.0 : 2.0;
        int scanDown = nether ? -3 : -2;
        int scanUp = nether ? 4 : 3;
        boolean obstacleAhead = false;
        if (nether && evadeTicks > 0) {
            evadeTicks--;
            double er = Math.toRadians(evadeHeading);
            if (scanCorridorBlocked(level, px, py, pz, -Math.sin(er), Math.cos(er),
                    10.0, scanMax, scanHalfW, scanDown, scanUp)) {
                float side = Mth.wrapDegrees(desiredYaw - evadeHeading) >= 0.0f ? 1.0f : -1.0f;
                float off = findClearYawOffset(level, px, py, pz, evadeHeading, side, scanMax, scanHalfW);
                if (Float.isNaN(off)) {
                    evadeTicks = 0;
                    obstacleAhead = true;
                } else {
                    evadeHeading = Mth.wrapDegrees(evadeHeading + off);
                    evadeTicks = 14;
                }
            }
            if (evadeTicks > 0) {
                state = State.AVOIDING;
                player.setYRot(computeEasedYaw(curYaw, evadeHeading, 6.0f));
                easePitch(player, 6.0f, ECO_PITCH_STEP);
                if (horizSpeedBps < 16.0) {
                    tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
                }
                return;
            }
        } else {
            obstacleAhead = scanCorridorBlocked(level, px, py, pz, dirX, dirZ,
                    10.0, scanMax, scanHalfW, scanDown, scanUp);
            if (obstacleAhead && nether) {
                float side = Mth.wrapDegrees(desiredYaw - nextYaw) >= 0.0f ? 1.0f : -1.0f;
                float off = findClearYawOffset(level, px, py, pz, nextYaw, side, scanMax, scanHalfW);
                if (!Float.isNaN(off)) {
                    evadeHeading = Mth.wrapDegrees(nextYaw + off);
                    evadeTicks = 14;
                    state = State.AVOIDING;
                    player.setYRot(computeEasedYaw(curYaw, evadeHeading, 6.0f));
                    easePitch(player, 6.0f, ECO_PITCH_STEP);
                    return;
                }
            }
        }
        if (obstacleAhead || avoidHoldTicks > 0) {
            if (obstacleAhead) {
                avoidHoldTicks = 8;
            } else {
                avoidHoldTicks--;
            }
            state = State.AVOIDING;
            player.setYRot(nextYaw);
            smoothPitch(player, -40.0f);
            tryFireSafeRocket(mc, level, player);
            return;
        }

        state = State.FLYING;
        player.setYRot(nextYaw);

        double dy = targetY - py;
        if (eco) {
            tickGlideHybrid(mc, level, player, py, targetY, horizSpeedBps, nether);
        } else {
            tickRocketCruise(mc, level, player, s, dy, horizSpeedBps);
        }
    }

    private void tickRocketCruise(Minecraft mc, ClientLevel level, LocalPlayer player,
                                  ChunkVaultSettings s, double dy, double horizSpeedBps) {
        float desiredPitch;
        if (dy > 4.0) {
            desiredPitch = -Mth.clamp((float) (dy * 1.1), 6.0f, 32.0f);
        } else if (dy < -4.0) {
            desiredPitch = Mth.clamp((float) (-dy * 0.7), 3.0f, 18.0f);
        } else {
            desiredPitch = -1.5f;
        }
        smoothPitch(player, desiredPitch);
        double minCruiseSpeed = s.autopilotElytraSpeed();
        if (horizSpeedBps < minCruiseSpeed || dy > 6.0) {
            tryFireSafeRocket(mc, level, player);
        }
    }

    private void tickGlideHybrid(Minecraft mc, ClientLevel level, LocalPlayer player,
                                 double py, int targetY, double hs, boolean nether) {
        float cruisePitch = nether ? NETHER_CRUISE_PITCH : ECO_CRUISE_PITCH;
        float climbPitch = nether ? NETHER_CLIMB_PITCH : ECO_CLIMB_PITCH;
        double downBand = nether ? NETHER_DOWN_BAND : ECO_DOWN_BAND;
        double upBand = nether ? NETHER_UP_BAND : ECO_UP_BAND;
        double dy = targetY - py;
        double endY = targetY + upBand;
        if (nether) {
            endY = Math.min(endY, NETHER_MAX_Y - 14.0);
        }
        boolean farBelow = dy > 28.0;
        boolean canClimb = !nether || isCeilingClear(level, player.getX(), py, player.getZ(), 12);

        if (ecoRecover && hs >= 32.0) {
            ecoRecover = false;
        }
        if (!glideClimbing && !ecoRecover && canClimb && dy > downBand) {
            glideClimbing = true;
            ecoRocketsThisClimb = 0;
        }
        if (glideClimbing) {
            boolean reached = py > endY && !farBelow;
            boolean stalled = !farBelow && hs < 14.0 && !isRocketActive(level, player);
            if (reached || stalled || !canClimb) {
                glideClimbing = false;
                if (stalled) {
                    ecoRecover = true;
                }
            }
        }

        float desiredPitch;
        if (ecoRecover) {
            desiredPitch = 24.0f;
        } else if (glideClimbing) {
            desiredPitch = farBelow ? ECO_FAR_CLIMB_PITCH : climbPitch;
        } else {
            desiredPitch = cruisePitch;
        }
        if (nether && py > NETHER_MAX_Y - 6.0) {
            desiredPitch = Math.max(desiredPitch, 18.0f);
        }
        easePitch(player, desiredPitch, ECO_PITCH_STEP);

        boolean wantRocket = false;
        if (glideClimbing && player.getXRot() <= -12.0f) {
            if (farBelow) {
                wantRocket = hs < 30.0;
            } else {
                wantRocket = (ecoRocketsThisClimb == 0 || hs < 27.0) && py < endY - 3.0;
            }
        }
        if (hs < 9.0) {
            wantRocket = true;
        }
        if (wantRocket && tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS)) {
            ecoRocketsThisClimb++;
        }
    }

    private void tickTakeoffGround(LocalPlayer player) {
        takeoffTicks++;
        if (takeoffTicks > TAKEOFF_TIMEOUT_TICKS) {
            takeoffActive = false;
            stopWithAlert(Lang.s("autopilot.elytra.takeoff_failed"));
            return;
        }
        if (takeoffTicks == 1) {
            player.setXRot(-50.0f);
        }
        if (jumpCooldown > 0) {
            jumpCooldown--;
            return;
        }
        jumpRequested = true;
        jumpCooldown = 14;
    }

    private void tickOrbit(Minecraft mc, ClientLevel level, LocalPlayer player,
                           double py, int targetY, double horizSpeedBps) {
        player.setYRot(Mth.wrapDegrees(player.getYRot() + 5.0f));
        double dy = targetY - py;
        float desiredPitch;
        if (dy > 4.0) {
            desiredPitch = -Mth.clamp((float) (dy * 1.0), 6.0f, 24.0f);
        } else if (dy < -6.0) {
            desiredPitch = Mth.clamp((float) (-dy * 0.5), 2.0f, 12.0f);
        } else {
            desiredPitch = -2.0f;
        }
        smoothPitch(player, desiredPitch);
        if (horizSpeedBps < 16.0 || dy > 8.0) {
            tryFireSafeRocket(mc, level, player);
        }
    }

    private void tickEmergencyLanding(Minecraft mc, ClientLevel level, LocalPlayer player,
                                      double px, double py, double pz, double horizSpeedBps) {
        if (landingTarget == null) {
            beginOrbitAlert(alertReason);
            return;
        }
        double dx = landingTarget.getX() + 0.5 - px;
        double dz = landingTarget.getZ() + 0.5 - pz;
        double dist = Math.hypot(dx, dz);
        double heightAbove = py - (landingTarget.getY() + 1.0);
        double velY = player.getDeltaMovement().y;

        if (heightAbove <= 4.0) {
            if (dist > 5.0) {
                float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                turnYawSmooth(player, desiredYaw, 18.0f);
            } else if (velY < -0.45 || horizSpeedBps > 9.0) {
                player.setYRot(Mth.wrapDegrees(player.getYRot() + 18.0f));
            }
            if (velY < -0.45) {
                stepPitch(player, -30.0f, 12.0f);
            } else {
                stepPitch(player, -6.0f, 8.0f);
            }
            return;
        }

        if (dist > 20.0) {
            float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            turnYawSmooth(player, desiredYaw, MAX_YAW_STEP);
            float desiredPitch;
            if (heightAbove > 45.0) {
                desiredPitch = Mth.clamp((float) (heightAbove * 0.45), 18.0f, 38.0f);
            } else {
                desiredPitch = heightAbove > 16.0 ? 14.0f : 4.0f;
            }
            smoothPitch(player, desiredPitch);
            if (horizSpeedBps < 14.0 && dist > 40.0 && heightAbove < 25.0) {
                tryFireSafeRocket(mc, level, player);
            }
            return;
        }

        if (heightAbove > 20.0) {
            if (dist > 10.0) {
                float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                turnYawSmooth(player, desiredYaw, 20.0f);
            } else {
                player.setYRot(Mth.wrapDegrees(player.getYRot() + 20.0f));
            }
            stepPitch(player, 50.0f, 7.0f);
            return;
        }

        double centerTol = heightAbove <= 12.0 ? 5.0 : 12.0;
        if (dist > centerTol) {
            float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            turnYawSmooth(player, desiredYaw, 16.0f);
        } else {
            player.setYRot(Mth.wrapDegrees(player.getYRot() + 16.0f));
        }
        if (velY < -0.55 || horizSpeedBps > 16.0) {
            stepPitch(player, -26.0f, 9.0f);
        } else {
            float desiredPitch = heightAbove > 9.0 ? 10.0f : -4.0f;
            stepPitch(player, desiredPitch, 6.0f);
        }
    }


    private void beginRepairMining(Minecraft mc, ClientLevel level, LocalPlayer player) {
        landingTarget = null;
        preparePickaxeForMining(mc, player);
        repairTicks = 0;
        repairIdleTicks = 0;
        mendingWaitTicks = 0;
        repairFallbackTried = false;
        repairAlertAfterSurface = false;
        repairAlertReason = "";
        state = State.REPAIR_MINING;

        boolean nether = Level.NETHER.equals(level.dimension());
        String cmd = nether ? "mine nether_quartz_ore" : "mine coal_ore deepslate_coal_ore";
        if (!BaritoneBridge.execute(cmd)) {
            restoreSilkTouchPickaxe(mc);
            stopWithAlert(Lang.s("autopilot.elytra.repair.baritone_error"));
            return;
        }
        player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.repair.mining")));
    }

    private void tickRepairMining(Minecraft mc, ClientLevel level, LocalPlayer player) {
        repairTicks++;
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        int pct = elytraDurabilityPercent(player);
        boolean repaired = !chest.isEmpty() && chest.is(Items.ELYTRA) && (pct >= 98 || chest.getDamageValue() <= 4);
        if (repaired) {
            mendingWaitTicks++;
            if (mendingWaitTicks >= 20) {
                BaritoneBridge.stop();
                restoreSilkTouchPickaxe(mc);
                enterRepairSurface(mc, level, player);
            }
            return;
        }

        if (repairTicks > 9600) {
            BaritoneBridge.stop();
            restoreSilkTouchPickaxe(mc);
            repairAlertAfterSurface = true;
            repairAlertReason = Lang.s("autopilot.elytra.repair.timeout");
            enterRepairSurface(mc, level, player);
            return;
        }

        if (BaritoneBridge.isBusy()) {
            repairIdleTicks = 0;
            return;
        }

        repairIdleTicks++;
        boolean nether = Level.NETHER.equals(level.dimension());
        if (!nether && !repairFallbackTried && repairIdleTicks >= 30) {
            repairFallbackTried = true;
            repairIdleTicks = 0;
            BaritoneBridge.execute("mine redstone_ore deepslate_redstone_ore lapis_ore deepslate_lapis_ore");
            return;
        }

        if (repairIdleTicks >= 60) {
            BaritoneBridge.stop();
            restoreSilkTouchPickaxe(mc);
            if (pct < 50) {
                repairAlertAfterSurface = true;
                repairAlertReason = Lang.s("autopilot.elytra.repair.no_ore");
            }
            enterRepairSurface(mc, level, player);
        }
    }

    private void enterRepairSurface(Minecraft mc, ClientLevel level, LocalPlayer player) {
        repairSurfaceStarted = false;
        repairSkyGotoAttempts = 0;
        repairSurfaceTicks = 0;
        repairSurfaceIdleTicks = 0;
        repairLastX = player.getX();
        repairLastY = player.getY();
        repairLastZ = player.getZ();
        state = State.REPAIR_SURFACE;
        player.sendSystemMessage(Component.literal("§b[ChunkVault] " + Lang.s("autopilot.elytra.repair.surfacing")));
    }

    private void tickRepairSurface(Minecraft mc, ClientLevel level, LocalPlayer player) {
        repairSurfaceTicks++;
        if (isOpenTakeoffSpot(level, player)) {
            BaritoneBridge.stop();
            if (repairAlertAfterSurface) {
                stopWithAlert(repairAlertReason.isEmpty() ? Lang.s("autopilot.elytra.repair.timeout") : repairAlertReason);
                return;
            }
            if (countSafeRockets(player) < 1) {
                stopWithAlert(Lang.s("autopilot.elytra.alert.no_rockets"));
                return;
            }
            if (!hasUsableElytra(player, elytraRepairThreshold())) {
                stopWithAlert(Lang.s("autopilot.elytra.alert.durability"));
                return;
            }
            state = State.REPAIR_TAKEOFF;
            takeoffActive = true;
            takeoffTicks = 0;
            jumpCooldown = 0;
            jumpRequested = false;
            player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.elytra.repair.takeoff")));
            return;
        }

        if (repairSurfaceTicks > 3600) {
            BaritoneBridge.stop();
            stopWithAlert(Lang.s("autopilot.elytra.repair.surface_failed"));
            return;
        }

        boolean nether = Level.NETHER.equals(level.dimension());
        if (!repairSurfaceStarted) {
            repairSurfaceStarted = true;
            repairSurfaceIdleTicks = 0;
            if (!nether) {
                BaritoneBridge.execute("surface");
            } else {
                BlockPos pad = findNearestOpenSkyPad(level, player, 0, 32);
                if (pad != null) {
                    repairSkyGotoAttempts = 1;
                    BaritoneBridge.execute("goto " + pad.getX() + " " + pad.getY() + " " + pad.getZ());
                } else {
                    BaritoneBridge.stop();
                    stopWithAlert(Lang.s("autopilot.elytra.repair.surface_failed"));
                }
            }
            return;
        }

        double movedSq = Math.pow(player.getX() - repairLastX, 2)
                + Math.pow(player.getY() - repairLastY, 2)
                + Math.pow(player.getZ() - repairLastZ, 2);
        if (movedSq > 0.04) {
            repairLastX = player.getX();
            repairLastY = player.getY();
            repairLastZ = player.getZ();
            repairSurfaceIdleTicks = 0;
            return;
        }

        if (BaritoneBridge.isBusy()) {
            repairSurfaceIdleTicks = 0;
            return;
        }

        repairSurfaceIdleTicks++;
        int waitNeeded = repairSkyGotoAttempts == 0 ? 60 : 120;
        if (repairSurfaceIdleTicks >= waitNeeded) {
            if (repairSkyGotoAttempts < 3) {
                int minR = repairSkyGotoAttempts * 8;
                repairSkyGotoAttempts++;
                repairSurfaceIdleTicks = 0;
                BlockPos pad = findNearestOpenSkyPad(level, player, minR, 64);
                if (pad != null) {
                    BaritoneBridge.execute("goto " + pad.getX() + " " + pad.getY() + " " + pad.getZ());
                } else {
                    BaritoneBridge.stop();
                    stopWithAlert(Lang.s("autopilot.elytra.repair.surface_failed"));
                }
            } else {
                BaritoneBridge.stop();
                stopWithAlert(Lang.s("autopilot.elytra.repair.surface_failed"));
            }
        }
    }

    private void preparePickaxeForMining(Minecraft mc, LocalPlayer player) {
        if (mc.gameMode == null) {
            return;
        }
        int nonSilkHotbar = -1;
        int silkHotbar = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(ItemTags.PICKAXES)) {
                if (hasEnchantment(st, Enchantments.SILK_TOUCH)) {
                    if (silkHotbar < 0) {
                        silkHotbar = i;
                    }
                } else if (!st.isDamageableItem() || (st.getMaxDamage() - st.getDamageValue()) > 30) {
                    if (nonSilkHotbar < 0) {
                        nonSilkHotbar = i;
                    }
                }
            }
        }

        int nonSilkInv = -1;
        for (int slot = 9; slot < 36; slot++) {
            ItemStack st = player.getInventory().getItem(slot);
            if (!st.isEmpty() && st.is(ItemTags.PICKAXES) && !hasEnchantment(st, Enchantments.SILK_TOUCH)) {
                if (!st.isDamageableItem() || (st.getMaxDamage() - st.getDamageValue()) > 30) {
                    nonSilkInv = slot;
                    break;
                }
            }
        }

        if (silkHotbar >= 0 && nonSilkInv >= 0) {
            swapInventoryAndHotbar(mc, player, nonSilkInv, silkHotbar);
            savedSilkInvSlot = nonSilkInv;
            savedSilkHotbarSlot = silkHotbar;
            return;
        }

        if (silkHotbar >= 0 && nonSilkHotbar >= 0) {
            int swapInv = -1;
            for (int slot = 9; slot < 36; slot++) {
                ItemStack st = player.getInventory().getItem(slot);
                if (st.isEmpty() || (!st.is(ItemTags.PICKAXES) && !st.is(ItemTags.SWORDS))) {
                    swapInv = slot;
                    break;
                }
            }
            if (swapInv >= 0) {
                swapInventoryAndHotbar(mc, player, swapInv, silkHotbar);
                savedSilkInvSlot = swapInv;
                savedSilkHotbarSlot = silkHotbar;
            }
            return;
        }

        if (nonSilkHotbar < 0 && nonSilkInv >= 0) {
            int targetHotbar = 8;
            for (int i = 0; i < 9; i++) {
                if (player.getInventory().getItem(i).isEmpty()) {
                    targetHotbar = i;
                    break;
                }
            }
            swapInventoryAndHotbar(mc, player, nonSilkInv, targetHotbar);
            savedSilkInvSlot = nonSilkInv;
            savedSilkHotbarSlot = targetHotbar;
        }
    }

    private void restoreSilkTouchPickaxe(Minecraft mc) {
        if (savedSilkHotbarSlot >= 0 && savedSilkInvSlot >= 9 && mc != null && mc.player != null && mc.gameMode != null) {
            swapInventoryAndHotbar(mc, mc.player, savedSilkInvSlot, savedSilkHotbarSlot);
        }
        savedSilkHotbarSlot = -1;
        savedSilkInvSlot = -1;
    }

    private static void swapInventoryAndHotbar(Minecraft mc, LocalPlayer player, int invSlot, int hotbarSlot) {
        mc.gameMode.handleContainerInput(
                player.inventoryMenu.containerId,
                invSlot,
                hotbarSlot,
                ContainerInput.SWAP,
                player
        );
    }

    private static boolean isOpenTakeoffSpot(ClientLevel level, LocalPlayer player) {
        if (player.isInWater() || player.isInLava()) {
            return false;
        }
        BlockPos pos = player.blockPosition();
        if (!level.getBlockState(pos).getFluidState().isEmpty()
                || !level.getBlockState(pos.below()).getFluidState().isEmpty()) {
            return false;
        }
        boolean nether = Level.NETHER.equals(level.dimension());
        if (nether) {
            return isColumnClear3x3(level, pos, 18);
        }
        return level.canSeeSky(pos.above()) && isColumnClear3x3(level, pos, 12);
    }

    private static boolean isColumnClear3x3(ClientLevel level, BlockPos base, int height) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = 1; dy <= height; dy++) {
                    mpos.set(base.getX() + dx, base.getY() + dy, base.getZ() + dz);
                    BlockState st = level.getBlockState(mpos);
                    if (!st.getFluidState().isEmpty()) {
                        return false;
                    }
                    if (!st.isAir() && !st.getCollisionShape(level, mpos).isEmpty()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static BlockPos findNearestOpenSkyPad(ClientLevel level, LocalPlayer player,
                                                  int minRadius, int maxRadius) {
        BlockPos origin = player.blockPosition();
        boolean nether = Level.NETHER.equals(level.dimension());
        int reqH = nether ? 18 : 12;
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;

        if (!nether) {
            for (int r = Math.max(0, minRadius); r <= maxRadius; r += 2) {
                for (int ox = -r; ox <= r; ox += 2) {
                    for (int oz = -r; oz <= r; oz += 2) {
                        if (r > 0 && Math.abs(ox) != r && Math.abs(oz) != r) {
                            continue;
                        }
                        int x = origin.getX() + ox;
                        int z = origin.getZ() + oz;
                        int surfY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                        if (surfY <= level.getMinY() + 2) {
                            continue;
                        }
                        BlockPos stand = new BlockPos(x, surfY, z);
                        BlockState below = level.getBlockState(stand.below());
                        if (below.isAir() || !below.getFluidState().isEmpty()
                                || below.getCollisionShape(level, stand.below()).isEmpty()) {
                            continue;
                        }
                        if (below.is(Blocks.LAVA) || below.is(Blocks.MAGMA_BLOCK) || below.is(Blocks.CACTUS)) {
                            continue;
                        }
                        BlockState at = level.getBlockState(stand);
                        if (!at.getFluidState().isEmpty() || !at.getCollisionShape(level, stand).isEmpty()) {
                            continue;
                        }
                        if (!level.canSeeSky(stand.above())) {
                            continue;
                        }
                        if (isColumnClear3x3(level, stand, reqH)) {
                            double dSq = (double) ox * ox + (double) oz * oz;
                            if (dSq < bestDistSq) {
                                bestDistSq = dSq;
                                best = stand;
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

        for (int r = 1; r <= maxRadius; r++) {
            for (int ox = -r; ox <= r; ox++) {
                for (int oz = -r; oz <= r; oz++) {
                    if (Math.abs(ox) != r && Math.abs(oz) != r) {
                        continue;
                    }
                    int x = origin.getX() + ox;
                    int z = origin.getZ() + oz;
                    for (int dy = -6; dy <= 6; dy++) {
                        int y = origin.getY() + dy;
                        BlockPos stand = new BlockPos(x, y, z);
                        BlockState below = level.getBlockState(stand.below());
                        if (below.isAir() || !below.getFluidState().isEmpty()
                                || below.getCollisionShape(level, stand.below()).isEmpty()) {
                            continue;
                        }
                        if (below.is(Blocks.LAVA) || below.is(Blocks.MAGMA_BLOCK) || below.is(Blocks.CACTUS)) {
                            continue;
                        }
                        BlockState at = level.getBlockState(stand);
                        if (!at.getFluidState().isEmpty() || !at.getCollisionShape(level, stand).isEmpty()) {
                            continue;
                        }
                        if (isColumnClear3x3(level, stand, reqH)) {
                            double dSq = (double) ox * ox + (double) oz * oz + (double) dy * dy;
                            if (dSq < bestDistSq) {
                                bestDistSq = dSq;
                                best = stand;
                            }
                            break;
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

    private boolean tryFireSafeRocket(Minecraft mc, ClientLevel level, LocalPlayer player) {
        return tryFireSafeRocket(mc, level, player, ROCKET_COOLDOWN_TICKS);
    }

    private static boolean isRocketActive(ClientLevel level, LocalPlayer player) {
        return !level.getEntitiesOfClass(FireworkRocketEntity.class, player.getBoundingBox().inflate(3.0)).isEmpty();
    }

    private boolean tryFireSafeRocket(Minecraft mc, ClientLevel level, LocalPlayer player, int cooldownTicks) {
        if (rocketCooldown > 0 || mc.gameMode == null) {
            return false;
        }
        List<FireworkRocketEntity> active = level.getEntitiesOfClass(
                FireworkRocketEntity.class, player.getBoundingBox().inflate(3.0));
        if (!active.isEmpty()) {
            return false;
        }

        if (isSafeFlightRocket(player.getOffhandItem())) {
            mc.gameMode.useItem(player, InteractionHand.OFF_HAND);
            rocketCooldown = cooldownTicks;
            rocketsFired++;
            return true;
        }

        int hotbarSlot = findSafeRocketHotbarSlot(player);
        if (hotbarSlot < 0) {
            hotbarSlot = pullSafeRocketToHotbar(mc, player);
        }
        if (hotbarSlot < 0) {
            return false;
        }

        int prev = player.getInventory().getSelectedSlot();
        if (prev != hotbarSlot) {
            player.getInventory().setSelectedSlot(hotbarSlot);
            pendingRestoreSlot = prev;
        }
        mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        rocketCooldown = cooldownTicks;
        rocketsFired++;
        return true;
    }

    private static int findSafeRocketHotbarSlot(LocalPlayer player) {
        int sel = player.getInventory().getSelectedSlot();
        if (isSafeFlightRocket(player.getInventory().getItem(sel))) {
            return sel;
        }
        for (int i = 0; i < 9; i++) {
            if (isSafeFlightRocket(player.getInventory().getItem(i))) {
                return i;
            }
        }
        return -1;
    }

    private static int pullSafeRocketToHotbar(Minecraft mc, LocalPlayer player) {
        if (mc.gameMode == null) {
            return -1;
        }
        int invSlot = -1;
        for (int slot = 9; slot < 36; slot++) {
            if (isSafeFlightRocket(player.getInventory().getItem(slot))) {
                invSlot = slot;
                break;
            }
        }
        if (invSlot < 0) {
            return -1;
        }
        int targetHotbar = -1;
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getItem(i).isEmpty()) {
                targetHotbar = i;
                break;
            }
        }
        if (targetHotbar < 0) {
            for (int i = 8; i >= 0; i--) {
                ItemStack st = player.getInventory().getItem(i);
                if (!st.is(ItemTags.SWORDS)
                        && !st.is(Items.WATER_BUCKET)
                        && !st.is(Items.POWDER_SNOW_BUCKET)
                        && !st.is(Items.BUCKET)) {
                    targetHotbar = i;
                    break;
                }
            }
        }
        if (targetHotbar < 0) {
            targetHotbar = 8;
        }
        mc.gameMode.handleContainerInput(
                player.inventoryMenu.containerId,
                invSlot,
                targetHotbar,
                ContainerInput.SWAP,
                player
        );
        return targetHotbar;
    }

    private static void sendStartFallFlying(Minecraft mc, LocalPlayer player) {
        if (mc.getConnection() != null) {
            mc.getConnection().send(new ServerboundPlayerCommandPacket(
                    player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
        }
    }

    private static float computeSmoothYaw(float curYaw, float desiredYaw, float maxStep) {
        float diff = Mth.wrapDegrees(desiredYaw - curYaw);
        return curYaw + Mth.clamp(diff, -maxStep, maxStep);
    }

    private static float computeEasedYaw(float curYaw, float desiredYaw, float maxStep) {
        float diff = Mth.wrapDegrees(desiredYaw - curYaw);
        if (Math.abs(diff) < 0.3f) {
            return curYaw + diff;
        }
        float step = Mth.clamp(diff * 0.25f, -maxStep, maxStep);
        if (Math.abs(step) < 0.5f) {
            step = Math.copySign(Math.min(Math.abs(diff), 0.5f), diff);
        }
        return curYaw + step;
    }

    private static void easePitch(LocalPlayer player, float targetPitch, float maxStep) {
        float cur = player.getXRot();
        float diff = targetPitch - cur;
        if (Math.abs(diff) < 0.25f) {
            player.setXRot(Mth.clamp(targetPitch, -85.0f, 85.0f));
            return;
        }
        float step = Mth.clamp(diff * 0.30f, -maxStep, maxStep);
        if (Math.abs(step) < 0.6f) {
            step = Math.copySign(Math.min(Math.abs(diff), 0.6f), diff);
        }
        player.setXRot(Mth.clamp(cur + step, -85.0f, 85.0f));
    }

    private static boolean isCeilingClear(ClientLevel level, double px, double py, double pz, int height) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int bx = Mth.floor(px);
        int bz = Mth.floor(pz);
        int by = Mth.floor(py);
        for (int dy = 2; dy <= height; dy++) {
            mpos.set(bx, by + dy, bz);
            BlockState st = level.getBlockState(mpos);
            if (!st.isAir() && !st.getCollisionShape(level, mpos).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static float findClearYawOffset(ClientLevel level, double px, double py, double pz,
                                            float baseYaw, float side, double maxDist, double halfW) {
        float[] offsets = {20.0f, 40.0f, 65.0f, 90.0f};
        for (float o : offsets) {
            for (int k = 0; k < 2; k++) {
                float off = (k == 0 ? side : -side) * o;
                double rad = Math.toRadians(baseYaw + off);
                if (!scanCorridorBlocked(level, px, py, pz, -Math.sin(rad), Math.cos(rad),
                        10.0, maxDist, halfW, -3, 4)) {
                    return off;
                }
            }
        }
        return Float.NaN;
    }

    private static void turnYawSmooth(LocalPlayer player, float desiredYaw, float maxStep) {
        player.setYRot(computeSmoothYaw(player.getYRot(), desiredYaw, maxStep));
    }

    private static void smoothPitch(LocalPlayer player, float targetPitch) {
        stepPitch(player, targetPitch, MAX_PITCH_STEP);
    }

    private static void stepPitch(LocalPlayer player, float targetPitch, float maxStep) {
        float cur = player.getXRot();
        float diff = targetPitch - cur;
        float next = cur + Mth.clamp(diff, -maxStep, maxStep);
        player.setXRot(Mth.clamp(next, -85.0f, 85.0f));
    }

    private static boolean isAheadChunksLoaded(ClientLevel level, double px, double pz, double dirX, double dirZ) {
        for (int dist = 32; dist <= 48; dist += 16) {
            int cx = (int) Math.floor((px + dirX * dist) / 16.0);
            int cz = (int) Math.floor((pz + dirZ * dist) / 16.0);
            var chunk = level.getChunk(cx, cz);
            if (!(chunk instanceof LevelChunk) || chunk instanceof EmptyLevelChunk) {
                return false;
            }
        }
        return true;
    }

    private static boolean scanCorridorBlocked(ClientLevel level, double px, double py, double pz,
                                               double dirX, double dirZ, double minDist, double maxDist,
                                               double halfWidth, int yMinOff, int yMaxOff) {
        double sideX = -dirZ;
        double sideZ = dirX;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int baseY = (int) Math.floor(py);

        for (double d = minDist; d <= maxDist; d += 2.0) {
            for (double w = -halfWidth; w <= halfWidth; w += 2.0) {
                int bx = (int) Math.floor(px + dirX * d + sideX * w);
                int bz = (int) Math.floor(pz + dirZ * d + sideZ * w);
                for (int dy = yMinOff; dy <= yMaxOff; dy++) {
                    mpos.set(bx, baseY + dy, bz);
                    if (isObstacleOrHazard(level, mpos)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isObstacleOrHazard(ClientLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.isAir()) {
            return false;
        }
        if (!st.getCollisionShape(level, pos).isEmpty()) {
            return true;
        }
        Block b = st.getBlock();
        return b == Blocks.LAVA
                || b == Blocks.FIRE
                || b == Blocks.SOUL_FIRE
                || b == Blocks.MAGMA_BLOCK
                || b == Blocks.NETHER_PORTAL
                || b == Blocks.END_PORTAL;
    }

    private void beginRestockWork(LocalPlayer player) {
        landingTarget = null;
        state = State.RESTOCK_WORK;
        restockStep = RestockStep.FIND_SPOT;
        restockStepTicks = 0;
        restockTotalTicks = 0;
        restockBreakingStarted = false;
        restockEchestPos = null;
        restockShulkerPos = null;
        restockTookFromEchest = false;
        if (player != null) {
            player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.restock.working")));
        }
    }

    private void tickAutoLogWaitSave(Minecraft mc, LocalPlayer player) {
        autoLogTicks++;
        if (!autoLogSaveTriggered) {
            autoLogSaveTriggered = true;
            autoLogSaveDone = false;
            if (player != null) {
                player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.autolog.saving")));
            }
            Thread t = new Thread(() -> {
                try {
                    if (RecordingState.get().isActive()) {
                        ChunkVaultClient.stopRecordingSync();
                    }
                    ProjectMap.save();
                } catch (Throwable ignored) {
                } finally {
                    autoLogSaveDone = true;
                }
            }, "chunkvault-autolog-save");
            t.setDaemon(true);
            t.start();
            return;
        }
        if (autoLogSaveDone || autoLogTicks >= 200) {
            stopInternal(State.IDLE, "", false);
            try {
                mc.disconnectWithProgressScreen(true);
            } catch (Throwable ignored) {
            }
        }
    }

    private void tickRestockWork(Minecraft mc, ClientLevel level, LocalPlayer player) {
        if (mc.gameMode == null) {
            finishRestockOrAutoLog(player);
            return;
        }
        restockTotalTicks++;
        restockStepTicks++;
        if (restockTotalTicks > 1200) {
            if (player.containerMenu != player.inventoryMenu) {
                player.closeContainer();
            }
            mc.gameMode.stopDestroyBlock();
            finishRestockOrAutoLog(player);
            return;
        }

        switch (restockStep) {
            case FIND_SPOT -> {
                BlockPos[] spots = findAdjacentPlacementSpots(level, player);
                if (spots[0] == null) {
                    finishRestockOrAutoLog(player);
                    return;
                }
                boolean hasInvShulker = findFireworkShulkerSlot(player) >= 0;
                if (hasInvShulker) {
                    restockUseEchest = false;
                    restockShulkerPos = spots[0];
                    setRestockStep(RestockStep.PLACE_SHULKER);
                } else if (restockUseEchest && !enderChestExhausted
                        && hasEnderChest(player) && hasSilkTouchPickaxe(player, 15)) {
                    restockEchestPos = spots[0];
                    restockShulkerPos = spots[1] != null ? spots[1] : spots[0];
                    setRestockStep(RestockStep.PLACE_ECHEST);
                } else {
                    finishRestockOrAutoLog(player);
                }
            }
            case PLACE_ECHEST -> {
                if (level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                    setRestockStep(RestockStep.OPEN_ECHEST);
                    return;
                }
                if (restockStepTicks == 1 || restockStepTicks % 10 == 0) {
                    int slot = ensureItemInHotbar(mc, player, findEnderChestSlot(player));
                    if (slot < 0) {
                        finishRestockOrAutoLog(player);
                        return;
                    }
                    player.getInventory().setSelectedSlot(slot);
                    placeBlockAt(mc, player, restockEchestPos);
                }
                if (restockStepTicks > 50) {
                    finishRestockOrAutoLog(player);
                }
            }
            case OPEN_ECHEST -> {
                if (player.containerMenu instanceof ChestMenu) {
                    setRestockStep(RestockStep.TAKE_SHULKER_FROM_ECHEST);
                    return;
                }
                if (restockStepTicks == 2 || restockStepTicks % 12 == 0) {
                    interactBlockAt(mc, player, restockEchestPos);
                }
                if (restockStepTicks > 60) {
                    setRestockStep(RestockStep.BREAK_ECHEST);
                }
            }
            case TAKE_SHULKER_FROM_ECHEST -> {
                if (!(player.containerMenu instanceof ChestMenu menu)) {
                    setRestockStep(RestockStep.OPEN_ECHEST);
                    return;
                }
                if (restockStepTicks < 4) {
                    return;
                }
                int foundSlot = -1;
                int containerSlots = Math.min(27, menu.slots.size());
                for (int i = 0; i < containerSlots; i++) {
                    ItemStack st = menu.slots.get(i).getItem();
                    if (isFireworkShulker(st)) {
                        foundSlot = i;
                        break;
                    }
                }
                if (foundSlot >= 0) {
                    mc.gameMode.handleContainerInput(menu.containerId, foundSlot, 0, ContainerInput.QUICK_MOVE, player);
                    restockTookFromEchest = true;
                    setRestockStep(RestockStep.CLOSE_ECHEST_AFTER_TAKE);
                } else {
                    enderChestExhausted = true;
                    player.closeContainer();
                    setRestockStep(RestockStep.BREAK_ECHEST);
                }
            }
            case CLOSE_ECHEST_AFTER_TAKE -> {
                if (restockStepTicks == 2 && player.containerMenu != player.inventoryMenu) {
                    player.closeContainer();
                }
                if (restockStepTicks >= 6) {
                    if (restockShulkerPos.equals(restockEchestPos)) {
                        BlockPos[] spots = findAdjacentPlacementSpots(level, player);
                        if (spots[0] != null && !spots[0].equals(restockEchestPos)) {
                            restockShulkerPos = spots[0];
                        } else if (spots[1] != null && !spots[1].equals(restockEchestPos)) {
                            restockShulkerPos = spots[1];
                        }
                    }
                    setRestockStep(RestockStep.PLACE_SHULKER);
                }
            }
            case PLACE_SHULKER -> {
                if (isShulkerBlockAt(level, restockShulkerPos)) {
                    setRestockStep(RestockStep.OPEN_SHULKER);
                    return;
                }
                if (restockStepTicks == 1 || restockStepTicks % 10 == 0) {
                    int shulkerInvSlot = findFireworkShulkerSlot(player);
                    if (shulkerInvSlot < 0) {
                        if (restockTookFromEchest && restockEchestPos != null) {
                            setRestockStep(RestockStep.BREAK_ECHEST);
                        } else {
                            finishRestockOrAutoLog(player);
                        }
                        return;
                    }
                    int hb = ensureItemInHotbar(mc, player, shulkerInvSlot);
                    if (hb < 0) {
                        finishRestockOrAutoLog(player);
                        return;
                    }
                    restockShulkerSlotBeforeBreak = hb;
                    player.getInventory().setSelectedSlot(hb);
                    placeBlockAt(mc, player, restockShulkerPos);
                }
                if (restockStepTicks > 50) {
                    if (restockTookFromEchest && restockEchestPos != null) {
                        setRestockStep(RestockStep.OPEN_ECHEST_RETURN);
                    } else {
                        finishRestockOrAutoLog(player);
                    }
                }
            }
            case OPEN_SHULKER -> {
                if (player.containerMenu instanceof ShulkerBoxMenu) {
                    setRestockStep(RestockStep.TAKE_ROCKETS);
                    return;
                }
                if (restockStepTicks == 2 || restockStepTicks % 12 == 0) {
                    interactBlockAt(mc, player, restockShulkerPos);
                }
                if (restockStepTicks > 60) {
                    setRestockStep(RestockStep.BREAK_SHULKER);
                }
            }
            case TAKE_ROCKETS -> {
                if (!(player.containerMenu instanceof ShulkerBoxMenu menu)) {
                    setRestockStep(RestockStep.BREAK_SHULKER);
                    return;
                }
                if (restockStepTicks < 3 || restockStepTicks % 2 != 0) {
                    return;
                }
                if (countEmptyInventorySlots(player) <= 2 || countSafeRockets(player) >= RESTOCK_TARGET_ROCKETS) {
                    setRestockStep(RestockStep.CLOSE_SHULKER);
                    return;
                }
                int rocketSlot = -1;
                int containerSlots = Math.min(27, menu.slots.size());
                for (int i = 0; i < containerSlots; i++) {
                    if (isSafeFlightRocket(menu.slots.get(i).getItem())) {
                        rocketSlot = i;
                        break;
                    }
                }
                if (rocketSlot >= 0) {
                    mc.gameMode.handleContainerInput(menu.containerId, rocketSlot, 0, ContainerInput.QUICK_MOVE, player);
                } else {
                    setRestockStep(RestockStep.CLOSE_SHULKER);
                }
            }
            case CLOSE_SHULKER -> {
                if (restockStepTicks == 1 && player.containerMenu != player.inventoryMenu) {
                    player.closeContainer();
                }
                if (restockStepTicks >= 5) {
                    restockBreakingStarted = false;
                    setRestockStep(RestockStep.BREAK_SHULKER);
                }
            }
            case BREAK_SHULKER -> {
                if (!isShulkerBlockAt(level, restockShulkerPos)) {
                    mc.gameMode.stopDestroyBlock();
                    setRestockStep(RestockStep.PICKUP_SHULKER);
                    return;
                }
                int pickSlot = findAnyPickaxeSlot(player);
                if (pickSlot >= 0) {
                    int hb = ensureItemInHotbar(mc, player, pickSlot);
                    if (hb >= 0) {
                        player.getInventory().setSelectedSlot(hb);
                    }
                }
                lookAtBlock(player, restockShulkerPos);
                if (!restockBreakingStarted) {
                    mc.gameMode.startDestroyBlock(restockShulkerPos, Direction.UP);
                    restockBreakingStarted = true;
                } else {
                    mc.gameMode.continueDestroyBlock(restockShulkerPos, Direction.UP);
                }
                player.swing(InteractionHand.MAIN_HAND);
                if (restockStepTicks > 120) {
                    mc.gameMode.stopDestroyBlock();
                    setRestockStep(RestockStep.PICKUP_SHULKER);
                }
            }
            case PICKUP_SHULKER -> {
                boolean droppedNear = hasDroppedShulkerNear(level, restockShulkerPos);
                if (!droppedNear && restockStepTicks >= 8) {
                    if (restockTookFromEchest && restockEchestPos != null && level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                        setRestockStep(RestockStep.OPEN_ECHEST_RETURN);
                    } else {
                        setRestockStep(RestockStep.FINISH);
                    }
                    return;
                }
                if (restockStepTicks > 45) {
                    if (restockTookFromEchest && restockEchestPos != null && level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                        setRestockStep(RestockStep.OPEN_ECHEST_RETURN);
                    } else {
                        setRestockStep(RestockStep.FINISH);
                    }
                }
            }
            case OPEN_ECHEST_RETURN -> {
                if (player.containerMenu instanceof ChestMenu) {
                    setRestockStep(RestockStep.PUT_SHULKER_IN_ECHEST);
                    return;
                }
                if (restockStepTicks == 2 || restockStepTicks % 12 == 0) {
                    interactBlockAt(mc, player, restockEchestPos);
                }
                if (restockStepTicks > 60) {
                    setRestockStep(RestockStep.BREAK_ECHEST);
                }
            }
            case PUT_SHULKER_IN_ECHEST -> {
                if (!(player.containerMenu instanceof ChestMenu menu)) {
                    setRestockStep(RestockStep.BREAK_ECHEST);
                    return;
                }
                if (restockStepTicks < 4) {
                    return;
                }
                int shulkerMenuSlot = -1;
                for (int i = 27; i < menu.slots.size(); i++) {
                    ItemStack st = menu.slots.get(i).getItem();
                    if (ContainerContentReader.isShulkerStack(st)) {
                        shulkerMenuSlot = i;
                        if (isFireworkShulker(st)) {
                            break;
                        }
                    }
                }
                if (shulkerMenuSlot >= 0) {
                    mc.gameMode.handleContainerInput(menu.containerId, shulkerMenuSlot, 0, ContainerInput.QUICK_MOVE, player);
                }
                setRestockStep(RestockStep.CLOSE_ECHEST_RETURN);
            }
            case CLOSE_ECHEST_RETURN -> {
                if (restockStepTicks == 2 && player.containerMenu != player.inventoryMenu) {
                    player.closeContainer();
                }
                if (restockStepTicks >= 6) {
                    restockBreakingStarted = false;
                    setRestockStep(RestockStep.BREAK_ECHEST);
                }
            }
            case BREAK_ECHEST -> {
                if (restockEchestPos == null || !level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                    mc.gameMode.stopDestroyBlock();
                    setRestockStep(RestockStep.PICKUP_ECHEST);
                    return;
                }
                int silkSlot = findSilkTouchPickaxeSlot(player, 1);
                if (silkSlot < 0) {
                    mc.gameMode.stopDestroyBlock();
                    finishRestockOrAutoLog(player);
                    return;
                }
                int hb = ensureItemInHotbar(mc, player, silkSlot);
                if (hb < 0) {
                    mc.gameMode.stopDestroyBlock();
                    finishRestockOrAutoLog(player);
                    return;
                }
                player.getInventory().setSelectedSlot(hb);
                ItemStack held = player.getMainHandItem();
                if (held.isEmpty() || !held.is(ItemTags.PICKAXES) || !hasEnchantment(held, Enchantments.SILK_TOUCH)) {
                    mc.gameMode.stopDestroyBlock();
                    finishRestockOrAutoLog(player);
                    return;
                }
                lookAtBlock(player, restockEchestPos);
                if (!restockBreakingStarted) {
                    mc.gameMode.startDestroyBlock(restockEchestPos, Direction.UP);
                    restockBreakingStarted = true;
                } else {
                    mc.gameMode.continueDestroyBlock(restockEchestPos, Direction.UP);
                }
                player.swing(InteractionHand.MAIN_HAND);
                if (restockStepTicks > 200) {
                    mc.gameMode.stopDestroyBlock();
                    setRestockStep(RestockStep.PICKUP_ECHEST);
                }
            }
            case PICKUP_ECHEST -> {
                boolean droppedNear = hasDroppedEnderChestNear(level, restockEchestPos);
                if ((!droppedNear && restockStepTicks >= 8) || restockStepTicks > 45) {
                    setRestockStep(RestockStep.FINISH);
                }
            }
            case FINISH, NONE -> finishRestockOrAutoLog(player);
        }
    }

    private void setRestockStep(RestockStep next) {
        this.restockStep = next;
        this.restockStepTicks = 0;
        this.restockBreakingStarted = false;
    }

    private void finishRestockOrAutoLog(LocalPlayer player) {
        int rockets = countSafeRockets(player);
        restockStep = RestockStep.NONE;
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        ChunkVaultSettings s = ChunkVaultSettings.get();
        if (rockets > ROCKET_RESERVE) {
            if (player != null) {
                player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                        + Lang.s("autopilot.elytra.restock.done", rockets)));
            }
            if (level != null && !hasUsableElytra(player, elytraRepairThreshold())
                    && canStartBaritoneRepair(level, player, s)) {
                beginRepairMining(mc, level, player);
                return;
            }
            if (level != null && !isOpenTakeoffSpot(level, player) && BaritoneBridge.isAvailable()) {
                enterRepairSurface(mc, level, player);
                return;
            }
            state = State.REPAIR_TAKEOFF;
            takeoffActive = true;
            takeoffTicks = 0;
            jumpCooldown = 0;
            return;
        }
        if (s.autopilotAutoLog()) {
            beginAutoLogWaitSave();
        } else {
            stopWithAlert(Lang.s("autopilot.elytra.alert.no_rockets"));
        }
    }

    private static BlockPos[] findAdjacentPlacementSpots(ClientLevel level, LocalPlayer player) {
        BlockPos base = player.blockPosition();
        int[][] offsets = {
                {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {-1, 1}, {1, -1}, {-1, -1}
        };
        BlockPos first = null;
        BlockPos second = null;
        for (int[] off : offsets) {
            for (int dy = 0; dy >= -1; dy--) {
                BlockPos cand = base.offset(off[0], dy, off[1]);
                BlockState below = level.getBlockState(cand.below());
                BlockState at = level.getBlockState(cand);
                BlockState above = level.getBlockState(cand.above());
                if (!below.isAir() && below.getFluidState().isEmpty() && !below.getCollisionShape(level, cand.below()).isEmpty()
                        && at.canBeReplaced() && at.getFluidState().isEmpty()
                        && above.canBeReplaced() && above.getFluidState().isEmpty()) {
                    if (first == null) {
                        first = cand;
                    } else if (!cand.equals(first)) {
                        second = cand;
                        return new BlockPos[]{first, second};
                    }
                    break;
                }
            }
        }
        return new BlockPos[]{first, second};
    }

    private static int ensureItemInHotbar(Minecraft mc, LocalPlayer player, int invSlot) {
        if (invSlot < 0) {
            return -1;
        }
        if (invSlot < 9) {
            return invSlot;
        }
        int targetHotbar = 8;
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getItem(i).isEmpty()) {
                targetHotbar = i;
                break;
            }
        }
        swapInventoryAndHotbar(mc, player, invSlot, targetHotbar);
        return targetHotbar;
    }

    private static int findAnyPickaxeSlot(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(ItemTags.PICKAXES)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isShulkerBlockAt(ClientLevel level, BlockPos pos) {
        if (pos == null) {
            return false;
        }
        Block b = level.getBlockState(pos).getBlock();
        return BuiltInRegistries.BLOCK.getKey(b).getPath().endsWith("shulker_box");
    }

    private static boolean hasDroppedShulkerNear(ClientLevel level, BlockPos pos) {
        if (pos == null) {
            return false;
        }
        AABB box = new AABB(pos).inflate(4.0);
        for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, box)) {
            if (!ie.isRemoved() && ContainerContentReader.isShulkerStack(ie.getItem())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDroppedEnderChestNear(ClientLevel level, BlockPos pos) {
        if (pos == null) {
            return false;
        }
        AABB box = new AABB(pos).inflate(4.0);
        for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, box)) {
            if (!ie.isRemoved() && ie.getItem().is(Items.ENDER_CHEST)) {
                return true;
            }
        }
        return false;
    }

    private static void lookAtBlock(LocalPlayer player, BlockPos pos) {
        Vec3 eye = player.getEyePosition();
        Vec3 target = Vec3.atCenterOf(pos);
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.hypot(dx, dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) Math.toDegrees(-Math.atan2(dy, horiz));
        player.setYRot(yaw);
        player.setXRot(Mth.clamp(pitch, -89.0f, 89.0f));
    }

    private static void placeBlockAt(Minecraft mc, LocalPlayer player, BlockPos targetPos) {
        BlockPos support = targetPos.below();
        lookAtBlock(player, support);
        Vec3 hitVec = new Vec3(support.getX() + 0.5, support.getY() + 1.0, support.getZ() + 0.5);
        BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, support, false);
        mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        player.swing(InteractionHand.MAIN_HAND);
    }

    private static void interactBlockAt(Minecraft mc, LocalPlayer player, BlockPos targetPos) {
        lookAtBlock(player, targetPos);
        Vec3 hitVec = Vec3.atCenterOf(targetPos);
        BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, targetPos, false);
        mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        player.swing(InteractionHand.MAIN_HAND);
    }
}

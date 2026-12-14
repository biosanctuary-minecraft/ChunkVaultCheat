package com.chunkvault.autopilot;

import com.chunkvault.ChunkVaultClient;
import com.chunkvault.Lang;
import com.chunkvault.bot.WoodcutterBot;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.save.ContainerContentReader;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.ChunkVaultSettings;
import com.chunkvault.state.PlayerPlacementTracker;
import com.chunkvault.state.RecordingState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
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
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Fireworks;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.component.SwingAnimation;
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
        REPAIR_XP,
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
        CRAFT_FIREWORKS,
        FINISH
    }

    private enum XpRepairStep {
        NONE,
        DECIDE,
        FIND_SHULKER_SPOT,
        PLACE_SHULKER,
        OPEN_SHULKER,
        TAKE_XP,
        CLOSE_SHULKER,
        OPEN_SHULKER_RETURN,
        PUT_XP_BACK,
        CLOSE_SHULKER_RETURN,
        BREAK_SHULKER,
        PICKUP_SHULKER,
        THROW_XP,
        WAIT_ORBS
    }

    private enum TakeoffMode {
        NONE,
        CAUTIOUS_SLOPED,
        VERTICAL_CLIMB,
        VERTICAL_LEVEL_OUT
    }

    public enum FastLandingPhase {
        APPROACH,
        DIVE,
        FLARE,
        FINAL_GLIDE,
        TOUCHDOWN
    }

    public record FastLandingControl(
            FastLandingPhase nextPhase,
            float targetPitch,
            float pitchStep,
            boolean steerToTarget,
            float yawStep,
            boolean brakingTurn,
            boolean allowRocket
    ) {}

    public static final double BORDER_MARGIN_ELYTRA = 32.0;
    public static final int MIN_DURABILITY_START = 20;
    public static final int ROCKET_RESERVE = 16;
    private static final int RESTOCK_TARGET_ROCKETS = 256;
    private static final int XP_TARGET_PULL_COUNT = 128;
    private static final int XP_COMBAT_HOLD_TICKS = 25;
    private static final int XP_MAX_ACTIVE_TICKS = 2400;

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

    private static final int TAKEOFF_TIMEOUT_TICKS = 160;
    private static final int TAKEOFF_BOOST_TICKS = 90;

    private static final ElytraAutopilot INSTANCE = new ElytraAutopilot();

    private volatile State state = State.IDLE;
    private volatile String alertReason = "";
    private volatile BlockPos currentTarget;
    private volatile BlockPos landSeekTarget;
    private volatile double smoothedSpeedBps;

    private volatile boolean gotoMode;
    private volatile BlockPos gotoTarget;
    private volatile String gotoDimension = "";
    private volatile boolean gotoLandOnArrival;
    private volatile boolean gotoCustomY;
    private boolean gotoArrivalLandRequested;

    private boolean savedPauseValid;
    private boolean savedPauseOnLostFocus;
    private boolean ecoFpsApplied;

    private int rocketCooldown;
    private int deployCooldown;
    private int pendingRestoreSlot = -1;
    private boolean glideClimbing;
    private BlockPos landingTarget;
    private FastLandingPhase fastLandingPhase = FastLandingPhase.APPROACH;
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
    private final FireworkCrafter fireworkCrafter = new FireworkCrafter();
    private boolean restockCraftAttempted;

    private int autoLogTicks;
    private boolean autoLogSaveTriggered;
    private volatile boolean autoLogSaveDone;
    private boolean autoLogDisconnectAfterSave;

    private XpRepairStep xpStep = XpRepairStep.NONE;
    private BlockPos xpShulkerPos;
    private boolean xpShulkerKeepPlaced;
    private int xpStepTicks;
    private int xpTotalTicks;
    private boolean xpBreakingStarted;
    private int xpThrowCooldown;
    private int xpCombatPauseTicks;
    private int xpLastHurtMobTs = -1;
    private volatile boolean xpCombatPaused;
    private boolean xpCombatPausedNotified;
    private int xpSavedHotbarSlot = -1;

    private volatile TakeoffMode takeoffMode = TakeoffMode.NONE;
    private float takeoffYaw;
    private float takeoffPitch = -22.0f;
    private double takeoffSafeY;
    private int verticalLevelOutTicks;
    private boolean verticalTakeoffNotified;
    private int midflightGroundRetries = 0;
    private long lastMidflightRetryMs = 0L;
    private int recentRocketFiredTicks = 0;
    private int flightSavedHotbarSlot = -1;

    private volatile boolean groundWalkActive;
    private volatile boolean groundWalkForward;
    private volatile boolean groundWalkJump;

    private int xpShulkerCountBeforePlace = -1;
    private boolean xpShulkerPlaced;
    private int xpBreakSlotWaitTicks;

    private int restockShulkerCountBeforePlace = -1;
    private boolean restockShulkerPlaced;
    private int restockEchestCountBeforePlace = -1;
    private boolean restockEchestPlaced;
    private int restockBreakSlotWaitTicks;

    private final NetherElytraPathfinder netherPathfinder = new NetherElytraPathfinder();
    private final NetherElytraController.EvadeMemory netherEvadeMem = new NetherElytraController.EvadeMemory();
    private volatile boolean netherBelowRoofActive;

    private ElytraAutopilot() {}

    public List<Vec3> netherPathWaypoints() {
        return (isActive() && netherBelowRoofActive) ? netherPathfinder.activePath() : List.of();
    }

    public void invalidateNetherChunk(int cx, int cz) {
        netherPathfinder.invalidateChunk(cx, cz);
    }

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

    public boolean isGotoMode() {
        return gotoMode && gotoTarget != null;
    }

    public BlockPos gotoTarget() {
        return gotoTarget;
    }

    public String gotoDimension() {
        return gotoDimension;
    }

    public boolean isGotoLandOnArrival() {
        return gotoLandOnArrival;
    }

    public int effectiveTargetY(String dim) {
        if (gotoMode && gotoCustomY && gotoTarget != null) {
            return gotoTarget.getY();
        }
        return ChunkVaultSettings.get().autopilotTargetY(dim);
    }

    public double smoothedSpeedBps() {
        return smoothedSpeedBps;
    }

    public boolean jumpInput() {
        boolean j = jumpRequested;
        jumpRequested = false;
        return j;
    }

    public boolean isGroundWalking() {
        return isActive() && !isFlying() && groundWalkActive;
    }

    public boolean groundWalkForward() {
        return groundWalkForward;
    }

    public boolean groundWalkJump() {
        return groundWalkJump;
    }

    private void clearGroundWalk() {
        groundWalkActive = false;
        groundWalkForward = false;
        groundWalkJump = false;
    }

    private void walkTowardPoint(LocalPlayer player, Vec3 target) {
        if (player == null || target == null) {
            clearGroundWalk();
            return;
        }
        double dx = target.x - player.getX();
        double dz = target.z - player.getZ();
        double distHoriz = Math.hypot(dx, dz);
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        player.setYRot(yaw);

        Vec3 eye = player.getEyePosition();
        double dy = target.y - eye.y;
        float pitch = (float) Math.toDegrees(-Math.atan2(dy, Math.max(0.05, distHoriz)));
        player.setXRot(Mth.clamp(pitch, -60.0f, 65.0f));

        if (distHoriz > 0.25) {
            groundWalkActive = true;
            groundWalkForward = true;
            groundWalkJump = player.horizontalCollision || (target.y > player.getY() + 0.45 && player.onGround());
        } else {
            clearGroundWalk();
        }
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
                || state == State.REPAIR_XP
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
                || state == State.REPAIR_XP
                || state == State.REPAIR_SURFACE
                || state == State.REPAIR_TAKEOFF;
    }

    public boolean isXpRepairPausedForCombat() {
        return state == State.REPAIR_XP && xpCombatPaused;
    }

    public boolean isVerticalTakeoff() {
        return (state == State.REPAIR_TAKEOFF || (state == State.FLYING && takeoffBoostTicks > 0))
                && (takeoffMode == TakeoffMode.VERTICAL_CLIMB || takeoffMode == TakeoffMode.VERTICAL_LEVEL_OUT);
    }

    public boolean isRestocking() {
        return state == State.RESTOCK_LANDING || state == State.RESTOCK_WORK;
    }

    public boolean isAutoLogging() {
        return state == State.AUTOLOG_LANDING || state == State.AUTOLOG_WAIT_SAVE;
    }

    public boolean isLanding() {
        return state == State.EMERGENCY_LAND
                || state == State.REPAIR_LANDING
                || state == State.RESTOCK_LANDING
                || state == State.AUTOLOG_LANDING;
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
        return Math.max(8, (int) Math.floor(432.0 * pct / 100.0));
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

    public static int countXpBottles(LocalPlayer player) {
        if (player == null) {
            return 0;
        }
        int total = 0;
        ItemStack off = player.getOffhandItem();
        if (!off.isEmpty() && off.is(Items.EXPERIENCE_BOTTLE)) {
            total += off.getCount();
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(Items.EXPERIENCE_BOTTLE)) {
                total += st.getCount();
            }
        }
        return total;
    }

    public static int findXpBottleSlot(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        int sel = player.getInventory().getSelectedSlot();
        if (sel >= 0 && sel < 9 && player.getInventory().getItem(sel).is(Items.EXPERIENCE_BOTTLE)) {
            return sel;
        }
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getItem(i).is(Items.EXPERIENCE_BOTTLE)) {
                return i;
            }
        }
        for (int i = 9; i < 36; i++) {
            if (player.getInventory().getItem(i).is(Items.EXPERIENCE_BOTTLE)) {
                return i;
            }
        }
        return -1;
    }

    public static boolean isXpBottleShulker(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !ContainerContentReader.isShulkerStack(stack)) {
            return false;
        }
        ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
        if (contents == null) {
            return false;
        }
        return contents.nonEmptyItemCopyStream().anyMatch(st -> st.is(Items.EXPERIENCE_BOTTLE));
    }

    public static int findXpBottleShulkerSlot(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (isXpBottleShulker(st)) {
                return i;
            }
        }
        return -1;
    }

    public static boolean hasXpRepairSource(LocalPlayer player) {
        return countXpBottles(player) > 0 || findXpBottleShulkerSlot(player) >= 0;
    }

    public static boolean isElytraFullyRepaired(LocalPlayer player) {
        if (player == null) {
            return false;
        }
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        return !chest.isEmpty() && chest.is(Items.ELYTRA) && chest.getDamageValue() == 0;
    }

    public boolean canStartXpRepair(LocalPlayer player) {
        return hasMendingElytra(player) && hasXpRepairSource(player);
    }

    public boolean canStartAnyRepair(ClientLevel level, LocalPlayer player, ChunkVaultSettings s) {
        return canStartXpRepair(player) || canStartBaritoneRepair(level, player, s);
    }

    private static boolean isCombatWeapon(ItemStack st) {
        return st != null && !st.isEmpty()
                && (st.is(ItemTags.SWORDS) || st.is(ItemTags.AXES) || st.is(Items.MACE) || st.is(Items.TRIDENT));
    }

    private static int ensureItemInHotbarSafe(Minecraft mc, LocalPlayer player, int invSlot) {
        if (invSlot < 0) {
            return -1;
        }
        if (invSlot < 9) {
            return invSlot;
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
                if (!isCombatWeapon(st)
                        && !st.is(ItemTags.PICKAXES)
                        && !isSafeFlightRocket(st)
                        && !st.is(Items.TOTEM_OF_UNDYING)
                        && !st.is(Items.WATER_BUCKET)
                        && !st.is(Items.POWDER_SNOW_BUCKET)
                        && !st.is(Items.BUCKET)
                        && !ContainerContentReader.isShulkerStack(st)) {
                    targetHotbar = i;
                    break;
                }
            }
        }
        if (targetHotbar < 0) {
            for (int i = 8; i >= 0; i--) {
                ItemStack st = player.getInventory().getItem(i);
                if (!isCombatWeapon(st) && !st.is(Items.TOTEM_OF_UNDYING)) {
                    targetHotbar = i;
                    break;
                }
            }
        }
        if (targetHotbar < 0) {
            targetHotbar = 8;
        }
        swapInventoryAndHotbar(mc, player, invSlot, targetHotbar);
        return targetHotbar;
    }

    public boolean canStartRestock(LocalPlayer player, ChunkVaultSettings s) {
        if (!s.autopilotAutoRestock()) {
            return false;
        }
        return findFireworkShulkerSlot(player) >= 0
                || (!enderChestExhausted && hasEnderChest(player) && hasSilkTouchPickaxe(player, 15));
    }

    private void clearGotoState() {
        gotoMode = false;
        gotoTarget = null;
        gotoDimension = "";
        gotoLandOnArrival = false;
        gotoCustomY = false;
        gotoArrivalLandRequested = false;
    }

    private void resetFlightRuntimeFields() {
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
        flightSavedHotbarSlot = -1;
        glideClimbing = false;
        ecoRecover = false;
        ecoRocketsThisClimb = 0;
        evadeTicks = 0;
        takeoffActive = false;
        takeoffTicks = 0;
        takeoffBoostTicks = 0;
        midflightGroundRetries = 0;
        lastMidflightRetryMs = 0L;
        recentRocketFiredTicks = 0;
        resetXpRepairState();
        resetTakeoffPlan();
        jumpCooldown = 0;
        jumpRequested = false;
        hasLastSpeedPos = false;
        smoothedSpeedBps = 0.0;
        flightStartMs = System.currentTimeMillis();
        rocketsFired = 0;
    }

    private boolean prepareStartEquipment(Minecraft mc, ClientLevel level, LocalPlayer player, ChunkVaultSettings s) {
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
            } else if (!canStartAnyRepair(level, player, s)) {
                player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.elytra.low_durability")));
                return false;
            }
        }
        return true;
    }

    private boolean finishStartSequence(Minecraft mc, ClientLevel level, LocalPlayer player, ChunkVaultSettings s,
                                        boolean grounded, boolean needRepair, boolean needRestock, boolean ceilingBlocked) {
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
        if (grounded && needRepair) {
            if (canStartXpRepair(player)) {
                beginRepairXp(mc, level, player);
                return true;
            }
            if (canStartBaritoneRepair(level, player, s)) {
                beginRepairMining(mc, level, player);
                return true;
            }
        }
        if (grounded && ceilingBlocked && !canTakeoffFromSpot(level, player) && BaritoneBridge.isAvailable()) {
            enterRepairSurface(mc, level, player);
            return true;
        }
        takeoffActive = grounded;
        if (grounded) {
            planTakeoff(level, player);
        } else {
            takeoffMode = TakeoffMode.NONE;
        }
        if (!player.isFallFlying() && !player.onGround() && player.getDeltaMovement().y < -0.15) {
            sendStartFallFlying(mc, player);
        }
        state = State.FLYING;
        return true;
    }

    public boolean start() {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            return false;
        }
        ChunkVaultSettings s = ChunkVaultSettings.get();
        if (!prepareStartEquipment(mc, level, player, s)) {
            return false;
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
                String msgKey = s.autopilotStructureType().isOverworld()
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
        int ceilNeed = (Level.NETHER.equals(level.dimension()) && player.getY() < 126.5)
                ? 4
                : (Level.NETHER.equals(level.dimension()) ? 16 : 8);
        boolean ceilingBlocked = grounded && !isCeilingClear(level, player.getX(), player.getY(), player.getZ(), ceilNeed);

        if (grounded && rockets < 1 && !needRestock) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.elytra.alert.no_rockets")));
            return false;
        }
        if (grounded && ceilingBlocked && !needRepair && !needRestock
                && !canTakeoffFromSpot(level, player) && !BaritoneBridge.isAvailable()) {
            player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.takeoff_blocked")));
            return false;
        }

        if (GhastAutopilot.get().isActive()) {
            GhastAutopilot.get().stop();
        }

        clearGotoState();
        RoutePlanner.get().configure(s.autopilotRouteMode(), s.autopilotOverlap());
        RoutePlanner.get().reset();
        resetFlightRuntimeFields();

        finishStartSequence(mc, level, player, s, grounded, needRepair, needRestock, ceilingBlocked);
        if (state == State.FLYING) {
            player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                    + Lang.s("autopilot.elytra.started",
                    Lang.s("autopilot.mode." + s.autopilotRouteMode().id()),
                    s.autopilotTargetY(dim))));
        }
        return true;
    }

    public boolean startGoto(int x, Integer customY, int z, boolean landOnArrival) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) {
            return false;
        }
        ChunkVaultSettings s = ChunkVaultSettings.get();
        String dim = level.dimension().identifier().toString();
        boolean nether = Level.NETHER.equals(level.dimension());

        int tx = x;
        int tz = z;
        if (!RoutePlanner.isInsideSafeBorder(level, x, z, BORDER_MARGIN_ELYTRA)) {
            WorldBorder wb = level.getWorldBorder();
            tx = (int) Math.round(RoutePlanner.clampXToBorder(wb, x, BORDER_MARGIN_ELYTRA + 4.0));
            tz = (int) Math.round(RoutePlanner.clampZToBorder(wb, z, BORDER_MARGIN_ELYTRA + 4.0));
            player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s("autopilot.elytra.goto.clamped", tx, tz)));
        }

        int effectiveY;
        if (customY != null) {
            int minY = nether ? 35 : Math.max(level.getMinY() + 16, 16);
            int maxY = nether ? 118 : 318;
            effectiveY = Mth.clamp(customY, minY, maxY);
        } else if (nether && player.getY() < 126.5) {
            effectiveY = Mth.clamp(Mth.floor(player.getY()), 44, 96);
        } else {
            effectiveY = s.autopilotTargetY(dim);
        }

        String startMsg = Lang.s(
                landOnArrival ? "autopilot.elytra.goto.started_land" : "autopilot.elytra.goto.started",
                tx, tz, effectiveY);

        if (isActive() && player.isFallFlying()
                && (state == State.FLYING || state == State.AVOIDING || state == State.ORBIT_WAIT
                || state == State.EMERGENCY_LAND || state == State.REPAIR_LANDING
                || state == State.RESTOCK_LANDING || state == State.AUTOLOG_LANDING)) {
            if (GhastAutopilot.get().isActive()) {
                GhastAutopilot.get().stop();
            }
            gotoMode = true;
            gotoTarget = new BlockPos(tx, effectiveY, tz);
            gotoDimension = dim;
            gotoLandOnArrival = landOnArrival;
            gotoCustomY = customY != null;
            gotoArrivalLandRequested = false;
            currentTarget = gotoTarget;
            orbitAlertActive = false;
            alertReason = "";
            landSeekTarget = null;
            landingTarget = null;
            fastLandingPhase = FastLandingPhase.APPROACH;
            takeoffBoostTicks = 0;
            takeoffMode = TakeoffMode.NONE;
            avoidHoldTicks = 0;
            evadeTicks = 0;
            netherPathfinder.resetPath();
            netherEvadeMem.reset();
            state = State.FLYING;
            player.sendSystemMessage(Component.literal("§a[ChunkVault] " + startMsg));
            return true;
        }
        if (state == State.REPAIR_MINING || state == State.REPAIR_SURFACE) {
            BaritoneBridge.stop();
        }

        if (!prepareStartEquipment(mc, level, player, s)) {
            return false;
        }

        boolean grounded = !player.isFallFlying() && (player.onGround() || player.isInWater());
        boolean needRepair = !hasUsableElytra(player, elytraRepairThreshold());
        int rockets = countSafeRockets(player);
        boolean needRestock = rockets <= ROCKET_RESERVE && canStartRestock(player, s);
        int ceilNeed = (nether && player.getY() < 126.5) ? 4 : (nether ? 16 : 8);
        boolean ceilingBlocked = grounded && !isCeilingClear(level, player.getX(), player.getY(), player.getZ(), ceilNeed);

        if (grounded && rockets < 1 && !needRestock) {
            player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("autopilot.elytra.alert.no_rockets")));
            return false;
        }
        if (grounded && ceilingBlocked && !needRepair && !needRestock
                && !canTakeoffFromSpot(level, player) && !BaritoneBridge.isAvailable()) {
            player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.takeoff_blocked")));
            return false;
        }

        if (GhastAutopilot.get().isActive()) {
            GhastAutopilot.get().stop();
        }

        gotoMode = true;
        gotoTarget = new BlockPos(tx, effectiveY, tz);
        gotoDimension = dim;
        gotoLandOnArrival = landOnArrival;
        gotoCustomY = customY != null;
        gotoArrivalLandRequested = false;
        resetFlightRuntimeFields();
        currentTarget = gotoTarget;

        finishStartSequence(mc, level, player, s, grounded, needRepair, needRestock, ceilingBlocked);
        player.sendSystemMessage(Component.literal("§a[ChunkVault] " + startMsg));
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
        fastLandingPhase = FastLandingPhase.APPROACH;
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
        fastLandingPhase = FastLandingPhase.APPROACH;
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
        fastLandingPhase = FastLandingPhase.APPROACH;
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
        resetXpRepairState();
        resetTakeoffPlan();
        restockStep = RestockStep.NONE;
        restockUseEchest = false;
        restockTookFromEchest = false;
        restockEchestPos = null;
        restockShulkerPos = null;
        restockStepTicks = 0;
        restockTotalTicks = 0;
        restockBreakingStarted = false;
        restockShulkerSlotBeforeBreak = -1;
        restockShulkerCountBeforePlace = -1;
        restockShulkerPlaced = false;
        restockEchestCountBeforePlace = -1;
        restockEchestPlaced = false;
        restockBreakSlotWaitTicks = 0;
        restockCraftAttempted = false;
        autoLogDisconnectAfterSave = false;
        fireworkCrafter.reset();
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
        fastLandingPhase = FastLandingPhase.APPROACH;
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
        restockShulkerCountBeforePlace = -1;
        restockShulkerPlaced = false;
        restockEchestCountBeforePlace = -1;
        restockEchestPlaced = false;
        restockBreakSlotWaitTicks = 0;
        restockCraftAttempted = false;
        autoLogDisconnectAfterSave = false;
        fireworkCrafter.reset();
        state = State.RESTOCK_LANDING;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.9f);
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s("autopilot.elytra.restock.landing", spot.getX(), spot.getY(), spot.getZ())));
        }
    }

    public void beginAutoLogLanding(BlockPos spot) {
        beginAutoLogLanding(spot, ChunkVaultSettings.get().autopilotAutoLog());
    }

    public void beginAutoLogLanding(BlockPos spot, boolean disconnectAfterSave) {
        if (spot == null) {
            beginAutoLogWaitSave(disconnectAfterSave);
            return;
        }
        landSeekTarget = null;
        landingTarget = spot;
        fastLandingPhase = FastLandingPhase.APPROACH;
        orbitAlertActive = false;
        alertReason = "";
        autoLogTicks = 0;
        autoLogSaveTriggered = false;
        autoLogSaveDone = false;
        autoLogDisconnectAfterSave = disconnectAfterSave;
        state = State.AUTOLOG_LANDING;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.65f);
            String key = disconnectAfterSave ? "autopilot.elytra.autolog.landing" : "autopilot.elytra.norockets.landing";
            mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s(key, spot.getX(), spot.getY(), spot.getZ())));
        }
        SafetyMonitor.flashWindow(mc);
    }

    public void beginAutoLogWaitSave() {
        beginAutoLogWaitSave(ChunkVaultSettings.get().autopilotAutoLog());
    }

    public void beginAutoLogWaitSave(boolean disconnectAfterSave) {
        landingTarget = null;
        fastLandingPhase = FastLandingPhase.APPROACH;
        orbitAlertActive = false;
        autoLogTicks = 0;
        autoLogSaveTriggered = false;
        autoLogSaveDone = false;
        autoLogDisconnectAfterSave = disconnectAfterSave;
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
        netherPathfinder.clearAll();
        netherEvadeMem.reset();
        netherBelowRoofActive = false;
        stopInternal(State.IDLE, "", false);
        RoutePlanner.get().reset();
    }

    private void stopInternal(State nextState, String reason, boolean notify) {
        netherPathfinder.resetPath();
        netherEvadeMem.reset();
        netherBelowRoofActive = false;
        State prevState = state;
        boolean wasActive = isActive();
        state = nextState;
        alertReason = reason;
        landSeekTarget = null;
        currentTarget = null;
        landingTarget = null;
        fastLandingPhase = FastLandingPhase.APPROACH;
        clearGotoState();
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

        Minecraft mc = Minecraft.getInstance();
        if (prevState == State.REPAIR_MINING || prevState == State.REPAIR_SURFACE) {
            BaritoneBridge.stop();
        } else if ((prevState == State.REPAIR_XP && xpBreakingStarted)
                || (prevState == State.RESTOCK_WORK && restockBreakingStarted)) {
            if (mc.gameMode != null) {
                mc.gameMode.stopDestroyBlock();
            }
        }
        clearGroundWalk();
        resetXpRepairState();
        resetTakeoffPlan();
        restockBreakingStarted = false;
        restockShulkerCountBeforePlace = -1;
        restockShulkerPlaced = false;
        restockEchestCountBeforePlace = -1;
        restockEchestPlaced = false;
        restockBreakSlotWaitTicks = 0;
        restockCraftAttempted = false;
        autoLogDisconnectAfterSave = false;
        fireworkCrafter.reset();

        restoreSilkTouchPickaxe(mc);
        restorePendingSlot(mc);
        if (flightSavedHotbarSlot >= 0 && flightSavedHotbarSlot < 9 && mc.player != null) {
            mc.player.getInventory().setSelectedSlot(flightSavedHotbarSlot);
        }
        flightSavedHotbarSlot = -1;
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
        clearGroundWalk();
        if (mc == null) {
            return;
        }
        if (state != State.REPAIR_XP) {
            restorePendingSlot(mc);
        } else {
            pendingRestoreSlot = -1;
        }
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
        if (recentRocketFiredTicks > 0) {
            recentRocketFiredTicks--;
        }

        if (state == State.REPAIR_MINING) {
            tickRepairMining(mc, level, player);
            return;
        }
        if (state == State.REPAIR_XP) {
            tickRepairXp(mc, level, player);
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

        if ((player.onGround() || player.isInWater()) && isLanding()) {
            if (state == State.REPAIR_LANDING) {
                beginRepairAfterLanding(mc, level, player);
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
                if (gotoMode && gotoArrivalLandRequested && gotoTarget != null) {
                    BlockPos arrived = gotoTarget;
                    player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 1.2f);
                    player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                            + Lang.s("autopilot.elytra.goto.landed", arrived.getX(), arrived.getZ())));
                    SafetyMonitor.flashWindow(mc);
                    stopInternal(State.IDLE, "", false);
                    return;
                }
                if (!player.isFallFlying()) {
                    stopWithAlert(alertReason.isEmpty() ? Lang.s("autopilot.landed") : alertReason);
                    return;
                }
            }
        }

        if (player.isInWater() && !player.isFallFlying()) {
            if (state == State.REPAIR_LANDING) {
                beginRepairAfterLanding(mc, level, player);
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
                if (gotoMode && gotoArrivalLandRequested && gotoTarget != null) {
                    BlockPos arrived = gotoTarget;
                    player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 1.2f);
                    player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                            + Lang.s("autopilot.elytra.goto.landed", arrived.getX(), arrived.getZ())));
                    SafetyMonitor.flashWindow(mc);
                    stopInternal(State.IDLE, "", false);
                    return;
                }
                stopWithAlert(alertReason.isEmpty() ? Lang.s("autopilot.landed") : alertReason);
                return;
            }
        }

        if (player.onGround() && !player.isFallFlying()) {
            if (state == State.REPAIR_LANDING) {
                beginRepairAfterLanding(mc, level, player);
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
            if (state == State.EMERGENCY_LAND && gotoMode && gotoArrivalLandRequested && gotoTarget != null) {
                BlockPos arrived = gotoTarget;
                player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 1.2f);
                player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                        + Lang.s("autopilot.elytra.goto.landed", arrived.getX(), arrived.getZ())));
                SafetyMonitor.flashWindow(mc);
                stopInternal(State.IDLE, "", false);
                return;
            }
            if (takeoffBoostTicks > 0 && (player.getY() - takeoffStartY) < 4.0 && takeoffTicks < TAKEOFF_TIMEOUT_TICKS) {
                takeoffActive = true;
                takeoffBoostTicks = 0;
                state = State.REPAIR_TAKEOFF;
                if (takeoffMode == TakeoffMode.CAUTIOUS_SLOPED && canTakeoffVertically(level, player)) {
                    takeoffMode = TakeoffMode.VERTICAL_CLIMB;
                }
                tickTakeoffGround(level, player);
                return;
            }
            if (takeoffActive || state == State.REPAIR_TAKEOFF) {
                takeoffActive = true;
                tickTakeoffGround(level, player);
                return;
            }
            if (!isLanding() && countSafeRockets(player) >= 1 && hasUsableElytra(player, elytraRepairThreshold())) {
                long now = System.currentTimeMillis();
                if (now - lastMidflightRetryMs > 15_000L) {
                    midflightGroundRetries = 0;
                }
                if (midflightGroundRetries < 4) {
                    midflightGroundRetries++;
                    lastMidflightRetryMs = now;
                    takeoffActive = true;
                    takeoffTicks = 0;
                    takeoffBoostTicks = 0;
                    jumpCooldown = 0;
                    deployCooldown = 0;
                    state = State.FLYING;
                    planTakeoff(level, player);
                    tickTakeoffGround(level, player);
                    return;
                }
                stopWithAlert(Lang.s("autopilot.elytra.takeoff_blocked"));
                return;
            }
            stopInternal(State.IDLE, "", true);
            return;
        }

        if (!player.isFallFlying()) {
            boolean netherLow = Level.NETHER.equals(level.dimension()) && player.getY() < 126.5;
            if (takeoffActive) {
                player.setXRot(takeoffMode == TakeoffMode.VERTICAL_CLIMB ? -88.0f : (netherLow ? takeoffPitch : -52.0f));
            }
            if (!player.onGround() && deployCooldown == 0) {
                double velY = player.getDeltaMovement().y;
                if (takeoffActive && velY < 0.12) {
                    jumpRequested = true;
                    if (velY < -0.75) {
                        sendStartFallFlying(mc, player);
                    }
                    deployCooldown = 2;
                } else if (!takeoffActive && velY < -0.15) {
                    jumpRequested = true;
                    if (velY < -0.75) {
                        sendStartFallFlying(mc, player);
                    }
                    deployCooldown = 3;
                }
            }
            return;
        }

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        if (py >= takeoffStartY + 4.0) {
            midflightGroundRetries = 0;
        }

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
        int targetY = effectiveTargetY(dim);
        boolean nether = Level.NETHER.identifier().toString().equals(dim);

        if (takeoffActive || state == State.REPAIR_TAKEOFF) {
            takeoffActive = false;
            takeoffStartY = py;
            state = State.FLYING;
            if (takeoffMode == TakeoffMode.NONE) {
                planTakeoff(level, player);
                if (takeoffMode == TakeoffMode.NONE) {
                    takeoffMode = canTakeoffVertically(level, player)
                            ? TakeoffMode.VERTICAL_CLIMB : TakeoffMode.CAUTIOUS_SLOPED;
                    takeoffSafeY = nether ? Math.min(py + 8.0, NETHER_MAX_Y - 12.0) : py + 22.0;
                    takeoffYaw = player.getYRot();
                }
            }
            if (takeoffMode == TakeoffMode.VERTICAL_CLIMB && (!nether || py >= 126.5)) {
                takeoffBoostTicks = 160;
                player.setXRot(-88.0f);
                tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
                if (!verticalTakeoffNotified) {
                    verticalTakeoffNotified = true;
                    player.sendSystemMessage(Component.literal("§b[ChunkVault] " + Lang.s("autopilot.elytra.takeoff_vertical")));
                }
            } else if (nether && py < 126.5) {
                takeoffMode = TakeoffMode.CAUTIOUS_SLOPED;
                takeoffBoostTicks = 28;
                player.setYRot(takeoffYaw);
                player.setXRot(takeoffPitch);
                if (isImmediateEyePathClear(level, player, takeoffYaw, takeoffPitch, 3.0)) {
                    tryFireSafeRocket(mc, level, player, 12);
                }
            } else {
                takeoffBoostTicks = 110;
                player.setYRot(takeoffYaw);
                player.setXRot(-52.0f);
                tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
            }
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
            tickAirborneTakeoff(mc, level, player, px, py, pz, vel.y, horizSpeedBps, targetY, nether);
            return;
        }

        BlockPos target;
        if (gotoMode && gotoTarget != null) {
            if (!dim.equals(gotoDimension)) {
                stopInternal(State.IDLE, "", true);
                return;
            }
            if (landSeekTarget != null) {
                double ldx = landSeekTarget.getX() + 0.5 - px;
                double ldz = landSeekTarget.getZ() + 0.5 - pz;
                if (ldx * ldx + ldz * ldz < 32.0 * 32.0) {
                    landSeekTarget = null;
                    target = new BlockPos(gotoTarget.getX(), targetY, gotoTarget.getZ());
                } else {
                    target = new BlockPos(landSeekTarget.getX(), targetY, landSeekTarget.getZ());
                }
            } else {
                double gdx = gotoTarget.getX() + 0.5 - px;
                double gdz = gotoTarget.getZ() + 0.5 - pz;
                double gDistSq = gdx * gdx + gdz * gdz;
                boolean targetChunkLoaded = level.hasChunk(gotoTarget.getX() >> 4, gotoTarget.getZ() >> 4);
                if (gotoLandOnArrival && ((gDistSq <= 48.0 * 48.0 && targetChunkLoaded) || gDistSq <= 22.0 * 22.0)) {
                    BlockPos spot = SafetyMonitor.findGotoLandingSpot(level, player, gotoTarget);
                    if (spot != null) {
                        gotoArrivalLandRequested = true;
                        String msgKey = nether ? "autopilot.elytra.goto.arrived_nether_land" : "autopilot.elytra.goto.arrived_land";
                        beginEmergencyLanding(spot, Lang.s(msgKey, gotoTarget.getX(), gotoTarget.getZ()));
                        return;
                    }
                    if (gDistSq <= 22.0 * 22.0) {
                        beginOrbitAlert(Lang.s("autopilot.elytra.goto.arrived_noland",
                                gotoTarget.getX(), gotoTarget.getZ()));
                        return;
                    }
                } else if (!gotoLandOnArrival && gDistSq <= 22.0 * 22.0) {
                    beginOrbitAlert(Lang.s("autopilot.elytra.goto.arrived",
                            gotoTarget.getX(), gotoTarget.getZ()));
                    return;
                }
                target = new BlockPos(gotoTarget.getX(), targetY, gotoTarget.getZ());
            }
        } else {
            RoutePlanner planner = RoutePlanner.get();
            planner.configure(s.autopilotRouteMode(), s.autopilotOverlap());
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
        }

        currentTarget = target;

        if (nether && py < 126.5) {
            netherBelowRoofActive = true;
            netherPathfinder.tickClientCache(level, player.position(), player.getLookAngle());
            boolean fixedGoalY = gotoMode && gotoTarget != null && gotoCustomY;
            int goalY = fixedGoalY ? Mth.clamp(gotoTarget.getY(), 38, 114) : 72;
            BlockPos pathGoal = new BlockPos(target.getX(), goalY, target.getZ());
            tickNetherPathfindingFlight(mc, level, player, s, px, py, pz, vel, pathGoal, fixedGoalY);
            return;
        }
        netherBelowRoofActive = false;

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

    private static NetherElytraController.BlockHazardProbe buildNetherProbe(
            ClientLevel level, boolean hasSeed, long seed) {
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        return (bx, by, bz) -> {
            if (by <= 32 || by >= 123) {
                return true;
            }
            if (level.hasChunk(bx >> 4, bz >> 4)) {
                mpos.set(bx, by, bz);
                return isTakeoffObstacle(level, mpos);
            }
            return hasSeed && NetherSeedTerrain.isSolidExact(seed, bx, by, bz);
        };
    }

    private void tickNetherPathfindingFlight(Minecraft mc, ClientLevel level, LocalPlayer player,
                                             ChunkVaultSettings s,
                                             double px, double py, double pz, Vec3 vel,
                                             BlockPos pathGoal, boolean fixedGoalY) {
        if (!RoutePlanner.isInsideSafeBorder(level, px, pz, BORDER_MARGIN_ELYTRA + 4.0)) {
            WorldBorder wb = level.getWorldBorder();
            double safeX = RoutePlanner.clampXToBorder(wb, px, BORDER_MARGIN_ELYTRA + 16.0);
            double safeZ = RoutePlanner.clampZToBorder(wb, pz, BORDER_MARGIN_ELYTRA + 16.0);
            float inwardYaw = (float) Math.toDegrees(Math.atan2(-(safeX - px), safeZ - pz));
            turnYawSmooth(player, inwardYaw, 16.0f);
            stepPitch(player, 0.0f, 8.0f);
            state = State.AVOIDING;
            return;
        }

        boolean hasSeed = s.hasEffectiveNetherSeed();
        long seed = s.effectiveNetherSeed().orElse(0L);
        Vec3 pos = player.position();
        List<Vec3> path = netherPathfinder.activePath();
        boolean rocketActive = isRocketActive(level, player) || recentRocketFiredTicks > 0;

        NetherElytraController.BlockHazardProbe probe = buildNetherProbe(level, hasSeed, seed);
        NetherElytraController.ControlOutput out = NetherElytraController.computeControl(
                probe,
                path,
                pathGoal,
                pos,
                vel,
                player.getYRot(),
                player.getXRot(),
                rocketActive,
                s.autopilotElytraSpeed(),
                netherEvadeMem);

        netherPathfinder.requestPathIfNeeded(pos, pathGoal, fixedGoalY, hasSeed, seed, out.requestReplan());

        state = out.avoiding() ? State.AVOIDING : State.FLYING;
        player.setYRot(out.nextYaw());
        player.setXRot(out.nextPitch());

        if (out.fireRocket()) {
            tryFireSafeRocket(mc, level, player, 18);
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

    private void tickAirborneTakeoff(Minecraft mc, ClientLevel level, LocalPlayer player,
                                     double px, double py, double pz, double velY,
                                     double horizSpeedBps, int targetY, boolean nether) {
        switch (takeoffMode) {
            case VERTICAL_CLIMB -> {
                stepPitchUnclamped(player, -88.0f, 20.0f);
                turnYawSmooth(player, takeoffYaw, 4.0f);
                boolean needVerticalPush = velY < 0.55 || (py < takeoffSafeY - 6.0 && velY < 0.90);
                if (player.getXRot() <= -75.0f && !isRocketActive(level, player) && needVerticalPush) {
                    tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
                }
                boolean clear = nether
                        ? (py >= Math.min(takeoffSafeY, NETHER_MAX_Y - 8.0) || !isCeilingClear(level, px, py, pz, 8))
                        : ((py >= takeoffSafeY && isSurroundingClearHorizontal(level, px, py, pz, 16.0))
                                || py >= Math.max(targetY + 4.0, takeoffSafeY));
                if (clear || takeoffBoostTicks == 0) {
                    takeoffMode = TakeoffMode.VERTICAL_LEVEL_OUT;
                    verticalLevelOutTicks = 24;
                    takeoffBoostTicks = 24;
                }
            }
            case VERTICAL_LEVEL_OUT -> {
                verticalLevelOutTicks--;
                turnYawSmooth(player, takeoffYaw, 10.0f);
                stepPitchUnclamped(player, -20.0f, 6.0f);
                if (player.getXRot() >= -55.0f && horizSpeedBps < 18.0) {
                    tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
                }
                if (verticalLevelOutTicks <= 0 || (player.getXRot() >= -30.0f && horizSpeedBps >= 18.0)) {
                    takeoffBoostTicks = 0;
                    takeoffMode = TakeoffMode.NONE;
                }
            }
            default -> {
                if (nether && py < 126.5) {
                    float desiredPitch = isCeilingClear(level, px, py, pz, 5) ? takeoffPitch : -6.0f;
                    turnYawSmooth(player, takeoffYaw, 14.0f);
                    stepPitch(player, desiredPitch, 8.0f);
                    if (!isRocketActive(level, player)
                            && recentRocketFiredTicks == 0
                            && horizSpeedBps < 11.0
                            && takeoffBoostTicks > 4
                            && isImmediateEyePathClear(level, player, takeoffYaw, desiredPitch, 3.0)) {
                        tryFireSafeRocket(mc, level, player, 12);
                    }
                    if ((py >= takeoffStartY + 2.8 && horizSpeedBps >= 12.0) || takeoffBoostTicks == 0) {
                        takeoffBoostTicks = 0;
                        takeoffMode = TakeoffMode.NONE;
                    }
                    return;
                }
                if (isForwardClimbConeBlocked(level, px, py, pz, player.getYRot())) {
                    takeoffMode = TakeoffMode.VERTICAL_CLIMB;
                    takeoffSafeY = Math.max(takeoffSafeY, findNearbyMaxObstacleY(level, px, py, pz, 18) + 8.0);
                    takeoffBoostTicks = Math.max(takeoffBoostTicks, 140);
                    player.setXRot(-88.0f);
                    tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
                    if (!verticalTakeoffNotified) {
                        verticalTakeoffNotified = true;
                        player.sendSystemMessage(Component.literal("§b[ChunkVault] " + Lang.s("autopilot.elytra.takeoff_vertical")));
                    }
                    return;
                }
                turnYawSmooth(player, takeoffYaw, 10.0f);
                easePitch(player, -50.0f, 6.0f);
                if (player.getXRot() <= -30.0f && (horizSpeedBps < 26.0 || velY < 0.45)) {
                    tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
                }
                double needGain = nether ? 10.0 : 22.0;
                boolean clear = nether
                        ? (py - takeoffStartY >= needGain && horizSpeedBps >= 16.0)
                        : ((py >= takeoffSafeY || (py - takeoffStartY >= needGain
                                && isSurroundingClearHorizontal(level, px, py, pz, 14.0)))
                                && horizSpeedBps >= 16.0);
                if (clear) {
                    takeoffBoostTicks = 0;
                    takeoffMode = TakeoffMode.NONE;
                } else if (takeoffBoostTicks == 0 && !nether && !isSurroundingClearHorizontal(level, px, py, pz, 12.0)) {
                    takeoffMode = TakeoffMode.VERTICAL_CLIMB;
                    takeoffSafeY = Math.max(takeoffSafeY, findNearbyMaxObstacleY(level, px, py, pz, 18) + 8.0);
                    takeoffBoostTicks = 100;
                    player.setXRot(-88.0f);
                    tryFireSafeRocket(mc, level, player, ECO_ROCKET_COOLDOWN_TICKS);
                    if (!verticalTakeoffNotified) {
                        verticalTakeoffNotified = true;
                        player.sendSystemMessage(Component.literal("§b[ChunkVault] " + Lang.s("autopilot.elytra.takeoff_vertical")));
                    }
                }
            }
        }
    }

    private void tickTakeoffGround(ClientLevel level, LocalPlayer player) {
        takeoffTicks++;
        if (takeoffTicks > TAKEOFF_TIMEOUT_TICKS) {
            takeoffActive = false;
            takeoffMode = TakeoffMode.NONE;
            stopWithAlert(Lang.s("autopilot.elytra.takeoff_failed"));
            return;
        }
        if (takeoffMode == TakeoffMode.NONE) {
            if (!planTakeoff(level, player)) {
                takeoffActive = false;
                if (BaritoneBridge.isAvailable()) {
                    enterRepairSurface(Minecraft.getInstance(), level, player);
                } else {
                    stopWithAlert(Lang.s("autopilot.elytra.takeoff_blocked"));
                }
                return;
            }
        }
        if (takeoffTicks <= 2 && !isSafeFlightRocket(player.getOffhandItem())) {
            Minecraft mc = Minecraft.getInstance();
            int hb = findSafeRocketHotbarSlot(player);
            if (hb < 0) {
                hb = pullSafeRocketToHotbar(mc, player);
            }
            if (hb >= 0) {
                player.getInventory().setSelectedSlot(hb);
            }
        }
        if (takeoffTicks > 20 && takeoffMode == TakeoffMode.CAUTIOUS_SLOPED && canTakeoffVertically(level, player)) {
            takeoffMode = TakeoffMode.VERTICAL_CLIMB;
            if (!verticalTakeoffNotified) {
                verticalTakeoffNotified = true;
                player.sendSystemMessage(Component.literal("§b[ChunkVault] " + Lang.s("autopilot.elytra.takeoff_vertical")));
            }
        }
        player.setYRot(takeoffYaw);
        boolean netherLow = Level.NETHER.equals(level.dimension()) && player.getY() < 126.5;
        player.setXRot(takeoffMode == TakeoffMode.VERTICAL_CLIMB ? -88.0f : (netherLow ? takeoffPitch : -52.0f));
        if (takeoffTicks < 3) {
            return;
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
        int effectiveOrbitY = targetY;
        if (Level.NETHER.equals(level.dimension()) && py < 126.5) {
            effectiveOrbitY = Math.min(targetY, 96);
            if (!isCeilingClear(level, player.getX(), py, player.getZ(), 8)) {
                effectiveOrbitY = Math.max(42, Math.min(effectiveOrbitY, Mth.floor(py) - 4));
            }
        }
        double dy = effectiveOrbitY - py;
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
        if (ChunkVaultSettings.get().autopilotLandingMode() == ElytraLandingMode.SPIRAL) {
            tickSpiralLanding(mc, level, player, px, py, pz, horizSpeedBps);
        } else {
            tickFastDiveLanding(mc, level, player, px, py, pz, horizSpeedBps);
        }
    }

    public static double computeFlareAltitude(double velY) {
        return Mth.clamp(20.0 + Math.max(0.0, (-velY - 0.8) * 5.0), 20.0, 25.0);
    }

    public static FastLandingControl computeFastLandingControl(FastLandingPhase currentPhase,
                                                               double dist,
                                                               double heightAbove,
                                                               double velY,
                                                               double horizSpeedBps) {
        FastLandingPhase phase = currentPhase == null ? FastLandingPhase.APPROACH : currentPhase;
        double flareAlt = computeFlareAltitude(velY);

        if (phase == FastLandingPhase.TOUCHDOWN) {
            if (velY >= -0.48 && horizSpeedBps <= 14.0 && heightAbove <= 8.0) {
                float pitch = velY < -0.38
                        ? -24.0f
                        : (horizSpeedBps > 9.5 ? -16.0f : (heightAbove > 2.5 && velY > -0.10 ? 2.0f : -4.0f));
                float pitchStep = velY < -0.38 ? 14.0f : (horizSpeedBps > 9.5 ? 10.0f : 8.0f);
                boolean steer = dist > 2.5;
                boolean brake = !steer && horizSpeedBps > 9.5;
                return new FastLandingControl(FastLandingPhase.TOUCHDOWN, pitch, pitchStep, steer, 14.0f, brake, false);
            }
        }

        if (phase == FastLandingPhase.FINAL_GLIDE
                && heightAbove <= 28.0
                && velY >= -0.50
                && horizSpeedBps <= 15.0) {
            if (heightAbove <= 5.5) {
                float pitch = velY < -0.38
                        ? -24.0f
                        : (horizSpeedBps > 9.5 ? -16.0f : (heightAbove > 2.5 && velY > -0.10 ? 2.0f : -4.0f));
                float pitchStep = velY < -0.38 ? 14.0f : (horizSpeedBps > 9.5 ? 10.0f : 8.0f);
                boolean steer = dist > 2.5;
                boolean brake = !steer && horizSpeedBps > 9.5;
                return new FastLandingControl(FastLandingPhase.TOUCHDOWN, pitch, pitchStep, steer, 14.0f, brake, false);
            }
            float pitch = Mth.clamp((float) (heightAbove * 1.1), 8.0f, 24.0f);
            boolean steer = dist > 3.0;
            boolean brake = !steer && horizSpeedBps > 10.0;
            return new FastLandingControl(FastLandingPhase.FINAL_GLIDE, pitch, 8.0f, steer, steer ? 16.0f : 12.0f, brake, false);
        }

        boolean fastDescentNearGround = heightAbove <= flareAlt && velY < -0.60;
        boolean inFlareZone = dist <= 28.0 && heightAbove <= flareAlt && (velY < -0.40 || horizSpeedBps > 11.5);
        boolean continueFlare = phase == FastLandingPhase.FLARE && (velY < -0.35 || horizSpeedBps > 13.0);
        // If flared so hard we climbed well above flareAlt again without descending, re-enter DIVE cleanly
        if (phase == FastLandingPhase.FLARE && heightAbove > flareAlt + 8.0 && velY >= -0.20) {
            continueFlare = false;
        }
        if (fastDescentNearGround || inFlareZone || continueFlare) {
            // Prevent infinite bounce/zoom-climb: if actively climbing (velY > 0.08), level pitch and bleed speed via sharp turn
            float flarePitch;
            if (velY > 0.08) {
                flarePitch = heightAbove < 10.0 ? -4.0f : 4.0f;
            } else {
                flarePitch = velY < -0.60 ? -45.0f : ((velY < -0.30 || horizSpeedBps > 15.0) ? -40.0f : -35.0f);
            }
            boolean steer = (dist > 10.0 && velY <= 0.08) || horizSpeedBps <= 13.0;
            boolean brake = !steer;
            float yawStep = brake ? 32.0f : 16.0f;
            return new FastLandingControl(FastLandingPhase.FLARE, flarePitch, 24.0f, steer, yawStep, brake, false);
        }

        if (dist <= 28.0 && heightAbove <= flareAlt) {
            if (heightAbove <= 5.5) {
                float pitch = (heightAbove > 1.5 && velY > -0.12 && horizSpeedBps <= 9.5) ? 3.0f : -4.0f;
                boolean steer = dist > 2.5;
                return new FastLandingControl(FastLandingPhase.TOUCHDOWN, pitch, 8.0f, steer, 14.0f, false, false);
            }
            float pitch = Mth.clamp((float) (heightAbove * 1.1), 8.0f, 24.0f);
            boolean steer = dist > 3.0;
            return new FastLandingControl(FastLandingPhase.FINAL_GLIDE, pitch, 8.0f, steer, steer ? 16.0f : 12.0f, false, false);
        }

        if (dist > 28.0 && heightAbove <= 5.5) {
            return new FastLandingControl(
                    FastLandingPhase.APPROACH, -14.0f, 14.0f, true, 12.0f, false, horizSpeedBps < 14.0);
        }

        double dropNeeded = Math.max(0.0, heightAbove - flareAlt);
        double slopeDeg = Math.toDegrees(Math.atan2(dropNeeded, Math.max(1.0, dist)));
        if (heightAbove > flareAlt && (dist <= 28.0 || slopeDeg >= 48.0)) {
            float divePitch = Mth.clamp((float) Math.max(55.0, slopeDeg), 55.0f, 70.0f);
            boolean steer = dist > 14.0;
            return new FastLandingControl(FastLandingPhase.DIVE, divePitch, 14.0f, steer, 12.0f, false, false);
        }

        float approachPitch = heightAbove <= flareAlt
                ? Mth.clamp((float) slopeDeg, -4.0f, 12.0f)
                : Mth.clamp((float) slopeDeg, 4.0f, 55.0f);
        boolean allowRocket = horizSpeedBps < 14.0 && dist > 40.0 && heightAbove < 28.0;
        return new FastLandingControl(FastLandingPhase.APPROACH, approachPitch, 8.0f, true, 10.0f, false, allowRocket);
    }

    private static double sampleMotionBlockingGround(ClientLevel level, double py, int sx, int sz, double currentGround) {
        if (!level.hasChunk(sx >> 4, sz >> 4)) {
            return currentGround;
        }
        if (Level.NETHER.equals(level.dimension()) && py < 126.0) {
            int startY = Math.min(122, Mth.floor(py));
            BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
            for (int y = startY; y >= Math.max(level.getMinY(), (int) Math.floor(currentGround) - 2); y--) {
                mpos.set(sx, y, sz);
                BlockState st = level.getBlockState(mpos);
                if (!st.isAir() && (!st.getCollisionShape(level, mpos).isEmpty() || !st.getFluidState().isEmpty())) {
                    return Math.max(currentGround, y + 1.0);
                }
            }
            return currentGround;
        }
        int h = level.getHeight(Heightmap.Types.MOTION_BLOCKING, sx, sz);
        if (h < py + 2.0 && h > currentGround) {
            return h;
        }
        return currentGround;
    }

    private static double computeEffectiveGroundY(ClientLevel level, double px, double py, double pz,
                                                  Vec3 vel, double distToTarget, BlockPos target) {
        double groundY = target.getY() + 1.0;
        int bx = Mth.floor(px);
        int bz = Mth.floor(pz);
        groundY = sampleMotionBlockingGround(level, py, bx, bz, groundY);
        groundY = sampleMotionBlockingGround(level, py, bx + 1, bz, groundY);
        groundY = sampleMotionBlockingGround(level, py, bx - 1, bz, groundY);
        groundY = sampleMotionBlockingGround(level, py, bx, bz + 1, groundY);
        groundY = sampleMotionBlockingGround(level, py, bx, bz - 1, groundY);
        if (distToTarget > 5.0) {
            groundY = sampleMotionBlockingGround(level, py, bx + 3, bz, groundY);
            groundY = sampleMotionBlockingGround(level, py, bx - 3, bz, groundY);
            groundY = sampleMotionBlockingGround(level, py, bx, bz + 3, groundY);
            groundY = sampleMotionBlockingGround(level, py, bx, bz - 3, groundY);
            double horizVel = Math.hypot(vel.x, vel.z);
            if (horizVel > 0.08) {
                double ux = vel.x / horizVel;
                double uz = vel.z / horizVel;
                groundY = sampleMotionBlockingGround(level, py, Mth.floor(px + ux * 4.0), Mth.floor(pz + uz * 4.0), groundY);
                groundY = sampleMotionBlockingGround(level, py, Mth.floor(px + ux * 9.0), Mth.floor(pz + uz * 9.0), groundY);
            }
        }
        return groundY;
    }

    private void tickFastDiveLanding(Minecraft mc, ClientLevel level, LocalPlayer player,
                                     double px, double py, double pz, double horizSpeedBps) {
        double dx = landingTarget.getX() + 0.5 - px;
        double dz = landingTarget.getZ() + 0.5 - pz;
        double dist = Math.hypot(dx, dz);
        Vec3 vel = player.getDeltaMovement();
        double effectiveGroundY = computeEffectiveGroundY(level, px, py, pz, vel, dist, landingTarget);
        double heightAbove = py - effectiveGroundY;

        FastLandingControl ctrl = computeFastLandingControl(fastLandingPhase, dist, heightAbove, vel.y, horizSpeedBps);
        fastLandingPhase = ctrl.nextPhase();

        float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        if (ctrl.steerToTarget()) {
            turnYawSmooth(player, desiredYaw, ctrl.yawStep());
        } else if (ctrl.brakingTurn()) {
            player.setYRot(Mth.wrapDegrees(player.getYRot() + ctrl.yawStep()));
        } else if (ctrl.nextPhase() == FastLandingPhase.DIVE) {
            // Smooth descending corkscrew around the landing cylinder (no 180-deg whiplash)
            double rx = px - (landingTarget.getX() + 0.5);
            double rz = pz - (landingTarget.getZ() + 0.5);
            double rLen = Math.max(1.0, Math.hypot(rx, rz));
            double tangX = -rz / rLen;
            double tangZ = rx / rLen;
            double radialBias = Mth.clamp((7.0 - rLen) / 8.0, -0.6, 0.6);
            double steerX = tangX + (rx / rLen) * radialBias;
            double steerZ = tangZ + (rz / rLen) * radialBias;
            float orbitYaw = (float) Math.toDegrees(Math.atan2(-steerX, steerZ));
            turnYawSmooth(player, orbitYaw, 14.0f);
        }

        stepPitch(player, ctrl.targetPitch(), ctrl.pitchStep());

        if (ctrl.allowRocket()) {
            tryFireSafeRocket(mc, level, player);
        }
    }

    private void tickSpiralLanding(Minecraft mc, ClientLevel level, LocalPlayer player,
                                   double px, double py, double pz, double horizSpeedBps) {
        double tx = landingTarget.getX() + 0.5;
        double tz = landingTarget.getZ() + 0.5;
        double dx = tx - px;
        double dz = tz - pz;
        double dist = Math.hypot(dx, dz);
        Vec3 vel = player.getDeltaMovement();
        double effectiveGroundY = computeEffectiveGroundY(level, px, py, pz, vel, dist, landingTarget);
        double heightAbove = py - effectiveGroundY;
        double velY = vel.y;

        if (heightAbove <= 5.0) {
            if (horizSpeedBps > 9.5 || velY < -0.42) {
                player.setYRot(Mth.wrapDegrees(player.getYRot() + 26.0f));
                stepPitch(player, velY < -0.42 ? -22.0f : -8.0f, 12.0f);
            } else {
                if (dist > 3.0) {
                    float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                    turnYawSmooth(player, desiredYaw, 16.0f);
                }
                float pitch = heightAbove > 1.5 && velY > -0.10 ? 2.0f : -4.0f;
                stepPitch(player, pitch, 8.0f);
            }
            return;
        }

        if (dist > 34.0) {
            float desiredYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            turnYawSmooth(player, desiredYaw, MAX_YAW_STEP);
            float desiredPitch = heightAbove > 40.0 ? Mth.clamp((float) (heightAbove * 0.35), 14.0f, 26.0f) : 10.0f;
            smoothPitch(player, desiredPitch);
            if (horizSpeedBps < 14.0 && dist > 48.0 && heightAbove < 25.0) {
                tryFireSafeRocket(mc, level, player);
            }
            return;
        }

        // Smooth tangent-circle spiral with shrinking radius and bounded airspeed
        double rx = px - tx;
        double rz = pz - tz;
        double rLen = Math.max(0.5, dist);
        double targetRadius = Mth.clamp(heightAbove * 0.35, 5.0, 18.0);
        double tangX = -rz / rLen;
        double tangZ = rx / rLen;
        double radialGain = Mth.clamp((targetRadius - rLen) / 14.0, -0.75, 0.75);
        double steerX = tangX + (rx / rLen) * radialGain;
        double steerZ = tangZ + (rz / rLen) * radialGain;
        float spiralYaw = (float) Math.toDegrees(Math.atan2(-steerX, steerZ));
        turnYawSmooth(player, spiralYaw, 18.0f);

        float targetPitch;
        float pitchStep;
        if (velY < -0.55) {
            targetPitch = -22.0f;
            pitchStep = 14.0f;
        } else if (horizSpeedBps > 16.5) {
            targetPitch = -4.0f;
            pitchStep = 10.0f;
        } else if (heightAbove > 18.0) {
            targetPitch = 20.0f;
            pitchStep = 6.0f;
        } else {
            targetPitch = 10.0f;
            pitchStep = 6.0f;
        }
        stepPitch(player, targetPitch, pitchStep);
    }

    private void beginRepairAfterLanding(Minecraft mc, ClientLevel level, LocalPlayer player) {
        fastLandingPhase = FastLandingPhase.APPROACH;
        if (canStartXpRepair(player)) {
            beginRepairXp(mc, level, player);
            return;
        }
        if (canStartBaritoneRepair(level, player, ChunkVaultSettings.get())) {
            beginRepairMining(mc, level, player);
            return;
        }
        stopWithAlert(Lang.s("autopilot.elytra.alert.durability"));
    }

    private void resetXpRepairState() {
        xpStep = XpRepairStep.NONE;
        xpShulkerPos = null;
        xpShulkerKeepPlaced = false;
        xpShulkerCountBeforePlace = -1;
        xpShulkerPlaced = false;
        xpBreakSlotWaitTicks = 0;
        xpStepTicks = 0;
        xpTotalTicks = 0;
        xpBreakingStarted = false;
        xpThrowCooldown = 0;
        xpCombatPauseTicks = 0;
        xpLastHurtMobTs = -1;
        xpCombatPaused = false;
        xpCombatPausedNotified = false;
        xpSavedHotbarSlot = -1;
        clearGroundWalk();
    }

    private void setXpStep(XpRepairStep next) {
        this.xpStep = next;
        this.xpStepTicks = 0;
        this.xpBreakingStarted = false;
        this.xpBreakSlotWaitTicks = 0;
    }

    private void beginRepairXp(Minecraft mc, ClientLevel level, LocalPlayer player) {
        landingTarget = null;
        resetXpRepairState();
        xpSavedHotbarSlot = player.getInventory().getSelectedSlot();
        xpLastHurtMobTs = player.getLastHurtMobTimestamp();
        state = State.REPAIR_XP;
        setXpStep(XpRepairStep.DECIDE);
        player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.repair.xp_start")));
    }

    private static boolean hasNearbyXpOrbs(ClientLevel level, LocalPlayer player) {
        return !level.getEntitiesOfClass(ExperienceOrb.class, player.getBoundingBox().inflate(3.0)).isEmpty();
    }

    private static BlockPos findXpShulkerPlacementSpot(ClientLevel level, LocalPlayer player) {
        BlockPos base = player.blockPosition();
        int[][] nearOffsets = {
                {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {-1, 1}, {1, -1}, {-1, -1}
        };
        int[][] farOffsets = {
                {2, 0}, {-2, 0}, {0, 2}, {0, -2},
                {2, 1}, {2, -1}, {-2, 1}, {-2, -1},
                {1, 2}, {-1, 2}, {1, -2}, {-1, -2}
        };
        BlockPos found = findXpShulkerSpotFromOffsets(level, player, base, nearOffsets);
        if (found != null) {
            return found;
        }
        return findXpShulkerSpotFromOffsets(level, player, base, farOffsets);
    }

    private static BlockPos findXpShulkerSpotFromOffsets(ClientLevel level, LocalPlayer player,
                                                        BlockPos base, int[][] offsets) {
        Vec3 eye = player.getEyePosition();
        for (int pass = 0; pass < 2; pass++) {
            boolean requireAir = (pass == 0);
            for (int[] off : offsets) {
                for (int dy : new int[]{0, -1, 1}) {
                    BlockPos cand = base.offset(off[0], dy, off[1]);
                    if (Vec3.atCenterOf(cand).distanceToSqr(eye) > 3.8 * 3.8) {
                        continue;
                    }
                    if (player.getBoundingBox().intersects(new AABB(cand))) {
                        continue;
                    }
                    BlockState below = level.getBlockState(cand.below());
                    BlockState at = level.getBlockState(cand);
                    BlockState above = level.getBlockState(cand.above());
                    if (below.isAir() || !below.getFluidState().isEmpty()
                            || !below.isFaceSturdy(level, cand.below(), Direction.UP)) {
                        continue;
                    }
                    if (!at.getFluidState().isEmpty() || !above.getFluidState().isEmpty()) {
                        continue;
                    }
                    boolean spaceOk = requireAir
                            ? (at.isAir() && above.isAir())
                            : (at.canBeReplaced() && above.canBeReplaced());
                    if (spaceOk) {
                        return cand;
                    }
                }
            }
        }
        return null;
    }

    private void tickRepairXp(Minecraft mc, ClientLevel level, LocalPlayer player) {
        if (mc.gameMode == null) {
            finishOrFallbackXpRepair(mc, level, player, false);
            return;
        }

        boolean meteorEngaged = com.chunkvault.bot.CombatGuard.isAnyKillAuraEngaged();
        int hurtTs = player.getLastHurtMobTimestamp();
        boolean justHitMob = xpLastHurtMobTs >= 0 && hurtTs != xpLastHurtMobTs;
        xpLastHurtMobTs = hurtTs;
        boolean weaponSwing = xpStep != XpRepairStep.BREAK_SHULKER
                && player.isSwinging()
                && isCombatWeapon(player.getMainHandItem());

        if (meteorEngaged || justHitMob || weaponSwing) {
            xpCombatPauseTicks = XP_COMBAT_HOLD_TICKS;
        }
        if (xpCombatPauseTicks > 0) {
            xpCombatPauseTicks--;
            xpCombatPaused = true;
            clearGroundWalk();
            if (player.containerMenu != player.inventoryMenu) {
                player.closeContainer();
            }
            if (xpBreakingStarted) {
                mc.gameMode.stopDestroyBlock();
                xpBreakingStarted = false;
            }
            if (!xpCombatPausedNotified) {
                xpCombatPausedNotified = true;
                player.sendSystemMessage(Component.literal("§6[ChunkVault] " + Lang.s("autopilot.elytra.repair.xp_paused_combat")));
            }
            return;
        }
        xpCombatPaused = false;
        if (xpCombatPausedNotified) {
            xpCombatPausedNotified = false;
            player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.elytra.repair.xp_resumed")));
        }

        xpTotalTicks++;
        xpStepTicks++;
        if (xpThrowCooldown > 0) {
            xpThrowCooldown--;
        }

        if (xpTotalTicks > XP_MAX_ACTIVE_TICKS) {
            boolean hasPlacedBlock = xpShulkerPos != null && isShulkerBlockAt(level, xpShulkerPos);
            boolean needsCountRecovery = xpShulkerPlaced && xpShulkerCountBeforePlace > 0
                    && countAllShulkers(player) < xpShulkerCountBeforePlace;
            ItemEntity droppedItem = findDroppedShulkerNear(level, xpShulkerPos, player, 10.0);
            if ((hasPlacedBlock || needsCountRecovery || droppedItem != null)
                    && xpTotalTicks <= XP_MAX_ACTIVE_TICKS + 400) {
                if (xpStep != XpRepairStep.OPEN_SHULKER_RETURN
                        && xpStep != XpRepairStep.PUT_XP_BACK
                        && xpStep != XpRepairStep.CLOSE_SHULKER_RETURN
                        && xpStep != XpRepairStep.BREAK_SHULKER
                        && xpStep != XpRepairStep.PICKUP_SHULKER) {
                    if (player.containerMenu != player.inventoryMenu) {
                        player.closeContainer();
                    }
                    mc.gameMode.stopDestroyBlock();
                    if (hasPlacedBlock) {
                        if (countEmptyInventorySlots(player) == 0 && countXpBottles(player) > 0) {
                            setXpStep(XpRepairStep.OPEN_SHULKER_RETURN);
                        } else {
                            setXpStep(XpRepairStep.BREAK_SHULKER);
                        }
                    } else {
                        setXpStep(XpRepairStep.PICKUP_SHULKER);
                    }
                }
            } else if (hasPlacedBlock || needsCountRecovery || droppedItem != null) {
                clearGroundWalk();
                mc.gameMode.stopDestroyBlock();
                stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                return;
            } else {
                mc.gameMode.stopDestroyBlock();
                finishOrFallbackXpRepair(mc, level, player, true);
                return;
            }
        }

        switch (xpStep) {
            case DECIDE, NONE -> {
                if (xpShulkerPos != null && isShulkerBlockAt(level, xpShulkerPos)) {
                    if (isElytraFullyRepaired(player) || countXpBottles(player) == 0) {
                        if (countEmptyInventorySlots(player) == 0 && countXpBottles(player) > 0) {
                            setXpStep(XpRepairStep.OPEN_SHULKER_RETURN);
                        } else if (countXpBottles(player) == 0) {
                            setXpStep(XpRepairStep.OPEN_SHULKER);
                        } else {
                            setXpStep(XpRepairStep.BREAK_SHULKER);
                        }
                        return;
                    }
                }
                if (xpShulkerPlaced && xpShulkerCountBeforePlace > 0
                        && countAllShulkers(player) < xpShulkerCountBeforePlace) {
                    setXpStep(XpRepairStep.PICKUP_SHULKER);
                    return;
                }
                if (isElytraFullyRepaired(player)) {
                    finishXpRepair(mc, level, player);
                    return;
                }
                if (countXpBottles(player) > 0) {
                    setXpStep(XpRepairStep.THROW_XP);
                    return;
                }
                if (findXpBottleShulkerSlot(player) >= 0) {
                    setXpStep(XpRepairStep.FIND_SHULKER_SPOT);
                    return;
                }
                finishOrFallbackXpRepair(mc, level, player, false);
            }
            case FIND_SHULKER_SPOT -> {
                BlockPos spot = findXpShulkerPlacementSpot(level, player);
                if (spot == null) {
                    finishOrFallbackXpRepair(mc, level, player, false);
                    return;
                }
                xpShulkerPos = spot;
                xpShulkerCountBeforePlace = countAllShulkers(player);
                xpShulkerPlaced = false;
                xpShulkerKeepPlaced = countEmptyInventorySlots(player) == 0;
                setXpStep(XpRepairStep.PLACE_SHULKER);
            }
            case PLACE_SHULKER -> {
                if (isShulkerBlockAt(level, xpShulkerPos)) {
                    xpShulkerPlaced = true;
                    setXpStep(XpRepairStep.OPEN_SHULKER);
                    return;
                }
                if (xpShulkerCountBeforePlace < 0) {
                    xpShulkerCountBeforePlace = countAllShulkers(player);
                }
                if (Vec3.atCenterOf(xpShulkerPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    walkTowardPoint(player, Vec3.atCenterOf(xpShulkerPos));
                    return;
                }
                if (clearFoliageIfNeeded(mc, level, player, xpShulkerPos)) {
                    return;
                }
                if (xpStepTicks == 1 || xpStepTicks == 3 || xpStepTicks % 8 == 0) {
                    int shulkerSlot = findXpBottleShulkerSlot(player);
                    if (shulkerSlot < 0) {
                        if (findDroppedShulkerNear(level, xpShulkerPos, player, 8.0) != null) {
                            setXpStep(XpRepairStep.PICKUP_SHULKER);
                        } else {
                            xpShulkerPos = null;
                            xpShulkerCountBeforePlace = -1;
                            setXpStep(XpRepairStep.DECIDE);
                        }
                        return;
                    }
                    int hb = ensureItemInHotbarSafe(mc, player, shulkerSlot);
                    if (hb < 0) {
                        xpShulkerPos = null;
                        xpShulkerCountBeforePlace = -1;
                        finishOrFallbackXpRepair(mc, level, player, false);
                        return;
                    }
                    player.getInventory().setSelectedSlot(hb);
                    if (ContainerContentReader.isShulkerStack(player.getMainHandItem())) {
                        placeBlockAt(mc, player, xpShulkerPos);
                    }
                }
                if (xpStepTicks > 50) {
                    if (isShulkerBlockAt(level, xpShulkerPos)) {
                        xpShulkerPlaced = true;
                        setXpStep(XpRepairStep.OPEN_SHULKER);
                    } else if (findDroppedShulkerNear(level, xpShulkerPos, player, 8.0) != null) {
                        setXpStep(XpRepairStep.PICKUP_SHULKER);
                    } else {
                        xpShulkerPos = null;
                        xpShulkerCountBeforePlace = -1;
                        finishOrFallbackXpRepair(mc, level, player, false);
                    }
                }
            }
            case OPEN_SHULKER -> {
                if (player.containerMenu instanceof ShulkerBoxMenu) {
                    setXpStep(XpRepairStep.TAKE_XP);
                    return;
                }
                if (!isShulkerBlockAt(level, xpShulkerPos)) {
                    if (xpShulkerPlaced && xpShulkerCountBeforePlace > 0
                            && countAllShulkers(player) < xpShulkerCountBeforePlace) {
                        setXpStep(XpRepairStep.PICKUP_SHULKER);
                    } else {
                        xpShulkerPos = null;
                        setXpStep(XpRepairStep.DECIDE);
                    }
                    return;
                }
                if (Vec3.atCenterOf(xpShulkerPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    walkTowardPoint(player, Vec3.atCenterOf(xpShulkerPos));
                    return;
                }
                if (xpStepTicks >= 10 && clearFoliageIfNeeded(mc, level, player, xpShulkerPos)) {
                    return;
                }
                if (xpStepTicks == 2 || xpStepTicks % 12 == 0) {
                    interactBlockAt(mc, player, xpShulkerPos);
                }
                if (xpStepTicks > 60) {
                    setXpStep(XpRepairStep.BREAK_SHULKER);
                }
            }
            case TAKE_XP -> {
                if (!(player.containerMenu instanceof ShulkerBoxMenu menu)) {
                    setXpStep(XpRepairStep.OPEN_SHULKER);
                    return;
                }
                if (xpStepTicks < 3 || xpStepTicks % 2 != 0) {
                    return;
                }
                int emptySlots = countEmptyInventorySlots(player);
                int currentBottles = countXpBottles(player);
                if (currentBottles >= XP_TARGET_PULL_COUNT) {
                    setXpStep(XpRepairStep.CLOSE_SHULKER);
                    return;
                }
                if (xpShulkerKeepPlaced) {
                    if (currentBottles > 0 && emptySlots == 0) {
                        setXpStep(XpRepairStep.CLOSE_SHULKER);
                        return;
                    }
                } else if (emptySlots <= 1) {
                    setXpStep(XpRepairStep.CLOSE_SHULKER);
                    return;
                }
                int xpMenuSlot = -1;
                int containerSlots = Math.min(27, menu.slots.size());
                for (int i = 0; i < containerSlots; i++) {
                    if (menu.slots.get(i).getItem().is(Items.EXPERIENCE_BOTTLE)) {
                        xpMenuSlot = i;
                        break;
                    }
                }
                if (xpMenuSlot >= 0) {
                    mc.gameMode.handleContainerInput(menu.containerId, xpMenuSlot, 0, ContainerInput.QUICK_MOVE, player);
                } else {
                    xpShulkerKeepPlaced = false;
                    setXpStep(XpRepairStep.CLOSE_SHULKER);
                }
            }
            case CLOSE_SHULKER -> {
                if (xpStepTicks == 1 && player.containerMenu != player.inventoryMenu) {
                    player.closeContainer();
                }
                if (xpStepTicks >= 5) {
                    if (countEmptyInventorySlots(player) == 0 && countXpBottles(player) > 0) {
                        setXpStep(XpRepairStep.THROW_XP);
                    } else {
                        setXpStep(XpRepairStep.BREAK_SHULKER);
                    }
                }
            }
            case OPEN_SHULKER_RETURN -> {
                if (player.containerMenu instanceof ShulkerBoxMenu) {
                    setXpStep(XpRepairStep.PUT_XP_BACK);
                    return;
                }
                if (!isShulkerBlockAt(level, xpShulkerPos)) {
                    if (xpShulkerPlaced && xpShulkerCountBeforePlace > 0
                            && countAllShulkers(player) < xpShulkerCountBeforePlace) {
                        setXpStep(XpRepairStep.PICKUP_SHULKER);
                    } else {
                        xpShulkerPos = null;
                        setXpStep(XpRepairStep.DECIDE);
                    }
                    return;
                }
                if (Vec3.atCenterOf(xpShulkerPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    walkTowardPoint(player, Vec3.atCenterOf(xpShulkerPos));
                    return;
                }
                if (xpStepTicks == 2 || xpStepTicks % 12 == 0) {
                    interactBlockAt(mc, player, xpShulkerPos);
                }
                if (xpStepTicks > 60) {
                    setXpStep(XpRepairStep.BREAK_SHULKER);
                }
            }
            case PUT_XP_BACK -> {
                if (!(player.containerMenu instanceof ShulkerBoxMenu menu)) {
                    setXpStep(XpRepairStep.OPEN_SHULKER_RETURN);
                    return;
                }
                if (xpStepTicks < 3) {
                    return;
                }
                int invBottleSlot = -1;
                for (int i = 27; i < menu.slots.size(); i++) {
                    if (menu.slots.get(i).getItem().is(Items.EXPERIENCE_BOTTLE)) {
                        invBottleSlot = i;
                        break;
                    }
                }
                if (invBottleSlot >= 0) {
                    mc.gameMode.handleContainerInput(menu.containerId, invBottleSlot, 0, ContainerInput.QUICK_MOVE, player);
                }
                setXpStep(XpRepairStep.CLOSE_SHULKER_RETURN);
            }
            case CLOSE_SHULKER_RETURN -> {
                if (xpStepTicks == 1 && player.containerMenu != player.inventoryMenu) {
                    player.closeContainer();
                }
                if (xpStepTicks >= 5) {
                    setXpStep(XpRepairStep.BREAK_SHULKER);
                }
            }
            case BREAK_SHULKER -> {
                if (!isShulkerBlockAt(level, xpShulkerPos)) {
                    mc.gameMode.stopDestroyBlock();
                    xpBreakingStarted = false;
                    setXpStep(XpRepairStep.PICKUP_SHULKER);
                    return;
                }
                if (countEmptyInventorySlots(player) == 0) {
                    mc.gameMode.stopDestroyBlock();
                    xpBreakingStarted = false;
                    if (countXpBottles(player) > 0) {
                        setXpStep(XpRepairStep.OPEN_SHULKER_RETURN);
                    } else {
                        stopWithAlert(Lang.s("autopilot.elytra.shulker_inv_full"));
                    }
                    return;
                }
                if (Vec3.atCenterOf(xpShulkerPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    if (xpBreakingStarted) {
                        mc.gameMode.stopDestroyBlock();
                        xpBreakingStarted = false;
                    }
                    walkTowardPoint(player, Vec3.atCenterOf(xpShulkerPos));
                    return;
                }
                if (xpBreakSlotWaitTicks > 0) {
                    xpBreakSlotWaitTicks--;
                    return;
                }
                int pickSlot = findAnyPickaxeSlot(player);
                if (pickSlot >= 0) {
                    int hb = ensureItemInHotbarSafe(mc, player, pickSlot);
                    if (hb >= 0 && player.getInventory().getSelectedSlot() != hb) {
                        player.getInventory().setSelectedSlot(hb);
                        xpBreakSlotWaitTicks = 1;
                        return;
                    }
                }
                lookAtBlock(player, xpShulkerPos);
                Direction face = bestBlockFace(player, xpShulkerPos);
                if (!xpBreakingStarted || !mc.gameMode.isDestroying()) {
                    mc.gameMode.startDestroyBlock(xpShulkerPos, face);
                    xpBreakingStarted = true;
                } else {
                    mc.gameMode.continueDestroyBlock(xpShulkerPos, face);
                }
                player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
                if (xpStepTicks > 180) {
                    mc.gameMode.stopDestroyBlock();
                    xpBreakingStarted = false;
                    if (isShulkerBlockAt(level, xpShulkerPos)) {
                        stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    } else {
                        setXpStep(XpRepairStep.PICKUP_SHULKER);
                    }
                }
            }
            case PICKUP_SHULKER -> {
                if (xpShulkerPos != null && isShulkerBlockAt(level, xpShulkerPos)) {
                    clearGroundWalk();
                    setXpStep(XpRepairStep.BREAK_SHULKER);
                    return;
                }
                boolean countRestored = xpShulkerCountBeforePlace <= 0
                        || countAllShulkers(player) >= xpShulkerCountBeforePlace;
                ItemEntity dropped = findDroppedShulkerNear(level, xpShulkerPos, player, 10.0);
                if (countRestored && dropped == null) {
                    clearGroundWalk();
                    xpShulkerPos = null;
                    xpShulkerPlaced = false;
                    xpShulkerKeepPlaced = false;
                    xpShulkerCountBeforePlace = -1;
                    setXpStep(XpRepairStep.DECIDE);
                    return;
                }
                if (dropped != null) {
                    if (countEmptyInventorySlots(player) == 0) {
                        walkTowardPoint(player, dropped.position());
                        if (xpStepTicks > 30) {
                            clearGroundWalk();
                            stopWithAlert(Lang.s("autopilot.elytra.shulker_inv_full"));
                        }
                        return;
                    }
                    walkTowardPoint(player, dropped.position());
                } else if (xpShulkerPos != null) {
                    walkTowardPoint(player, Vec3.atCenterOf(xpShulkerPos));
                }
                if (xpStepTicks > 160) {
                    clearGroundWalk();
                    if (xpShulkerCountBeforePlace <= 0 || countAllShulkers(player) >= xpShulkerCountBeforePlace) {
                        xpShulkerPos = null;
                        xpShulkerPlaced = false;
                        xpShulkerKeepPlaced = false;
                        xpShulkerCountBeforePlace = -1;
                        setXpStep(XpRepairStep.DECIDE);
                    } else {
                        stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    }
                }
            }
            case THROW_XP -> {
                if (isElytraFullyRepaired(player)) {
                    setXpStep(XpRepairStep.DECIDE);
                    return;
                }
                if (countXpBottles(player) == 0) {
                    setXpStep(XpRepairStep.WAIT_ORBS);
                    return;
                }
                stepPitchUnclamped(player, 89.0f, 25.0f);

                InteractionHand hand;
                if (player.getOffhandItem().is(Items.EXPERIENCE_BOTTLE)) {
                    hand = InteractionHand.OFF_HAND;
                } else {
                    hand = InteractionHand.MAIN_HAND;
                    int slot = findXpBottleSlot(player);
                    if (slot < 0) {
                        setXpStep(XpRepairStep.DECIDE);
                        return;
                    }
                    int hb = ensureItemInHotbarSafe(mc, player, slot);
                    if (hb < 0) {
                        setXpStep(XpRepairStep.DECIDE);
                        return;
                    }
                    if (player.getInventory().getSelectedSlot() != hb) {
                        player.getInventory().setSelectedSlot(hb);
                        xpThrowCooldown = Math.max(xpThrowCooldown, 2);
                        return;
                    }
                }

                if (player.getXRot() < 84.0f || xpThrowCooldown > 0) {
                    return;
                }
                ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
                int dmg = (!chest.isEmpty() && chest.is(Items.ELYTRA)) ? chest.getDamageValue() : 0;
                if (dmg <= 16 && hasNearbyXpOrbs(level, player) && xpStepTicks < 10) {
                    return;
                }
                ItemStack throwStack = hand == InteractionHand.OFF_HAND ? player.getOffhandItem() : player.getMainHandItem();
                if (!throwStack.is(Items.EXPERIENCE_BOTTLE)) {
                    return;
                }
                mc.gameMode.useItem(player, hand);
                player.swing(hand, SwingAnimation.DEFAULT, false);
                xpThrowCooldown = dmg <= 16 ? 7 : 3;
                xpStepTicks = 0;
            }
            case WAIT_ORBS -> {
                boolean orbs = hasNearbyXpOrbs(level, player);
                if ((!orbs && xpStepTicks >= 12) || xpStepTicks >= 24) {
                    setXpStep(XpRepairStep.DECIDE);
                }
            }
        }
    }

    private void finishXpRepair(Minecraft mc, ClientLevel level, LocalPlayer player) {
        if (ensureNoUncollectedXpShulker(level, player)) {
            return;
        }
        if (player.containerMenu != player.inventoryMenu) {
            player.closeContainer();
        }
        int restoreSlot = xpSavedHotbarSlot;
        resetXpRepairState();
        if (restoreSlot >= 0 && restoreSlot < 9 && !com.chunkvault.bot.CombatGuard.isAnyKillAuraEngaged()) {
            player.getInventory().setSelectedSlot(restoreSlot);
        }
        player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.elytra.repair.xp_done")));
        enterSafeTakeoff(mc, level, player);
    }

    private void finishOrFallbackXpRepair(Minecraft mc, ClientLevel level, LocalPlayer player, boolean timedOut) {
        if (!timedOut && ensureNoUncollectedXpShulker(level, player)) {
            return;
        }
        if (player.containerMenu != player.inventoryMenu) {
            player.closeContainer();
        }
        int restoreSlot = xpSavedHotbarSlot;
        resetXpRepairState();
        if (restoreSlot >= 0 && restoreSlot < 9 && !com.chunkvault.bot.CombatGuard.isAnyKillAuraEngaged()) {
            player.getInventory().setSelectedSlot(restoreSlot);
        }
        if (isElytraFullyRepaired(player)) {
            player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.elytra.repair.xp_done")));
            enterSafeTakeoff(mc, level, player);
            return;
        }
        if (!timedOut && canStartBaritoneRepair(level, player, ChunkVaultSettings.get())) {
            beginRepairMining(mc, level, player);
            return;
        }
        if (hasUsableElytra(player, elytraRepairThreshold())) {
            int pct = Math.max(0, elytraDurabilityPercent(player));
            player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("autopilot.elytra.repair.xp_partial", pct)));
            enterSafeTakeoff(mc, level, player);
            return;
        }
        stopWithAlert(Lang.s(timedOut ? "autopilot.elytra.repair.timeout" : "autopilot.elytra.repair.xp_exhausted"));
    }

    private boolean ensureNoUncollectedXpShulker(ClientLevel level, LocalPlayer player) {
        if (xpShulkerPos != null && isShulkerBlockAt(level, xpShulkerPos)) {
            if (countEmptyInventorySlots(player) == 0 && countXpBottles(player) > 0) {
                setXpStep(XpRepairStep.OPEN_SHULKER_RETURN);
            } else {
                setXpStep(XpRepairStep.BREAK_SHULKER);
            }
            return true;
        }
        if ((xpShulkerPlaced && xpShulkerCountBeforePlace > 0
                && countAllShulkers(player) < xpShulkerCountBeforePlace)
                || findDroppedShulkerNear(level, xpShulkerPos != null ? xpShulkerPos : player.blockPosition(), player, 6.0) != null) {
            setXpStep(XpRepairStep.PICKUP_SHULKER);
            return true;
        }
        return false;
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
        if (canTakeoffFromSpot(level, player)) {
            BaritoneBridge.stop();
            if (repairAlertAfterSurface) {
                stopWithAlert(repairAlertReason.isEmpty() ? Lang.s("autopilot.elytra.repair.timeout") : repairAlertReason);
                return;
            }
            enterSafeTakeoff(mc, level, player);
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

    private void resetTakeoffPlan() {
        takeoffMode = TakeoffMode.NONE;
        takeoffYaw = 0.0f;
        takeoffPitch = -22.0f;
        takeoffSafeY = 0.0;
        verticalLevelOutTicks = 0;
        verticalTakeoffNotified = false;
    }

    private void enterSafeTakeoff(Minecraft mc, ClientLevel level, LocalPlayer player) {
        clearGroundWalk();
        if (mc.gameMode != null) {
            mc.gameMode.stopDestroyBlock();
        }
        if (countSafeRockets(player) < 1) {
            stopWithAlert(Lang.s("autopilot.elytra.alert.no_rockets"));
            return;
        }
        if (!hasUsableElytra(player, elytraRepairThreshold())) {
            stopWithAlert(Lang.s("autopilot.elytra.alert.durability"));
            return;
        }
        if (!isSafeFlightRocket(player.getOffhandItem())) {
            int hb = findSafeRocketHotbarSlot(player);
            if (hb < 0) {
                hb = pullSafeRocketToHotbar(mc, player);
            }
            if (hb >= 0) {
                player.getInventory().setSelectedSlot(hb);
            }
        }
        if (!planTakeoff(level, player)) {
            if (BaritoneBridge.isAvailable()) {
                enterRepairSurface(mc, level, player);
            } else {
                stopWithAlert(Lang.s("autopilot.elytra.takeoff_blocked"));
            }
            return;
        }
        state = State.REPAIR_TAKEOFF;
        takeoffActive = true;
        takeoffTicks = 0;
        jumpCooldown = 0;
        jumpRequested = false;
        verticalTakeoffNotified = false;
        if (takeoffMode == TakeoffMode.VERTICAL_CLIMB) {
            verticalTakeoffNotified = true;
            player.sendSystemMessage(Component.literal("§b[ChunkVault] " + Lang.s("autopilot.elytra.takeoff_vertical")));
        } else {
            player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("autopilot.elytra.repair.takeoff")));
        }
    }

    private boolean planTakeoff(ClientLevel level, LocalPlayer player) {
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        float preferredYaw = player.getYRot();
        BlockPos goal = currentTarget != null ? currentTarget : landSeekTarget;
        if (goal != null) {
            double gx = goal.getX() + 0.5 - px;
            double gz = goal.getZ() + 0.5 - pz;
            if (gx * gx + gz * gz > 16.0) {
                preferredYaw = (float) Math.toDegrees(Math.atan2(-gx, gz));
            }
        }
        boolean nether = Level.NETHER.equals(level.dimension());
        double canopyTop = findNearbyMaxObstacleY(level, px, py, pz, 18);
        takeoffSafeY = nether
                ? Math.min(py + 12.0, NETHER_MAX_Y - 10.0)
                : Math.max(py + 22.0, canopyTop + 8.0);

        float bestSloped = findBestSlopedTakeoffYaw(level, player, preferredYaw);
        if (!Float.isNaN(bestSloped)) {
            takeoffMode = TakeoffMode.CAUTIOUS_SLOPED;
            takeoffYaw = bestSloped;
            takeoffPitch = (nether && py < 126.5)
                    ? (isCeilingClear(level, px, py, pz, 8) ? -22.0f : -14.0f)
                    : -52.0f;
            return true;
        }
        if (nether && py < 126.5 && planNetherCavernTakeoff(level, player, preferredYaw)) {
            return true;
        }
        if (canTakeoffVertically(level, player)) {
            takeoffMode = TakeoffMode.VERTICAL_CLIMB;
            takeoffYaw = preferredYaw;
            takeoffPitch = -88.0f;
            return true;
        }
        takeoffMode = TakeoffMode.NONE;
        takeoffYaw = preferredYaw;
        takeoffPitch = -22.0f;
        return false;
    }

    private boolean planNetherCavernTakeoff(ClientLevel level, LocalPlayer player, float preferredYaw) {
        NetherElytraController.BlockHazardProbe probe = buildNetherProbe(level, false, 0L);
        Vec3 launchPos = player.position().add(0.0, 1.15, 0.0);
        float bestYaw = Float.NaN;
        float bestPitch = -16.0f;
        double bestScore = -Double.MAX_VALUE;
        float[] pitches = {-24.0f, -16.0f, -8.0f};
        for (int i = 0; i < 16; i++) {
            float yaw = Mth.wrapDegrees(i * 22.5f);
            for (float pitch : pitches) {
                NetherElytraController.SimResult sim = NetherElytraController.simulateTrajectory(
                        probe, launchPos, Vec3.ZERO, yaw, pitch, yaw, pitch, 14.0f, 8.0f, 20, 16, 0.55);
                if (sim.safeTicks() < 4) {
                    continue;
                }
                double pitchBonus = pitch == -24.0f ? 8.0 : (pitch == -16.0f ? 4.0 : 0.0);
                double score = sim.safeTicks() * 14.0
                        + (sim.crashed() ? 0.0 : 80.0)
                        + pitchBonus
                        - Math.abs(Mth.wrapDegrees(yaw - preferredYaw)) * 0.25;
                if (score > bestScore) {
                    bestScore = score;
                    bestYaw = yaw;
                    bestPitch = pitch;
                }
            }
        }
        if (Float.isNaN(bestYaw)) {
            return false;
        }
        takeoffMode = TakeoffMode.CAUTIOUS_SLOPED;
        takeoffYaw = bestYaw;
        takeoffPitch = bestPitch;
        return true;
    }

    private static boolean isImmediateEyePathClear(ClientLevel level, LocalPlayer player,
                                                   float yawDeg, float pitchDeg, double maxDist) {
        Vec3 eye = player.getEyePosition();
        Vec3 dir = NetherElytraController.dirFromYawPitch(yawDeg, pitchDeg);
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (double d = 1.5; d <= maxDist + 1e-4; d += 0.75) {
            int bx = Mth.floor(eye.x + dir.x * d);
            int by = Mth.floor(eye.y + dir.y * d);
            int bz = Mth.floor(eye.z + dir.z * d);
            if (!level.hasChunk(bx >> 4, bz >> 4)) {
                continue;
            }
            for (int dy = -1; dy <= 1; dy++) {
                mpos.set(bx, by + dy, bz);
                if (isTakeoffObstacle(level, mpos)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isTakeoffObstacle(ClientLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.isAir()) {
            return false;
        }
        if (!st.getCollisionShape(level, pos).isEmpty()
                || st.is(BlockTags.LEAVES)
                || st.is(BlockTags.LOGS)
                || !st.getFluidState().isEmpty()) {
            return true;
        }
        Block b = st.getBlock();
        return b == Blocks.LAVA
                || b == Blocks.FIRE
                || b == Blocks.SOUL_FIRE
                || b == Blocks.MAGMA_BLOCK
                || b == Blocks.NETHER_PORTAL
                || b == Blocks.END_PORTAL
                || b == Blocks.COBWEB
                || b == Blocks.SWEET_BERRY_BUSH
                || b == Blocks.CACTUS
                || b == Blocks.POWDER_SNOW;
    }

    private static double findNearbyMaxObstacleY(ClientLevel level, double px, double py, double pz, int radius) {
        if (Level.NETHER.equals(level.dimension())) {
            return Math.min(py + 14.0, NETHER_MAX_Y - 10.0);
        }
        int cx = Mth.floor(px);
        int cz = Mth.floor(pz);
        double maxY = py;
        for (int dx = -radius; dx <= radius; dx += 2) {
            for (int dz = -radius; dz <= radius; dz += 2) {
                int x = cx + dx;
                int z = cz + dz;
                if (!level.hasChunk(x >> 4, z >> 4)) {
                    continue;
                }
                int h = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                if (h > maxY) {
                    maxY = h;
                }
            }
        }
        return maxY;
    }

    private static boolean isSlopedTakeoffCorridorClear(ClientLevel level, double px, double py, double pz,
                                                        float yawDeg, double maxDist) {
        int bx0 = Mth.floor(px);
        int by0 = Mth.floor(py);
        int bz0 = Mth.floor(pz);
        int maxWorldY = level.getMaxY();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();

        boolean nether = Level.NETHER.equals(level.dimension());
        boolean belowRoofNether = nether && py < 126.5;
        int startTop = belowRoofNether ? 4 : 7;

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = 1; dy <= startTop; dy++) {
                    int y = by0 + dy;
                    if (y > maxWorldY) {
                        continue;
                    }
                    mpos.set(bx0 + dx, y, bz0 + dz);
                    if (isTakeoffObstacle(level, mpos)) {
                        return false;
                    }
                }
            }
        }

        double rad = Math.toRadians(yawDeg);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);
        double sideX = -dirZ;
        double sideZ = dirX;

        for (double d = 1.5; d <= maxDist; d += 1.5) {
            int yMin;
            int yMax;
            if (belowRoofNether) {
                yMin = (int) Math.floor(py + Math.min(1.5, d * 0.15));
                yMax = (int) Math.ceil(Math.min(py + Math.max(4.0, d * 0.40 + 2.0), NETHER_MAX_Y - 1));
            } else {
                yMin = (int) Math.floor(py + Math.max(1.0, d * 0.45 - 1.0));
                yMax = (int) Math.ceil(py + d * 1.15 + 4.0);
                if (nether) {
                    yMax = Math.min(yMax, (int) NETHER_MAX_Y - 1);
                }
            }
            yMax = Math.min(yMax, maxWorldY);
            for (double w = -2.0; w <= 2.0; w += 1.0) {
                int x = Mth.floor(px + dirX * d + sideX * w);
                int z = Mth.floor(pz + dirZ * d + sideZ * w);
                if (!level.hasChunk(x >> 4, z >> 4)) {
                    return false;
                }
                for (int y = yMin; y <= yMax; y++) {
                    mpos.set(x, y, z);
                    if (isTakeoffObstacle(level, mpos)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static float findBestSlopedTakeoffYaw(ClientLevel level, LocalPlayer player, float preferredYaw) {
        if (player.isInWater() || player.isInLava()) {
            return Float.NaN;
        }
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        boolean nether = Level.NETHER.equals(level.dimension());
        double maxDist = nether ? 18.0 : 26.0;

        float bestYaw = Float.NaN;
        double bestScore = -Double.MAX_VALUE;
        for (int i = 0; i < 16; i++) {
            float yaw = Mth.wrapDegrees(i * 22.5f);
            if (!isSlopedTakeoffCorridorClear(level, px, py, pz, yaw, maxDist)) {
                continue;
            }
            double score = -Math.abs(Mth.wrapDegrees(yaw - preferredYaw)) * 0.25;
            if (!nether && isSlopedTakeoffCorridorClear(level, px, py, pz, yaw, 36.0)) {
                score += 100.0;
            }
            if (score > bestScore) {
                bestScore = score;
                bestYaw = yaw;
            }
        }
        return bestYaw;
    }

    private static boolean isVerticalShaftClear(ClientLevel level, double px, double py, double pz,
                                                int height, int radius) {
        int bx = Mth.floor(px);
        int by = Mth.floor(py);
        int bz = Mth.floor(pz);
        int maxWorldY = level.getMaxY();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = 2; dy <= height; dy++) {
                    int y = by + dy;
                    if (y > maxWorldY) {
                        break;
                    }
                    mpos.set(bx + dx, y, bz + dz);
                    if (isTakeoffObstacle(level, mpos)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isStrictPlayerColumnClear(ClientLevel level, double px, double py, double pz, int height) {
        int by = Mth.floor(py);
        int maxWorldY = level.getMaxY();
        double[] offX = {0.0, -0.45, 0.45, -0.45, 0.45};
        double[] offZ = {0.0, -0.45, -0.45, 0.45, 0.45};
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int k = 0; k < offX.length; k++) {
            int x = Mth.floor(px + offX[k]);
            int z = Mth.floor(pz + offZ[k]);
            for (int dy = 2; dy <= height; dy++) {
                int y = by + dy;
                if (y > maxWorldY) {
                    break;
                }
                mpos.set(x, y, z);
                if (isTakeoffObstacle(level, mpos)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean canTakeoffVertically(ClientLevel level, LocalPlayer player) {
        if (player.isInWater() || player.isInLava()) {
            return false;
        }
        BlockPos pos = player.blockPosition();
        if (!level.getBlockState(pos).getFluidState().isEmpty()
                || !level.getBlockState(pos.below()).getFluidState().isEmpty()) {
            return false;
        }
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        if (Level.NETHER.equals(level.dimension())) {
            // Never launch vertically toward the Nether bedrock ceiling from inside caverns!
            return false;
        }
        if (!level.canSeeSky(pos.above())) {
            return false;
        }
        return isVerticalShaftClear(level, px, py, pz, 28, 1)
                || isStrictPlayerColumnClear(level, px, py, pz, 28);
    }

    private static boolean canTakeoffFromSpot(ClientLevel level, LocalPlayer player) {
        if (player.isInWater() || player.isInLava()) {
            return false;
        }
        return !Float.isNaN(findBestSlopedTakeoffYaw(level, player, player.getYRot()))
                || canTakeoffVertically(level, player);
    }

    private static boolean isSurroundingClearHorizontal(ClientLevel level, double px, double py, double pz,
                                                        double radius) {
        int baseY = Mth.floor(py);
        int maxWorldY = level.getMaxY();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int dir = 0; dir < 8; dir++) {
            double rad = dir * (Math.PI / 4.0);
            double dx = -Math.sin(rad);
            double dz = Math.cos(rad);
            for (double d = 2.0; d <= radius; d += 2.0) {
                int x = Mth.floor(px + dx * d);
                int z = Mth.floor(pz + dz * d);
                if (!level.hasChunk(x >> 4, z >> 4)) {
                    continue;
                }
                for (int dy = -2; dy <= 4; dy++) {
                    int y = baseY + dy;
                    if (y < level.getMinY() || y > maxWorldY) {
                        continue;
                    }
                    mpos.set(x, y, z);
                    if (isTakeoffObstacle(level, mpos)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isForwardClimbConeBlocked(ClientLevel level, double px, double py, double pz,
                                                     float yawDeg) {
        double rad = Math.toRadians(yawDeg);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);
        double sideX = -dirZ;
        double sideZ = dirX;
        int maxWorldY = level.getMaxY();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (double d = 2.0; d <= 18.0; d += 2.0) {
            int centerY = Mth.floor(py + d * 0.45);
            for (double w = -2.0; w <= 2.0; w += 1.0) {
                int x = Mth.floor(px + dirX * d + sideX * w);
                int z = Mth.floor(pz + dirZ * d + sideZ * w);
                if (!level.hasChunk(x >> 4, z >> 4)) {
                    return false;
                }
                for (int dy = -1; dy <= 5; dy++) {
                    int y = centerY + dy;
                    if (y < level.getMinY() || y > maxWorldY) {
                        continue;
                    }
                    mpos.set(x, y, z);
                    if (isTakeoffObstacle(level, mpos)) {
                        return true;
                    }
                }
            }
        }
        return false;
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
            recentRocketFiredTicks = 5;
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
            if (isFlying()) {
                if (flightSavedHotbarSlot < 0) {
                    flightSavedHotbarSlot = prev;
                }
            } else {
                pendingRestoreSlot = prev;
            }
        }
        mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
        rocketCooldown = cooldownTicks;
        recentRocketFiredTicks = 5;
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

    private static void stepPitchUnclamped(LocalPlayer player, float targetPitch, float maxStep) {
        float cur = player.getXRot();
        float diff = targetPitch - cur;
        float next = cur + Mth.clamp(diff, -maxStep, maxStep);
        player.setXRot(Mth.clamp(next, -89.0f, 89.0f));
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
        fastLandingPhase = FastLandingPhase.APPROACH;
        state = State.RESTOCK_WORK;
        restockStep = RestockStep.FIND_SPOT;
        restockStepTicks = 0;
        restockTotalTicks = 0;
        restockBreakingStarted = false;
        restockEchestPos = null;
        restockShulkerPos = null;
        restockTookFromEchest = false;
        restockShulkerCountBeforePlace = -1;
        restockShulkerPlaced = false;
        restockEchestCountBeforePlace = -1;
        restockEchestPlaced = false;
        restockBreakSlotWaitTicks = 0;
        restockCraftAttempted = false;
        autoLogDisconnectAfterSave = false;
        fireworkCrafter.reset();
        clearGroundWalk();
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
            if (RecordingState.get().isActive()) {
                ChunkVaultClient.stopRecording();
            }
            Thread t = new Thread(() -> {
                try {
                    RecordingState.get().awaitFinished();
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
            boolean disconnect = autoLogDisconnectAfterSave;
            stopInternal(State.IDLE, "", false);
            if (disconnect) {
                try {
                    mc.disconnectWithProgressScreen(true);
                    mc.setScreenAndShow(new TitleScreen());
                } catch (Throwable ignored) {
                }
            } else if (player != null) {
                player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                        + Lang.s("autopilot.elytra.norockets.stopped_rec")));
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
            boolean shulkerBlock = restockShulkerPos != null && isShulkerBlockAt(level, restockShulkerPos);
            boolean shulkerMissing = restockShulkerPlaced && restockShulkerCountBeforePlace > 0
                    && countAllShulkers(player) < restockShulkerCountBeforePlace;
            ItemEntity shulkerDrop = findDroppedShulkerNear(level, restockShulkerPos, player, 10.0);
            boolean echestBlock = restockEchestPos != null && level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST);
            boolean echestMissing = restockEchestPlaced && restockEchestCountBeforePlace > 0
                    && countEnderChests(player) < restockEchestCountBeforePlace;
            ItemEntity echestDrop = findDroppedEnderChestNear(level, restockEchestPos, player, 10.0);
            boolean hasAnyUncollected = shulkerBlock || shulkerMissing || shulkerDrop != null
                    || echestBlock || echestMissing || echestDrop != null;

            if (hasAnyUncollected && restockTotalTicks <= 1650) {
                if (restockStep != RestockStep.BREAK_SHULKER
                        && restockStep != RestockStep.PICKUP_SHULKER
                        && restockStep != RestockStep.OPEN_ECHEST_RETURN
                        && restockStep != RestockStep.PUT_SHULKER_IN_ECHEST
                        && restockStep != RestockStep.CLOSE_ECHEST_RETURN
                        && restockStep != RestockStep.BREAK_ECHEST
                        && restockStep != RestockStep.PICKUP_ECHEST) {
                    if (player.containerMenu != player.inventoryMenu) {
                        player.closeContainer();
                    }
                    mc.gameMode.stopDestroyBlock();
                    if (shulkerBlock) {
                        setRestockStep(RestockStep.BREAK_SHULKER);
                    } else if (shulkerMissing || shulkerDrop != null) {
                        setRestockStep(RestockStep.PICKUP_SHULKER);
                    } else if (echestBlock) {
                        setRestockStep(RestockStep.BREAK_ECHEST);
                    } else {
                        setRestockStep(RestockStep.PICKUP_ECHEST);
                    }
                }
            } else if (hasAnyUncollected) {
                clearGroundWalk();
                mc.gameMode.stopDestroyBlock();
                stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                return;
            } else {
                if (player.containerMenu != player.inventoryMenu) {
                    player.closeContainer();
                }
                mc.gameMode.stopDestroyBlock();
                finishRestockOrAutoLog(player);
                return;
            }
        }

        switch (restockStep) {
            case FIND_SPOT -> {
                boolean hasInvShulker = findFireworkShulkerSlot(player) >= 0;
                boolean canEchest = restockUseEchest && !enderChestExhausted
                        && hasEnderChest(player) && hasSilkTouchPickaxe(player, 15);
                if (hasInvShulker || canEchest) {
                    BlockPos[] spots = findAdjacentPlacementSpots(level, player);
                    if (spots[0] != null) {
                        if (hasInvShulker) {
                            restockUseEchest = false;
                            restockShulkerPos = spots[0];
                            restockShulkerCountBeforePlace = countAllShulkers(player);
                            restockShulkerPlaced = false;
                            setRestockStep(RestockStep.PLACE_SHULKER);
                            return;
                        }
                        if (spots[1] != null) {
                            restockEchestPos = spots[0];
                            restockShulkerPos = spots[1];
                            restockEchestCountBeforePlace = countEnderChests(player);
                            restockEchestPlaced = false;
                            setRestockStep(RestockStep.PLACE_ECHEST);
                            return;
                        }
                    }
                }
                if (!restockCraftAttempted && FireworkCrafter.canCraft(player)) {
                    restockCraftAttempted = true;
                    player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                            + Lang.s("autopilot.elytra.restock.crafting")));
                    fireworkCrafter.start(RESTOCK_TARGET_ROCKETS);
                    setRestockStep(RestockStep.CRAFT_FIREWORKS);
                } else {
                    finishRestockOrAutoLog(player);
                }
            }
            case PLACE_ECHEST -> {
                if (level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                    restockEchestPlaced = true;
                    setRestockStep(RestockStep.OPEN_ECHEST);
                    return;
                }
                if (restockEchestCountBeforePlace < 0) {
                    restockEchestCountBeforePlace = countEnderChests(player);
                }
                if (Vec3.atCenterOf(restockEchestPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    walkTowardPoint(player, Vec3.atCenterOf(restockEchestPos));
                    return;
                }
                if (clearFoliageIfNeeded(mc, level, player, restockEchestPos)) {
                    return;
                }
                if (restockStepTicks == 1 || restockStepTicks == 3 || restockStepTicks % 8 == 0) {
                    int slot = ensureItemInHotbarSafe(mc, player, findEnderChestSlot(player));
                    if (slot < 0) {
                        if (findDroppedEnderChestNear(level, restockEchestPos, player, 8.0) != null) {
                            setRestockStep(RestockStep.PICKUP_ECHEST);
                        } else {
                            finishRestockOrAutoLog(player);
                        }
                        return;
                    }
                    player.getInventory().setSelectedSlot(slot);
                    if (player.getMainHandItem().is(Items.ENDER_CHEST)) {
                        placeBlockAt(mc, player, restockEchestPos);
                    }
                }
                if (restockStepTicks > 50) {
                    if (level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                        restockEchestPlaced = true;
                        setRestockStep(RestockStep.OPEN_ECHEST);
                    } else if (findDroppedEnderChestNear(level, restockEchestPos, player, 8.0) != null) {
                        setRestockStep(RestockStep.PICKUP_ECHEST);
                    } else {
                        finishRestockOrAutoLog(player);
                    }
                }
            }
            case OPEN_ECHEST -> {
                if (player.containerMenu instanceof ChestMenu) {
                    setRestockStep(RestockStep.TAKE_SHULKER_FROM_ECHEST);
                    return;
                }
                if (!level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                    if (restockEchestPlaced && restockEchestCountBeforePlace > 0
                            && countEnderChests(player) < restockEchestCountBeforePlace) {
                        setRestockStep(RestockStep.PICKUP_ECHEST);
                    } else {
                        finishRestockOrAutoLog(player);
                    }
                    return;
                }
                if (Vec3.atCenterOf(restockEchestPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    walkTowardPoint(player, Vec3.atCenterOf(restockEchestPos));
                    return;
                }
                if (restockStepTicks >= 10 && clearFoliageIfNeeded(mc, level, player, restockEchestPos)) {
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
                    restockShulkerCountBeforePlace = countAllShulkers(player);
                    restockShulkerPlaced = false;
                    setRestockStep(RestockStep.PLACE_SHULKER);
                }
            }
            case PLACE_SHULKER -> {
                if (isShulkerBlockAt(level, restockShulkerPos)) {
                    restockShulkerPlaced = true;
                    setRestockStep(RestockStep.OPEN_SHULKER);
                    return;
                }
                if (restockShulkerCountBeforePlace < 0) {
                    restockShulkerCountBeforePlace = countAllShulkers(player);
                }
                if (Vec3.atCenterOf(restockShulkerPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    walkTowardPoint(player, Vec3.atCenterOf(restockShulkerPos));
                    return;
                }
                if (clearFoliageIfNeeded(mc, level, player, restockShulkerPos)) {
                    return;
                }
                if (restockStepTicks == 1 || restockStepTicks == 3 || restockStepTicks % 8 == 0) {
                    int shulkerInvSlot = findFireworkShulkerSlot(player);
                    if (shulkerInvSlot < 0) {
                        if (findDroppedShulkerNear(level, restockShulkerPos, player, 8.0) != null) {
                            setRestockStep(RestockStep.PICKUP_SHULKER);
                        } else if (restockTookFromEchest && restockEchestPos != null) {
                            setRestockStep(RestockStep.BREAK_ECHEST);
                        } else {
                            finishRestockOrAutoLog(player);
                        }
                        return;
                    }
                    int hb = ensureItemInHotbarSafe(mc, player, shulkerInvSlot);
                    if (hb < 0) {
                        finishRestockOrAutoLog(player);
                        return;
                    }
                    restockShulkerSlotBeforeBreak = hb;
                    player.getInventory().setSelectedSlot(hb);
                    if (ContainerContentReader.isShulkerStack(player.getMainHandItem())) {
                        placeBlockAt(mc, player, restockShulkerPos);
                    }
                }
                if (restockStepTicks > 50) {
                    if (isShulkerBlockAt(level, restockShulkerPos)) {
                        restockShulkerPlaced = true;
                        setRestockStep(RestockStep.OPEN_SHULKER);
                    } else if (findDroppedShulkerNear(level, restockShulkerPos, player, 8.0) != null) {
                        setRestockStep(RestockStep.PICKUP_SHULKER);
                    } else if (restockTookFromEchest && restockEchestPos != null) {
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
                if (!isShulkerBlockAt(level, restockShulkerPos)) {
                    if (restockShulkerPlaced && restockShulkerCountBeforePlace > 0
                            && countAllShulkers(player) < restockShulkerCountBeforePlace) {
                        setRestockStep(RestockStep.PICKUP_SHULKER);
                    } else if (restockTookFromEchest && restockEchestPos != null) {
                        setRestockStep(RestockStep.BREAK_ECHEST);
                    } else {
                        finishRestockOrAutoLog(player);
                    }
                    return;
                }
                if (Vec3.atCenterOf(restockShulkerPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    walkTowardPoint(player, Vec3.atCenterOf(restockShulkerPos));
                    return;
                }
                if (restockStepTicks >= 10 && clearFoliageIfNeeded(mc, level, player, restockShulkerPos)) {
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
                int reserveSlots = (restockEchestPos != null && level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) ? 2 : 1;
                if (countSafeRockets(player) >= RESTOCK_TARGET_ROCKETS
                        || (countEmptyInventorySlots(player) <= reserveSlots && !hasPartialSafeRocketStack(player))) {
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
                    restockBreakingStarted = false;
                    setRestockStep(RestockStep.PICKUP_SHULKER);
                    return;
                }
                if (countEmptyInventorySlots(player) == 0) {
                    mc.gameMode.stopDestroyBlock();
                    restockBreakingStarted = false;
                    stopWithAlert(Lang.s("autopilot.elytra.shulker_inv_full"));
                    return;
                }
                if (Vec3.atCenterOf(restockShulkerPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    if (restockBreakingStarted) {
                        mc.gameMode.stopDestroyBlock();
                        restockBreakingStarted = false;
                    }
                    walkTowardPoint(player, Vec3.atCenterOf(restockShulkerPos));
                    return;
                }
                if (restockBreakSlotWaitTicks > 0) {
                    restockBreakSlotWaitTicks--;
                    return;
                }
                int pickSlot = findAnyPickaxeSlot(player);
                if (pickSlot >= 0) {
                    int hb = ensureItemInHotbarSafe(mc, player, pickSlot);
                    if (hb >= 0 && player.getInventory().getSelectedSlot() != hb) {
                        player.getInventory().setSelectedSlot(hb);
                        restockBreakSlotWaitTicks = 1;
                        return;
                    }
                }
                lookAtBlock(player, restockShulkerPos);
                Direction face = bestBlockFace(player, restockShulkerPos);
                if (!restockBreakingStarted || !mc.gameMode.isDestroying()) {
                    mc.gameMode.startDestroyBlock(restockShulkerPos, face);
                    restockBreakingStarted = true;
                } else {
                    mc.gameMode.continueDestroyBlock(restockShulkerPos, face);
                }
                player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
                if (restockStepTicks > 180) {
                    mc.gameMode.stopDestroyBlock();
                    restockBreakingStarted = false;
                    if (isShulkerBlockAt(level, restockShulkerPos)) {
                        stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    } else {
                        setRestockStep(RestockStep.PICKUP_SHULKER);
                    }
                }
            }
            case PICKUP_SHULKER -> {
                if (restockShulkerPos != null && isShulkerBlockAt(level, restockShulkerPos)) {
                    clearGroundWalk();
                    setRestockStep(RestockStep.BREAK_SHULKER);
                    return;
                }
                boolean countRestored = restockShulkerCountBeforePlace <= 0
                        || countAllShulkers(player) >= restockShulkerCountBeforePlace;
                ItemEntity dropped = findDroppedShulkerNear(level, restockShulkerPos, player, 10.0);
                if (countRestored && dropped == null) {
                    clearGroundWalk();
                    restockShulkerPos = null;
                    restockShulkerPlaced = false;
                    restockShulkerCountBeforePlace = -1;
                    if (restockTookFromEchest && restockEchestPos != null && level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                        setRestockStep(RestockStep.OPEN_ECHEST_RETURN);
                    } else {
                        setRestockStep(RestockStep.FINISH);
                    }
                    return;
                }
                if (dropped != null) {
                    if (countEmptyInventorySlots(player) == 0) {
                        walkTowardPoint(player, dropped.position());
                        if (restockStepTicks > 30) {
                            clearGroundWalk();
                            stopWithAlert(Lang.s("autopilot.elytra.shulker_inv_full"));
                        }
                        return;
                    }
                    walkTowardPoint(player, dropped.position());
                } else if (restockShulkerPos != null) {
                    walkTowardPoint(player, Vec3.atCenterOf(restockShulkerPos));
                }
                if (restockStepTicks > 160) {
                    clearGroundWalk();
                    if (restockShulkerCountBeforePlace <= 0 || countAllShulkers(player) >= restockShulkerCountBeforePlace) {
                        restockShulkerPos = null;
                        restockShulkerPlaced = false;
                        restockShulkerCountBeforePlace = -1;
                        if (restockTookFromEchest && restockEchestPos != null && level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                            setRestockStep(RestockStep.OPEN_ECHEST_RETURN);
                        } else {
                            setRestockStep(RestockStep.FINISH);
                        }
                    } else {
                        stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    }
                }
            }
            case OPEN_ECHEST_RETURN -> {
                if (player.containerMenu instanceof ChestMenu) {
                    setRestockStep(RestockStep.PUT_SHULKER_IN_ECHEST);
                    return;
                }
                if (restockEchestPos == null || !level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                    if (restockEchestPlaced && restockEchestCountBeforePlace > 0
                            && countEnderChests(player) < restockEchestCountBeforePlace) {
                        setRestockStep(RestockStep.PICKUP_ECHEST);
                    } else {
                        setRestockStep(RestockStep.FINISH);
                    }
                    return;
                }
                if (Vec3.atCenterOf(restockEchestPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    walkTowardPoint(player, Vec3.atCenterOf(restockEchestPos));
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
                    restockBreakingStarted = false;
                    setRestockStep(RestockStep.PICKUP_ECHEST);
                    return;
                }
                if (countEmptyInventorySlots(player) == 0) {
                    mc.gameMode.stopDestroyBlock();
                    restockBreakingStarted = false;
                    stopWithAlert(Lang.s("autopilot.elytra.shulker_inv_full"));
                    return;
                }
                int silkSlot = findSilkTouchPickaxeSlot(player, 1);
                if (silkSlot < 0) {
                    mc.gameMode.stopDestroyBlock();
                    restockBreakingStarted = false;
                    stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    return;
                }
                if (Vec3.atCenterOf(restockEchestPos).distanceToSqr(player.getEyePosition()) > 3.6 * 3.6) {
                    if (restockBreakingStarted) {
                        mc.gameMode.stopDestroyBlock();
                        restockBreakingStarted = false;
                    }
                    walkTowardPoint(player, Vec3.atCenterOf(restockEchestPos));
                    return;
                }
                if (restockBreakSlotWaitTicks > 0) {
                    restockBreakSlotWaitTicks--;
                    return;
                }
                int hb = ensureItemInHotbarSafe(mc, player, silkSlot);
                if (hb < 0) {
                    mc.gameMode.stopDestroyBlock();
                    stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    return;
                }
                if (player.getInventory().getSelectedSlot() != hb) {
                    player.getInventory().setSelectedSlot(hb);
                    restockBreakSlotWaitTicks = 1;
                    return;
                }
                ItemStack held = player.getMainHandItem();
                if (held.isEmpty() || !held.is(ItemTags.PICKAXES) || !hasEnchantment(held, Enchantments.SILK_TOUCH)) {
                    mc.gameMode.stopDestroyBlock();
                    stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    return;
                }
                lookAtBlock(player, restockEchestPos);
                Direction face = bestBlockFace(player, restockEchestPos);
                if (!restockBreakingStarted || !mc.gameMode.isDestroying()) {
                    mc.gameMode.startDestroyBlock(restockEchestPos, face);
                    restockBreakingStarted = true;
                } else {
                    mc.gameMode.continueDestroyBlock(restockEchestPos, face);
                }
                player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
                if (restockStepTicks > 240) {
                    mc.gameMode.stopDestroyBlock();
                    restockBreakingStarted = false;
                    if (level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                        stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    } else {
                        setRestockStep(RestockStep.PICKUP_ECHEST);
                    }
                }
            }
            case PICKUP_ECHEST -> {
                if (restockEchestPos != null && level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST)) {
                    clearGroundWalk();
                    setRestockStep(RestockStep.BREAK_ECHEST);
                    return;
                }
                boolean countRestored = restockEchestCountBeforePlace <= 0
                        || countEnderChests(player) >= restockEchestCountBeforePlace;
                ItemEntity dropped = findDroppedEnderChestNear(level, restockEchestPos, player, 10.0);
                if (countRestored && dropped == null) {
                    clearGroundWalk();
                    restockEchestPos = null;
                    restockEchestPlaced = false;
                    restockEchestCountBeforePlace = -1;
                    setRestockStep(RestockStep.FINISH);
                    return;
                }
                if (dropped != null) {
                    walkTowardPoint(player, dropped.position());
                } else if (restockEchestPos != null) {
                    walkTowardPoint(player, Vec3.atCenterOf(restockEchestPos));
                }
                if (restockStepTicks > 160) {
                    clearGroundWalk();
                    if (restockEchestCountBeforePlace <= 0 || countEnderChests(player) >= restockEchestCountBeforePlace) {
                        restockEchestPos = null;
                        restockEchestPlaced = false;
                        restockEchestCountBeforePlace = -1;
                        setRestockStep(RestockStep.FINISH);
                    } else {
                        stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                    }
                }
            }
            case CRAFT_FIREWORKS -> {
                fireworkCrafter.tick(mc, player);
                if (fireworkCrafter.isFinished()) {
                    finishRestockOrAutoLog(player);
                }
            }
            case FINISH, NONE -> finishRestockOrAutoLog(player);
        }
    }

    private void setRestockStep(RestockStep next) {
        this.restockStep = next;
        this.restockStepTicks = 0;
        this.restockBreakingStarted = false;
        this.restockBreakSlotWaitTicks = 0;
    }

    private void finishRestockOrAutoLog(LocalPlayer player) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level != null && player != null) {
            boolean shulkerBlock = restockShulkerPos != null && isShulkerBlockAt(level, restockShulkerPos);
            ItemEntity shulkerDrop = findDroppedShulkerNear(level,
                    restockShulkerPos != null ? restockShulkerPos : player.blockPosition(), player, 8.0);
            boolean shulkerMissing = restockShulkerPlaced && restockShulkerCountBeforePlace > 0
                    && countAllShulkers(player) < restockShulkerCountBeforePlace;
            boolean echestBlock = restockEchestPos != null && level.getBlockState(restockEchestPos).is(Blocks.ENDER_CHEST);
            ItemEntity echestDrop = findDroppedEnderChestNear(level,
                    restockEchestPos != null ? restockEchestPos : player.blockPosition(), player, 8.0);
            boolean echestMissing = restockEchestPlaced && restockEchestCountBeforePlace > 0
                    && countEnderChests(player) < restockEchestCountBeforePlace;
            boolean anyUncollected = shulkerBlock || shulkerMissing || shulkerDrop != null
                    || echestBlock || echestMissing || echestDrop != null;
            if (anyUncollected) {
                clearGroundWalk();
                if (mc.gameMode != null) {
                    mc.gameMode.stopDestroyBlock();
                }
                if (state == State.RESTOCK_WORK && restockTotalTicks < 1500) {
                    if (shulkerBlock) {
                        setRestockStep(RestockStep.BREAK_SHULKER);
                        return;
                    }
                    if (shulkerMissing || shulkerDrop != null) {
                        setRestockStep(RestockStep.PICKUP_SHULKER);
                        return;
                    }
                    if (echestBlock) {
                        setRestockStep(RestockStep.BREAK_ECHEST);
                        return;
                    }
                    setRestockStep(RestockStep.PICKUP_ECHEST);
                    return;
                }
                restockStep = RestockStep.NONE;
                stopWithAlert(Lang.s("autopilot.elytra.shulker_left_behind"));
                return;
            }
        }
        int rockets = countSafeRockets(player);
        restockStep = RestockStep.NONE;
        restockShulkerPos = null;
        restockShulkerPlaced = false;
        restockShulkerCountBeforePlace = -1;
        restockEchestPos = null;
        restockEchestPlaced = false;
        restockEchestCountBeforePlace = -1;
        ChunkVaultSettings s = ChunkVaultSettings.get();
        if (rockets > ROCKET_RESERVE) {
            if (player != null) {
                player.sendSystemMessage(Component.literal("§a[ChunkVault] "
                        + Lang.s("autopilot.elytra.restock.done", rockets)));
            }
            if (level != null && !hasUsableElytra(player, elytraRepairThreshold())) {
                if (canStartXpRepair(player)) {
                    beginRepairXp(mc, level, player);
                    return;
                }
                if (canStartBaritoneRepair(level, player, s)) {
                    beginRepairMining(mc, level, player);
                    return;
                }
            }
            if (level != null) {
                enterSafeTakeoff(mc, level, player);
                return;
            }
            state = State.REPAIR_TAKEOFF;
            takeoffActive = true;
            takeoffTicks = 0;
            jumpCooldown = 0;
            return;
        }
        if (!restockCraftAttempted && player != null && FireworkCrafter.canCraft(player)) {
            restockCraftAttempted = true;
            player.sendSystemMessage(Component.literal("§e[ChunkVault] "
                    + Lang.s("autopilot.elytra.restock.crafting")));
            state = State.RESTOCK_WORK;
            fireworkCrafter.start(RESTOCK_TARGET_ROCKETS);
            setRestockStep(RestockStep.CRAFT_FIREWORKS);
            return;
        }
        if (WoodcutterBot.get().isActive()) {
            stopWithAlert(Lang.s("autopilot.elytra.alert.no_rockets"));
            return;
        }
        beginAutoLogWaitSave(s.autopilotAutoLog());
    }

    private static BlockPos[] findAdjacentPlacementSpots(ClientLevel level, LocalPlayer player) {
        BlockPos base = player.blockPosition();
        Vec3 eye = player.getEyePosition();
        int[][] nearOffsets = {
                {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {-1, 1}, {1, -1}, {-1, -1}
        };
        int[][] farOffsets = {
                {2, 0}, {-2, 0}, {0, 2}, {0, -2},
                {2, 1}, {2, -1}, {-2, 1}, {-2, -1},
                {1, 2}, {-1, 2}, {1, -2}, {-1, -2}
        };
        BlockPos first = null;
        BlockPos second = null;
        for (int pass = 0; pass < 2; pass++) {
            boolean requireAir = (pass == 0);
            for (int[][] group : new int[][][]{nearOffsets, farOffsets}) {
                for (int[] off : group) {
                    for (int dy : new int[]{0, -1, 1}) {
                        BlockPos cand = base.offset(off[0], dy, off[1]);
                        if (cand.equals(first) || cand.equals(second)) {
                            continue;
                        }
                        if (Vec3.atCenterOf(cand).distanceToSqr(eye) > 3.8 * 3.8) {
                            continue;
                        }
                        if (player.getBoundingBox().intersects(new AABB(cand))) {
                            continue;
                        }
                        BlockState below = level.getBlockState(cand.below());
                        BlockState at = level.getBlockState(cand);
                        BlockState above = level.getBlockState(cand.above());
                        if (below.isAir() || !below.getFluidState().isEmpty()
                                || !below.isFaceSturdy(level, cand.below(), Direction.UP)) {
                            continue;
                        }
                        if (!at.getFluidState().isEmpty() || !above.getFluidState().isEmpty()) {
                            continue;
                        }
                        boolean spaceOk = requireAir
                                ? (at.isAir() && above.isAir())
                                : (at.canBeReplaced() && above.canBeReplaced());
                        if (spaceOk) {
                            if (first == null) {
                                first = cand;
                            } else {
                                second = cand;
                                return new BlockPos[]{first, second};
                            }
                            break;
                        }
                    }
                }
            }
        }
        return new BlockPos[]{first, second};
    }

    private static boolean clearFoliageIfNeeded(Minecraft mc, ClientLevel level, LocalPlayer player, BlockPos pos) {
        if (mc.gameMode == null || pos == null) {
            return false;
        }
        BlockPos[] toCheck = {pos, pos.above(), player.blockPosition()};
        for (BlockPos target : toCheck) {
            BlockState st = level.getBlockState(target);
            if (!st.isAir() && st.getFluidState().isEmpty() && st.canBeReplaced()) {
                lookAtBlock(player, target);
                mc.gameMode.startDestroyBlock(target, Direction.UP);
                player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
                return true;
            }
        }
        return false;
    }

    private static boolean hasPartialSafeRocketStack(LocalPlayer player) {
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (isSafeFlightRocket(st) && st.getCount() < st.getMaxStackSize()) {
                return true;
            }
        }
        return false;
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

    public static int countAllShulkers(LocalPlayer player) {
        if (player == null) {
            return 0;
        }
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (ContainerContentReader.isShulkerStack(st)) {
                total += Math.max(1, st.getCount());
            }
        }
        ItemStack off = player.getOffhandItem();
        if (ContainerContentReader.isShulkerStack(off)) {
            total += Math.max(1, off.getCount());
        }
        if (player.containerMenu != null) {
            ItemStack carried = player.containerMenu.getCarried();
            if (ContainerContentReader.isShulkerStack(carried)) {
                total += Math.max(1, carried.getCount());
            }
        }
        return total;
    }

    public static int countEnderChests(LocalPlayer player) {
        if (player == null) {
            return 0;
        }
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(Items.ENDER_CHEST)) {
                total += st.getCount();
            }
        }
        ItemStack off = player.getOffhandItem();
        if (!off.isEmpty() && off.is(Items.ENDER_CHEST)) {
            total += off.getCount();
        }
        if (player.containerMenu != null) {
            ItemStack carried = player.containerMenu.getCarried();
            if (!carried.isEmpty() && carried.is(Items.ENDER_CHEST)) {
                total += carried.getCount();
            }
        }
        return total;
    }

    private static ItemEntity findDroppedShulkerNear(ClientLevel level, BlockPos pos, LocalPlayer player, double radius) {
        ItemEntity best = null;
        double bestDistSq = Double.MAX_VALUE;
        Vec3 ref = player != null ? player.position() : (pos != null ? Vec3.atCenterOf(pos) : Vec3.ZERO);
        if (pos != null) {
            AABB box = new AABB(pos).inflate(radius);
            for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, box)) {
                if (!ie.isRemoved() && ContainerContentReader.isShulkerStack(ie.getItem())) {
                    double d = ie.position().distanceToSqr(ref);
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = ie;
                    }
                }
            }
        }
        if (player != null) {
            AABB pBox = player.getBoundingBox().inflate(radius);
            for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, pBox)) {
                if (!ie.isRemoved() && ContainerContentReader.isShulkerStack(ie.getItem())) {
                    double d = ie.position().distanceToSqr(ref);
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = ie;
                    }
                }
            }
        }
        return best;
    }

    private static ItemEntity findDroppedEnderChestNear(ClientLevel level, BlockPos pos, LocalPlayer player, double radius) {
        ItemEntity best = null;
        double bestDistSq = Double.MAX_VALUE;
        Vec3 ref = player != null ? player.position() : (pos != null ? Vec3.atCenterOf(pos) : Vec3.ZERO);
        if (pos != null) {
            AABB box = new AABB(pos).inflate(radius);
            for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, box)) {
                if (!ie.isRemoved() && ie.getItem().is(Items.ENDER_CHEST)) {
                    double d = ie.position().distanceToSqr(ref);
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = ie;
                    }
                }
            }
        }
        if (player != null) {
            AABB pBox = player.getBoundingBox().inflate(radius);
            for (ItemEntity ie : level.getEntitiesOfClass(ItemEntity.class, pBox)) {
                if (!ie.isRemoved() && ie.getItem().is(Items.ENDER_CHEST)) {
                    double d = ie.position().distanceToSqr(ref);
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = ie;
                    }
                }
            }
        }
        return best;
    }

    private static Direction bestBlockFace(LocalPlayer player, BlockPos pos) {
        Vec3 eye = player.getEyePosition();
        Vec3 center = Vec3.atCenterOf(pos);
        if (eye.y >= pos.getY() + 0.85) {
            return Direction.UP;
        }
        double dx = eye.x - center.x;
        double dz = eye.z - center.z;
        if (Math.abs(dx) >= Math.abs(dz)) {
            return dx >= 0.0 ? Direction.EAST : Direction.WEST;
        }
        return dz >= 0.0 ? Direction.SOUTH : Direction.NORTH;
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
        lookAtPoint(player, Vec3.atCenterOf(pos));
    }

    private static void lookAtPoint(LocalPlayer player, Vec3 target) {
        Vec3 eye = player.getEyePosition();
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
        Vec3 hitVec = new Vec3(support.getX() + 0.5, support.getY() + 0.99, support.getZ() + 0.5);
        lookAtPoint(player, hitVec);
        BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, support, false);
        if (mc.level != null) {
            PlayerPlacementTracker.markPlaced(mc.level.dimension().identifier().toString(), targetPos);
        }
        mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
    }

    private static void interactBlockAt(Minecraft mc, LocalPlayer player, BlockPos targetPos) {
        lookAtBlock(player, targetPos);
        Vec3 hitVec = Vec3.atCenterOf(targetPos);
        BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, targetPos, false);
        mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
        player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
    }
}

package com.chunkvault.bot;

import com.chunkvault.autopilot.BaritoneBridge;
import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Unified travel & cross-dimension Nether portal transit service.
 */
public final class TravelService {
    public static final double DIRECT_WALK_MAX_DIST = 10.0;
    public static final double ELYTRA_MIN_DIST = 70.0;
    public static final int MAX_INSIDE_PORTAL_TICKS = 360;
    public static final int MAX_APPROACH_PORTAL_TICKS = 600;
    public static final int MAX_MISSING_PORTAL_TICKS = 100;
    public static final int MAX_NULL_LEVEL_GRACE_TICKS = 200;

    public enum TravelMode {
        DIRECT_WALK,
        BARITONE_WALK,
        ELYTRA_FLIGHT
    }

    public enum PortalState {
        IDLE,
        FLY_TO_PORTAL,
        WALK_TO_PORTAL,
        STAND_IN_PORTAL,
        STEP_OUT,
        DONE,
        FAILED
    }

    private static final TravelService INSTANCE = new TravelService();

    private PortalState portalState = PortalState.IDLE;
    private String portalTargetDim = "";
    private BlockPos portalAnchorPos;
    private BlockPos portalBlockPos;
    private BlockPos stepOutPos;
    private BlockPos lastOverworldPortalPos;
    private BlockPos lastNetherPortalPos;
    private int portalTicks;
    private int insidePortalTicks;
    private int approachPortalTicks;
    private int missingPortalTicks;
    private int nullLevelGraceTicks;
    private int stepOutWaitChunkTicks;
    private int walkNoMoveTicks;
    private BlockPos walkLastPos;
    private boolean walkPathIssued;
    private int walkPathAttempts;
    private boolean walkUseBaritoneFallback;
    private int baritoneGraceTicks;
    private int elytraRetryCooldown;
    private int elytraFlightAttempts;

    private TravelService() {}

    public static TravelService get() {
        return INSTANCE;
    }

    public static TravelMode chooseTravelMode(
            double horizDist,
            String dimension,
            boolean elytraEnabled,
            boolean hasUsableElytra,
            int safeRockets,
            int minRockets,
            boolean underSolidRoof,
            boolean directWalkStuck
    ) {
        if (horizDist <= DIRECT_WALK_MAX_DIST && !directWalkStuck) {
            return TravelMode.DIRECT_WALK;
        }
        if ("minecraft:overworld".equals(dimension)
                && horizDist >= ELYTRA_MIN_DIST
                && elytraEnabled
                && hasUsableElytra
                && safeRockets >= Math.max(1, minRockets)
                && !underSolidRoof) {
            return TravelMode.ELYTRA_FLIGHT;
        }
        return TravelMode.BARITONE_WALK;
    }

    public static TravelMode chooseTravelMode(Minecraft mc, ChunkVaultSettings cfg, BlockPos dest, boolean directWalkStuck) {
        if (mc == null || mc.player == null || mc.level == null || cfg == null || dest == null) {
            return TravelMode.BARITONE_WALK;
        }
        double distXZ = Math.hypot(dest.getX() + 0.5 - mc.player.getX(), dest.getZ() + 0.5 - mc.player.getZ());
        String dim = mc.level.dimension().identifier().toString();
        if (distXZ <= DIRECT_WALK_MAX_DIST && !directWalkStuck) {
            return TravelMode.DIRECT_WALK;
        }
        double minElytraDist = Math.min(80.0, Math.max(60.0, cfg.botElytraMinDist()));
        if ("minecraft:overworld".equals(dim)
                && distXZ >= minElytraDist
                && cfg.botUseElytra()
                && BotInventoryHelper.hasUsableElytraInInventory(mc.player, cfg.botElytraMinDurability())
                && BotInventoryHelper.countSafeRockets(mc.player) >= cfg.botMinRockets()
                && !isDeepUnderSolidRoof(mc.level, mc.player)) {
            return TravelMode.ELYTRA_FLIGHT;
        }
        return TravelMode.BARITONE_WALK;
    }

    public static boolean canUseElytraFromSurface(Minecraft mc, ChunkVaultSettings cfg, BlockPos dest) {
        if (mc == null || mc.player == null || mc.level == null || cfg == null || dest == null) {
            return false;
        }
        String dim = mc.level.dimension().identifier().toString();
        if (!"minecraft:overworld".equals(dim)) return false;
        double distXZ = Math.hypot(dest.getX() + 0.5 - mc.player.getX(), dest.getZ() + 0.5 - mc.player.getZ());
        double minElytraDist = Math.min(80.0, Math.max(60.0, cfg.botElytraMinDist()));
        return distXZ >= minElytraDist
                && cfg.botUseElytra()
                && BotInventoryHelper.hasUsableElytraInInventory(mc.player, cfg.botElytraMinDurability())
                && BotInventoryHelper.countSafeRockets(mc.player) >= cfg.botMinRockets();
    }

    public static boolean isDeepUnderSolidRoof(ClientLevel level, LocalPlayer player) {
        if (level == null || player == null) return false;
        if (player.getY() >= 52.0) return false;
        BlockPos base = player.blockPosition();
        if (level.canSeeSky(base.above(2))) return false;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int covered = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                boolean columnBlocked = false;
                for (int dy = 2; dy <= 10; dy++) {
                    m.set(base.getX() + dx, base.getY() + dy, base.getZ() + dz);
                    if (!level.hasChunkAt(m)) continue;
                    var st = level.getBlockState(m);
                    if (!st.isAir() && !st.getCollisionShape(level, m).isEmpty()
                            && !st.is(net.minecraft.tags.BlockTags.LEAVES)) {
                        columnBlocked = true;
                        break;
                    }
                }
                if (columnBlocked) covered++;
            }
        }
        return covered >= 7;
    }

    public boolean startElytraGoto(Minecraft mc, ChunkVaultSettings cfg, BlockPos dest, boolean landOnArrival) {
        if (mc == null || mc.player == null || dest == null || cfg == null) return false;
        MaintenanceService.get().prepareForFlight(mc, cfg);
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        BaritoneBridge.restoreAllowBreak();
        return ElytraAutopilot.get().startGoto(dest.getX(), null, dest.getZ(), landOnArrival);
    }

    public boolean startWalkTo(BlockPos dest, int nearRadius) {
        if (dest == null) return false;
        BotDirectWalker.stop();
        return nearRadius <= 0 ? BaritoneBridge.gotoBlock(dest) : BaritoneBridge.gotoNear(dest, nearRadius);
    }

    public void stopAll() {
        ElytraAutopilot.get().stop();
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        BaritoneBridge.restoreAllowBreak();
        resetPortalTransit();
    }

    public void resetPortalTransit() {
        portalState = PortalState.IDLE;
        portalTargetDim = "";
        portalAnchorPos = null;
        portalBlockPos = null;
        stepOutPos = null;
        portalTicks = 0;
        insidePortalTicks = 0;
        approachPortalTicks = 0;
        missingPortalTicks = 0;
        nullLevelGraceTicks = 0;
        stepOutWaitChunkTicks = 0;
        walkNoMoveTicks = 0;
        walkLastPos = null;
        walkPathIssued = false;
        walkPathAttempts = 0;
        walkUseBaritoneFallback = false;
        baritoneGraceTicks = 0;
        elytraRetryCooldown = 0;
        elytraFlightAttempts = 0;
    }

    public PortalState portalState() {
        return portalState;
    }

    public String portalTargetDim() {
        return portalTargetDim;
    }

    public static boolean shouldFailStandInPortal(
            boolean insidePortal,
            int insidePortalTicks,
            int approachPortalTicks,
            int missingPortalTicks
    ) {
        if (insidePortal) {
            return insidePortalTicks > MAX_INSIDE_PORTAL_TICKS;
        }
        if (missingPortalTicks > MAX_MISSING_PORTAL_TICKS) {
            return true;
        }
        return approachPortalTicks > MAX_APPROACH_PORTAL_TICKS;
    }

    public static boolean isTransientDimensionSwitch(
            boolean hasConnection,
            boolean playerOrLevelMissing,
            int nullGraceTicks
    ) {
        return playerOrLevelMissing && hasConnection && nullGraceTicks < MAX_NULL_LEVEL_GRACE_TICKS;
    }

    public BlockPos lastNetherPortalPos() {
        return lastNetherPortalPos;
    }

    public BlockPos lastOverworldPortalPos() {
        return lastOverworldPortalPos;
    }

    public BlockPos resolvePortalOrigin(Minecraft mc, String targetDimension, BlockPos preferredPortalPos) {
        if (mc == null || mc.player == null || mc.level == null) return null;
        String curDim = mc.level.dimension().identifier().toString();
        if (preferredPortalPos != null) return preferredPortalPos;

        BaseAreaStore.PortalEntry direct = WorldMemory.get().findNearestPortal(curDim, mc.player.blockPosition());
        if (direct != null) return direct.pos();

        if ("minecraft:overworld".equals(targetDimension)) {
            if (lastNetherPortalPos != null) return lastNetherPortalPos;
            BaseAreaStore.PortalEntry ow = WorldMemory.get().findNearestPortal("minecraft:overworld", null);
            if (ow != null) return ow.expectedOppositePos();
        } else if ("minecraft:the_nether".equals(targetDimension) && lastOverworldPortalPos != null) {
            return lastOverworldPortalPos;
        }
        return findNearestPortalBlock(mc.level, mc.player.blockPosition(), 24);
    }

    public boolean startPortalTransit(Minecraft mc, String targetDimension, BlockPos preferredPortalPos) {
        resetPortalTransit();
        BotDirectWalker.stop();
        if (mc == null || mc.player == null || mc.level == null || targetDimension == null) {
            portalState = PortalState.FAILED;
            return false;
        }
        String curDim = mc.level.dimension().identifier().toString();
        if (curDim.equals(targetDimension)) {
            portalState = PortalState.DONE;
            return true;
        }
        BlockPos anchor = resolvePortalOrigin(mc, targetDimension, preferredPortalPos);
        if (anchor == null) {
            portalState = PortalState.FAILED;
            return false;
        }
        portalTargetDim = targetDimension;
        portalAnchorPos = anchor.immutable();
        ChunkVaultSettings cfg = ChunkVaultSettings.get();
        if (chooseTravelMode(mc, cfg, portalAnchorPos, false) == TravelMode.ELYTRA_FLIGHT
                && startElytraGoto(mc, cfg, portalAnchorPos, true)) {
            portalState = PortalState.FLY_TO_PORTAL;
            portalTicks = 0;
            elytraFlightAttempts = 1;
            elytraRetryCooldown = 160;
            return true;
        }
        portalState = PortalState.WALK_TO_PORTAL;
        portalTicks = 0;
        elytraRetryCooldown = 0;
        return true;
    }

    public PortalState tickPortalTransit(Minecraft mc) {
        if (mc == null) {
            BotDirectWalker.stop();
            BaritoneBridge.restoreAllowBreak();
            portalState = PortalState.FAILED;
            return portalState;
        }
        if (portalState == PortalState.IDLE || portalState == PortalState.DONE || portalState == PortalState.FAILED) {
            return portalState;
        }
        if (mc.player == null || mc.level == null) {
            BotDirectWalker.stop();
            if (isTransientDimensionSwitch(mc.getConnection() != null, true, nullLevelGraceTicks)) {
                nullLevelGraceTicks++;
                return portalState;
            }
            BaritoneBridge.restoreAllowBreak();
            portalState = PortalState.FAILED;
            return portalState;
        }
        nullLevelGraceTicks = 0;

        portalTicks++;
        if (baritoneGraceTicks > 0) {
            baritoneGraceTicks--;
        }
        if (elytraRetryCooldown > 0) {
            elytraRetryCooldown--;
        }

        String curDim = mc.level.dimension().identifier().toString();
        if (curDim.equals(portalTargetDim) && portalState != PortalState.STEP_OUT) {
            BotDirectWalker.stop();
            BlockPos arrivedAt = mc.player.blockPosition().immutable();
            BlockPos frameBlock = findPortalEntryBlock(mc.level, arrivedAt, 6);
            BlockPos savePos = frameBlock != null ? frameBlock : arrivedAt;
            BaseAreaStore.BaseState base = BaseAreaStore.state();
            base.addOrUpdatePortal(new BaseAreaStore.PortalEntry(
                    base.nextAutoPortalName(curDim), curDim, savePos, null, true, System.currentTimeMillis()
            ));
            if ("minecraft:the_nether".equals(curDim)) {
                lastNetherPortalPos = savePos;
            } else if ("minecraft:overworld".equals(curDim)) {
                lastOverworldPortalPos = savePos;
            }
            stepOutPos = mc.level.hasChunkAt(arrivedAt) ? pickStepOutPos(mc.level, arrivedAt) : null;
            BaritoneBridge.stop();
            BaritoneBridge.saveAndApplyAllowBreak(false);
            walkUseBaritoneFallback = false;
            portalState = PortalState.STEP_OUT;
            portalTicks = 0;
            insidePortalTicks = 0;
            approachPortalTicks = 0;
            missingPortalTicks = 0;
            stepOutWaitChunkTicks = 0;
            return portalState;
        }

        if (portalState == PortalState.WALK_TO_PORTAL
                || portalState == PortalState.STAND_IN_PORTAL
                || portalState == PortalState.STEP_OUT) {
            // Never let Baritone dig blocks or tunnels under/around the Nether portal frame,
            // except while climbing out of a deep mine far from the portal.
            boolean climbingOutOfMine = portalState == PortalState.WALK_TO_PORTAL
                    && portalAnchorPos != null
                    && Math.hypot(portalAnchorPos.getX() + 0.5 - mc.player.getX(),
                                  portalAnchorPos.getZ() + 0.5 - mc.player.getZ()) > 40.0
                    && isDeepUnderSolidRoof(mc.level, mc.player)
                    && !BaseAreaStore.state().isProtectedWithMargin(mc.player.blockPosition(), curDim, 6);
            BaritoneBridge.saveAndApplyAllowBreak(climbingOutOfMine);
        }

        switch (portalState) {
            case FLY_TO_PORTAL -> {
                if (portalTicks < 10) {
                    return portalState;
                }
                ElytraAutopilot ap = ElytraAutopilot.get();
                if (ap.state() == ElytraAutopilot.State.PAUSED_ALERT) {
                    ap.stop();
                    MaintenanceService.get().prepareForGroundWork(mc, ChunkVaultSettings.get());
                    portalState = PortalState.WALK_TO_PORTAL;
                    portalTicks = 0;
                    walkNoMoveTicks = 0;
                    walkPathIssued = false;
                    walkPathAttempts = 0;
                    walkUseBaritoneFallback = false;
                    baritoneGraceTicks = 0;
                    elytraRetryCooldown = 160;
                    return portalState;
                }
                if (!ap.isActive() && !mc.player.isFallFlying()) {
                    MaintenanceService.get().prepareForGroundWork(mc, ChunkVaultSettings.get());
                    portalState = PortalState.WALK_TO_PORTAL;
                    portalTicks = 0;
                    walkNoMoveTicks = 0;
                    walkPathIssued = false;
                    walkPathAttempts = 0;
                    walkUseBaritoneFallback = false;
                    baritoneGraceTicks = 0;
                    elytraRetryCooldown = 160;
                }
            }
            case WALK_TO_PORTAL -> {
                if (isPlayerInsidePortal(mc.level, mc.player)) {
                    BotDirectWalker.stop();
                    BaritoneBridge.stop();
                    MaintenanceService.get().prepareForGroundWork(mc, ChunkVaultSettings.get());
                    portalState = PortalState.STAND_IN_PORTAL;
                    portalTicks = 0;
                    insidePortalTicks = 0;
                    approachPortalTicks = 0;
                    missingPortalTicks = 0;
                    walkUseBaritoneFallback = false;
                    baritoneGraceTicks = 0;
                    return portalState;
                }
                BlockPos nearbyPortal = findPortalEntryBlock(mc.level, mc.player.blockPosition(), 10);
                if (nearbyPortal == null && portalAnchorPos != null && mc.level.isLoaded(portalAnchorPos)) {
                    nearbyPortal = findPortalEntryBlock(mc.level, portalAnchorPos, 12);
                }
                if (nearbyPortal != null) {
                    portalBlockPos = nearbyPortal;
                    double pDistHoriz = Math.hypot(
                            nearbyPortal.getX() + 0.5 - mc.player.getX(),
                            nearbyPortal.getZ() + 0.5 - mc.player.getZ()
                    );
                    if (pDistHoriz <= 12.0 && Math.abs(nearbyPortal.getY() - mc.player.getY()) <= 6.0) {
                        BotDirectWalker.stop();
                        BaritoneBridge.stop();
                        MaintenanceService.get().prepareForGroundWork(mc, ChunkVaultSettings.get());
                        portalState = PortalState.STAND_IN_PORTAL;
                        portalTicks = 0;
                        insidePortalTicks = 0;
                        approachPortalTicks = 0;
                        missingPortalTicks = 0;
                        walkUseBaritoneFallback = false;
                        baritoneGraceTicks = 0;
                        return portalState;
                    }
                }

                // Once the bot climbs out of a mine/cave onto the surface while still far from the portal,
                // immediately swap to Elytra and fly instead of walking/swimming hundreds of blocks.
                if (portalAnchorPos != null
                        && elytraRetryCooldown <= 0
                        && elytraFlightAttempts < 4
                        && portalTicks % 20 == 5) {
                    ChunkVaultSettings cfg = ChunkVaultSettings.get();
                    if (chooseTravelMode(mc, cfg, portalAnchorPos, false) == TravelMode.ELYTRA_FLIGHT) {
                        BotDirectWalker.stop();
                        BaritoneBridge.stop();
                        BaritoneBridge.restoreAllowBreak();
                        if (startElytraGoto(mc, cfg, portalAnchorPos, true)) {
                            portalState = PortalState.FLY_TO_PORTAL;
                            portalTicks = 0;
                            elytraFlightAttempts++;
                            elytraRetryCooldown = 160;
                            walkPathIssued = false;
                            walkNoMoveTicks = 0;
                            walkPathAttempts = 0;
                            return portalState;
                        }
                        elytraRetryCooldown = 160;
                    }
                }

                BlockPos walkGoal = portalBlockPos != null ? portalBlockPos : portalAnchorPos;
                if (walkGoal == null) {
                    BotDirectWalker.stop();
                    BaritoneBridge.restoreAllowBreak();
                    portalState = PortalState.FAILED;
                    return portalState;
                }
                BlockPos cur = mc.player.blockPosition();
                if (walkLastPos == null) walkLastPos = cur;
                else if (cur.distSqr(walkLastPos) >= 2.25) {
                    walkLastPos = cur;
                    walkNoMoveTicks = 0;
                    walkPathAttempts = 0;
                } else {
                    walkNoMoveTicks++;
                }

                double horizDist = Math.hypot(
                        walkGoal.getX() + 0.5 - mc.player.getX(),
                        walkGoal.getZ() + 0.5 - mc.player.getZ()
                );
                if (horizDist <= DIRECT_WALK_MAX_DIST && !walkUseBaritoneFallback) {
                    if (BaritoneBridge.isBusy()) BaritoneBridge.stop();
                    BotDirectWalker.WalkResult wr = BotDirectWalker.walkToward(
                            mc.player, mc.level, Vec3.atBottomCenterOf(walkGoal), 1.2
                    );
                    if (wr == BotDirectWalker.WalkResult.STUCK) {
                        walkUseBaritoneFallback = true;
                        BotDirectWalker.stop();
                    }
                    return portalState;
                }

                BotDirectWalker.stop();
                if (!walkPathIssued) {
                    BaritoneBridge.gotoNear(walkGoal, 2);
                    walkPathIssued = true;
                    walkPathAttempts++;
                    baritoneGraceTicks = 15;
                } else if (baritoneGraceTicks <= 0 && !BaritoneBridge.isBusy()) {
                    if (walkPathAttempts >= 5 && walkNoMoveTicks >= 40) {
                        BaritoneBridge.stop();
                        BaritoneBridge.restoreAllowBreak();
                        portalState = PortalState.FAILED;
                        return portalState;
                    }
                    if (portalTicks % 15 == 0) {
                        BaritoneBridge.gotoNear(walkGoal, 2);
                        walkPathAttempts++;
                        baritoneGraceTicks = 15;
                    }
                }
                if (walkNoMoveTicks > 200) {
                    BaritoneBridge.stop();
                    BaritoneBridge.restoreAllowBreak();
                    portalState = PortalState.FAILED;
                }
            }
            case STAND_IN_PORTAL -> {
                if (isPlayerInsidePortal(mc.level, mc.player)) {
                    BotDirectWalker.stop();
                    BaritoneBridge.stop();
                    missingPortalTicks = 0;
                    insidePortalTicks++;
                    if (shouldFailStandInPortal(true, insidePortalTicks, approachPortalTicks, missingPortalTicks)) {
                        BaritoneBridge.restoreAllowBreak();
                        portalState = PortalState.FAILED;
                    }
                    return portalState;
                }
                approachPortalTicks++;
                BlockPos refreshed = findPortalEntryBlock(
                        mc.level, portalBlockPos != null ? portalBlockPos : mc.player.blockPosition(), 10
                );
                if (refreshed != null) {
                    portalBlockPos = refreshed;
                } else if (portalBlockPos == null || !mc.level.getBlockState(portalBlockPos).is(Blocks.NETHER_PORTAL)) {
                    portalBlockPos = findNearestPortalBlock(mc.level, mc.player.blockPosition(), 10);
                }
                if (portalBlockPos == null) {
                    missingPortalTicks++;
                    BotDirectWalker.stop();
                    if (shouldFailStandInPortal(false, insidePortalTicks, approachPortalTicks, missingPortalTicks)) {
                        BaritoneBridge.stop();
                        BaritoneBridge.restoreAllowBreak();
                        portalState = PortalState.FAILED;
                    }
                    return portalState;
                }
                missingPortalTicks = 0;
                double pDistHoriz = Math.hypot(
                        portalBlockPos.getX() + 0.5 - mc.player.getX(),
                        portalBlockPos.getZ() + 0.5 - mc.player.getZ()
                );
                if (!walkUseBaritoneFallback) {
                    if (BaritoneBridge.isBusy()) BaritoneBridge.stop();
                    BotDirectWalker.WalkResult wr = BotDirectWalker.walkToward(
                            mc.player, mc.level, Vec3.atBottomCenterOf(portalBlockPos), 0.35
                    );
                    if (wr == BotDirectWalker.WalkResult.STUCK) {
                        walkUseBaritoneFallback = true;
                        BotDirectWalker.stop();
                    }
                } else {
                    if (pDistHoriz <= 2.0 && Math.abs(portalBlockPos.getY() - mc.player.getY()) <= 1.2) {
                        BaritoneBridge.stop();
                        walkUseBaritoneFallback = false;
                    } else if (baritoneGraceTicks <= 0 && !BaritoneBridge.isBusy() && portalTicks % 12 == 1) {
                        BaritoneBridge.gotoNear(portalBlockPos, pDistHoriz <= 2.6 ? 0 : 1);
                        baritoneGraceTicks = 12;
                    }
                }
                if (shouldFailStandInPortal(false, insidePortalTicks, approachPortalTicks, missingPortalTicks)) {
                    BotDirectWalker.stop();
                    BaritoneBridge.stop();
                    BaritoneBridge.restoreAllowBreak();
                    portalState = PortalState.FAILED;
                }
            }
            case STEP_OUT -> {
                if (!mc.level.hasChunkAt(mc.player.blockPosition()) && stepOutWaitChunkTicks < 100) {
                    stepOutWaitChunkTicks++;
                    portalTicks = Math.max(0, portalTicks - 1);
                    return portalState;
                }
                if (stepOutPos == null && mc.level.hasChunkAt(mc.player.blockPosition())) {
                    stepOutPos = pickStepOutPos(mc.level, mc.player.blockPosition());
                }
                if (!isPlayerInsidePortal(mc.level, mc.player) && portalTicks >= 10) {
                    BotDirectWalker.stop();
                    BaritoneBridge.stop();
                    BaritoneBridge.restoreAllowBreak();
                    portalState = PortalState.DONE;
                    return portalState;
                }
                if (stepOutPos != null) {
                    if (!walkUseBaritoneFallback) {
                        BotDirectWalker.WalkResult wr = BotDirectWalker.walkToward(
                                mc.player, mc.level, Vec3.atBottomCenterOf(stepOutPos), 0.65
                        );
                        if (wr == BotDirectWalker.WalkResult.STUCK) {
                            walkUseBaritoneFallback = true;
                            BotDirectWalker.stop();
                        }
                    } else if (baritoneGraceTicks <= 0 && !BaritoneBridge.isBusy()) {
                        BaritoneBridge.gotoBlock(stepOutPos);
                        baritoneGraceTicks = 12;
                    }
                }
                if (portalTicks > 80) {
                    BotDirectWalker.stop();
                    BaritoneBridge.stop();
                    BaritoneBridge.restoreAllowBreak();
                    portalState = PortalState.DONE;
                }
            }
            default -> {}
        }
        return portalState;
    }

    public static BlockPos selectLowestStandablePortalBlock(List<BlockPos> candidates, BlockPos reference) {
        if (candidates == null || candidates.isEmpty()) return null;
        BlockPos best = null;
        for (BlockPos c : candidates) {
            if (c == null) continue;
            if (best == null || c.getY() < best.getY()
                    || (c.getY() == best.getY() && reference != null && c.distSqr(reference) < best.distSqr(reference))) {
                best = c;
            }
        }
        return best;
    }

    public static BlockPos findPortalEntryBlock(ClientLevel level, BlockPos center, int radius) {
        if (level == null || center == null) return null;
        int r = Math.max(2, radius);
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        List<BlockPos> standable = new ArrayList<>();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (!level.hasChunkAt(m.set(center.getX() + dx, center.getY(), center.getZ() + dz))) continue;
                for (int dy = -10; dy <= 10; dy++) {
                    m.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    if (!level.getBlockState(m).is(Blocks.NETHER_PORTAL)) continue;
                    BlockPos imm = m.immutable();
                    BlockPos below = imm.below();
                    BlockPos above = imm.above();
                    if (!level.getBlockState(below).getCollisionShape(level, below).isEmpty()
                            && level.getBlockState(above).getCollisionShape(level, above).isEmpty()) {
                        standable.add(imm);
                    }
                }
            }
        }
        BlockPos best = selectLowestStandablePortalBlock(standable, center);
        return best != null ? best : findNearestPortalBlock(level, center, r);
    }

    public static boolean isPlayerInsidePortal(ClientLevel level, LocalPlayer player) {
        if (level == null || player == null) return false;
        BlockPos feet = player.blockPosition();
        if (level.getBlockState(feet).is(Blocks.NETHER_PORTAL)
                || level.getBlockState(feet.above()).is(Blocks.NETHER_PORTAL)) {
            return true;
        }
        AABB box = player.getBoundingBox().deflate(0.05);
        int minX = Mth.floor(box.minX);
        int minY = Mth.floor(box.minY);
        int minZ = Mth.floor(box.minZ);
        int maxX = Mth.floor(box.maxX);
        int maxY = Mth.floor(box.maxY);
        int maxZ = Mth.floor(box.maxZ);
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    m.set(x, y, z);
                    if (level.getBlockState(m).is(Blocks.NETHER_PORTAL)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static BlockPos findNearestPortalBlock(ClientLevel level, BlockPos center, int radius) {
        if (level == null || center == null) return null;
        int r = Math.max(2, radius);
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (!level.hasChunkAt(m.set(center.getX() + dx, center.getY(), center.getZ() + dz))) continue;
                for (int dy = -10; dy <= 10; dy++) {
                    m.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    if (level.getBlockState(m).is(Blocks.NETHER_PORTAL)) {
                        double d = m.distSqr(center);
                        if (d < bestDist) {
                            bestDist = d;
                            best = m.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private static BlockPos pickStepOutPos(ClientLevel level, BlockPos origin) {
        int[][] offsets = {
                {2, 0}, {-2, 0}, {0, 2}, {0, -2},
                {2, 2}, {-2, 2}, {2, -2}, {-2, -2},
                {3, 0}, {-3, 0}, {0, 3}, {0, -3}
        };
        for (int dy : new int[]{0, -1, 1}) {
            for (int[] off : offsets) {
                BlockPos cand = origin.offset(off[0], dy, off[1]);
                if (!level.getBlockState(cand).is(Blocks.NETHER_PORTAL)
                        && LocalPathfinder.isSafeSolidFloor(level, cand.below())
                        && LocalPathfinder.isSafePassable(level, cand)
                        && LocalPathfinder.isSafePassable(level, cand.above())) {
                    return cand;
                }
            }
        }
        return origin.offset(2, 0, 0);
    }
}

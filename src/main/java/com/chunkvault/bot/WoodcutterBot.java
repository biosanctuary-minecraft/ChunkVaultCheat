package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.BaritoneBridge;
import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.FireworkCrafter;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Autonomous Woodcutter bot integrated natively into ChunkVault:
 * uses BaseAreaStore protection, BotSeedOracle, ElytraAutopilot (/cv), BaritoneBridge,
 * BotChestDepositor/BotStorageFetcher, and Antigravity-style action approvals.
 */
public final class WoodcutterBot {
    public enum State {
        IDLE,
        WAITING_APPROVAL,
        SEARCHING_FOREST,
        FETCHING_GEAR,
        CRAFTING_ROCKETS,
        FLYING_TO_FOREST,
        TRAVELING_TO_FOREST,
        CHOPPING,
        COLLECTING_DROPS,
        FLYING_HOME,
        RETURNING_HOME,
        DEPOSITING,
        STASHING_BUFFER,
        STASHING_SHULKER,
        SLEEPING
    }

    private static final WoodcutterBot INSTANCE = new WoodcutterBot();

    private final Minecraft mc = Minecraft.getInstance();
    private final BotSafety safety = new BotSafety(mc);
    private final BotChestDepositor depositor = new BotChestDepositor(mc);
    private final BotStorageFetcher gearFetcher = new BotStorageFetcher(mc);
    private final BotShulkerStasher shulkerStasher = new BotShulkerStasher(mc);
    private final FireworkCrafter rocketCrafter = new FireworkCrafter();

    private volatile boolean active;
    private volatile State state = State.IDLE;
    private State stateBeforeSleep = State.SEARCHING_FOREST;
    private int stateTicks;

    private CompletableFuture<Optional<BotSeedOracle.BiomeSearchResult>> searchFuture;
    private BlockPos forestTarget;
    private final List<BlockPos> exhaustedSpots = new ArrayList<>();
    private final Map<BlockPos, Long> unreachableLogs = new HashMap<>();
    private final Map<BlockPos, Long> unreachableChests = new HashMap<>();
    private final Map<Integer, Long> unreachableDrops = new HashMap<>();

    // Approval & transport state
    private boolean awaitingApproval;
    private boolean choppingApprovedForSpot;
    private boolean sleepDeniedThisNight;
    private boolean flightInitiatedByBot;
    private BlockPos pendingFlightTarget;
    private State pendingFlightState;
    private State pendingPostFlightState;
    private State pendingFallbackWalkState;
    private boolean fetchedElytraThisLeg;
    private boolean fetchedRocketsThisLeg;
    private boolean fetchedChestplateThisLeg;
    private boolean checkedTotemsThisLeg;
    private boolean returnFlightAttempted;
    private boolean bufferCleanupAttempted;
    private State pendingHomeArrivalState = State.RETURNING_HOME;

    // Chopping / replanting state
    private BlockPos activeTreeAnchor;
    private BlockPos activeTargetLog;
    private BlockPos activeLogStandPos;
    private boolean approachUseBaritoneFallback;
    private int stoodUnreachableTicks;
    private int approachTicks;
    private int miningTicks;
    private int travelScanTimer;
    private BlockPos lastTravelPos;
    private int stuckTravelTicks;
    private BlockPos pendingReplantSpot;
    private Block lastChoppedLogBlock;
    private int replantTicks;
    private int choppedLogs;
    private int depositedLogsTotal;
    private int tripLogBaseline = -1;
    private boolean baritoneMineIssued;
    private int baritoneMineIdleTicks;
    private boolean returnHomeAfterDrops;
    private int activeDropId = -1;
    private int dropApproachTicks;
    private boolean dropUseBaritoneFallback;
    private int ticksSinceLastLogBroken = 999;
    private boolean enemyPaused;
    private boolean combatPaused;
    private boolean sleepingConfirmed;

    private WoodcutterBot() {}

    public static WoodcutterBot get() {
        return INSTANCE;
    }

    public boolean isActive() {
        return active;
    }

    public State state() {
        return state;
    }

    public int choppedLogs() {
        return choppedLogs;
    }

    public String stateLangKey() {
        return "bot.state." + state.name().toLowerCase(java.util.Locale.ROOT);
    }

    public boolean toggle() {
        if (active) {
            stop(Lang.s("bot.msg.stopped_user"));
            return false;
        }
        return start();
    }

    public boolean start() {
        if (active) return true;
        if (mc.player == null || mc.level == null) return false;
        if (!BaritoneBridge.isAvailable()) {
            chat("§c[ChunkVault] " + Lang.s("bot.msg.no_baritone"));
            return false;
        }

        safety.reset();
        depositor.reset();
        gearFetcher.reset();
        cancelSearchFuture();
        exhaustedSpots.clear();
        unreachableLogs.clear();
        unreachableChests.clear();
        unreachableDrops.clear();
        activeTreeAnchor = null;
        activeTargetLog = null;
        activeLogStandPos = null;
        approachUseBaritoneFallback = false;
        stoodUnreachableTicks = 0;
        forestTarget = null;
        BaseAreaStore.activeForestTarget = null;
        BaseAreaStore.sessionPortalAnchor = mc.player.blockPosition();
        pendingReplantSpot = null;
        lastChoppedLogBlock = null;
        replantTicks = 0;
        choppedLogs = 0;
        depositedLogsTotal = 0;
        tripLogBaseline = -1;
        baritoneMineIssued = false;
        baritoneMineIdleTicks = 0;
        returnHomeAfterDrops = false;
        activeDropId = -1;
        dropApproachTicks = 0;
        dropUseBaritoneFallback = false;
        ticksSinceLastLogBroken = 999;
        BotDirectWalker.stop();
        enemyPaused = false;
        combatPaused = false;
        CombatGuard.reset();
        sleepingConfirmed = false;
        sleepDeniedThisNight = false;
        awaitingApproval = false;
        choppingApprovedForSpot = false;
        lastTravelPos = null;
        stuckTravelTicks = 0;
        flightInitiatedByBot = false;
        rocketCrafter.reset();
        shulkerStasher.reset();
        bufferCleanupAttempted = false;
        pendingHomeArrivalState = State.RETURNING_HOME;
        resetLegFlightFlags();

        active = true;
        state = State.SEARCHING_FOREST;
        stateBeforeSleep = State.SEARCHING_FOREST;
        stateTicks = 0;
        int goal = ChunkVaultSettings.get().botTargetLogs();
        if (goal > 0) {
            chat("§a[ChunkVault] " + Lang.s("bot.msg.started_target", Lang.s(currentWood().langKey()), goal));
        } else {
            chat("§a[ChunkVault] " + Lang.s("bot.msg.started", Lang.s(currentWood().langKey())));
        }
        return true;
    }

    public void stop(String reason) {
        if (!active && state == State.IDLE) return;
        active = false;
        awaitingApproval = false;
        cancelSearchFuture();
        if (flightInitiatedByBot) {
            ElytraAutopilot.get().stop();
            flightInitiatedByBot = false;
        }
        BaritoneBridge.stop();
        BotDirectWalker.stop();
        BaritoneBridge.restoreAllMiningSettings();
        baritoneMineIssued = false;
        baritoneMineIdleTicks = 0;
        tripLogBaseline = -1;
        safety.stopEating();
        depositor.reset();
        gearFetcher.reset();
        rocketCrafter.reset();
        shulkerStasher.reset();
        bufferCleanupAttempted = false;
        pendingHomeArrivalState = State.RETURNING_HOME;
        unreachableChests.clear();
        unreachableDrops.clear();
        activeTreeAnchor = null;
        activeTargetLog = null;
        activeLogStandPos = null;
        approachUseBaritoneFallback = false;
        stoodUnreachableTicks = 0;
        returnHomeAfterDrops = false;
        activeDropId = -1;
        dropApproachTicks = 0;
        dropUseBaritoneFallback = false;
        ticksSinceLastLogBroken = 999;
        BotDirectWalker.stop();
        combatPaused = false;
        CombatGuard.reset();
        if (mc.gameMode != null) BotBlockBreaker.stop(mc);
        BaseAreaStore.activeForestTarget = null;
        state = State.IDLE;
        if (reason != null && !reason.isEmpty()) {
            chat("§e[ChunkVault] " + reason);
        }
    }

    public void onDisconnect() {
        active = false;
        awaitingApproval = false;
        cancelSearchFuture();
        flightInitiatedByBot = false;
        rocketCrafter.reset();
        shulkerStasher.reset();
        bufferCleanupAttempted = false;
        pendingHomeArrivalState = State.RETURNING_HOME;
        unreachableChests.clear();
        unreachableDrops.clear();
        activeTreeAnchor = null;
        activeTargetLog = null;
        activeLogStandPos = null;
        approachUseBaritoneFallback = false;
        stoodUnreachableTicks = 0;
        returnHomeAfterDrops = false;
        activeDropId = -1;
        dropApproachTicks = 0;
        dropUseBaritoneFallback = false;
        ticksSinceLastLogBroken = 999;
        BotDirectWalker.stop();
        combatPaused = false;
        CombatGuard.reset();
        BaritoneBridge.restoreAllMiningSettings();
        baritoneMineIssued = false;
        baritoneMineIdleTicks = 0;
        tripLogBaseline = -1;
        safety.stopEating();
        depositor.reset();
        gearFetcher.reset();
        BaseAreaStore.activeForestTarget = null;
        state = State.IDLE;
    }

    public void tick(Minecraft client) {
        if (!active) return;
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            onDisconnect();
            return;
        }

        ChunkVaultSettings cfg = ChunkVaultSettings.get();
        safety.tickSleepTracker();
        if (!mc.level.isDarkOutside()) {
            sleepDeniedThisNight = false;
        }
        enforceBaritoneZonePolicy(cfg);

        BotSafety.SafetyAction threat = safety.checkThreats(
                cfg.botLowHpDisconnect(), cfg.botMinHealth(), cfg.botEnemyAction(), cfg.botEnemyRange()
        );
        if (threat == BotSafety.SafetyAction.DISCONNECT_LOW_HP) {
            disconnectAndStop("ChunkVault Bot: Low HP (" + String.format("%.1f", mc.player.getHealth()) + ")");
            return;
        }
        if (threat == BotSafety.SafetyAction.DISCONNECT_ENEMY) {
            disconnectAndStop("ChunkVault Bot: Foreign player nearby");
            return;
        }
        if (threat == BotSafety.SafetyAction.PAUSE_ENEMY && state != State.FLYING_TO_FOREST && state != State.FLYING_HOME) {
            if (!enemyPaused) {
                enemyPaused = true;
                BotDirectWalker.stop();
                BaritoneBridge.stop();
                baritoneMineIssued = false;
                baritoneMineIdleTicks = 0;
                BotBlockBreaker.stop(mc);
                chat("§e[ChunkVault] " + Lang.s("bot.msg.enemy_paused", cfg.botEnemyRange()));
            }
            return;
        } else if (enemyPaused) {
            enemyPaused = false;
            chat("§a[ChunkVault] " + Lang.s("bot.msg.enemy_clear"));
        }

        if (state == State.WAITING_APPROVAL) {
            if (!awaitingApproval || !BotApprovalManager.get().hasPending()) {
                awaitingApproval = false;
            }
            return;
        }

        if (state != State.FLYING_TO_FOREST && state != State.FLYING_HOME) {
            MaintenanceService.get().tickOffhandTotem(mc, cfg);
            if (state == State.CHOPPING && CombatGuard.isCombatPaused(mc, cfg)) {
                if (!combatPaused) {
                    combatPaused = true;
                    BotBlockBreaker.stop(mc);
                    BotDirectWalker.stop();
                    BaritoneBridge.stop();
                    baritoneMineIssued = false;
                    baritoneMineIdleTicks = 0;
                }
                return;
            }
            combatPaused = false;
            if (safety.tickAutoEat(cfg.botAutoEat(), cfg.botMinHunger())) {
                BotDirectWalker.stop();
                BaritoneBridge.stop();
                baritoneMineIssued = false;
                baritoneMineIdleTicks = 0;
                BotBlockBreaker.stop(mc);
                return;
            }
        }

        if (pendingReplantSpot != null) {
            tickPendingReplant(cfg);
        }

        BlockPos bed = BotSafety.effectiveBedPos();
        if (cfg.botSleepAtNight()
                && !sleepDeniedThisNight
                && state != State.SLEEPING
                && state != State.DEPOSITING
                && state != State.STASHING_BUFFER
                && state != State.STASHING_SHULKER
                && state != State.RETURNING_HOME
                && state != State.FLYING_TO_FOREST
                && state != State.FLYING_HOME
                && state != State.FETCHING_GEAR
                && state != State.CRAFTING_ROCKETS
                && bed != null
                && safety.needsSleep(cfg.botSleepIntervalDays(), bed)) {
            BaritoneBridge.stop();
            baritoneMineIssued = false;
            baritoneMineIdleTicks = 0;
            BotBlockBreaker.stop(mc);
            State resume = (state == State.SEARCHING_FOREST || state == State.TRAVELING_TO_FOREST)
                    ? State.TRAVELING_TO_FOREST : state;
            requestApproval(
                    BotApprovalManager.ActionType.SLEEP_IN_BED,
                    Lang.s("bot.approval.sleep", bed.toShortString()),
                    bed.toShortString(),
                    () -> {
                        stateBeforeSleep = resume;
                        state = State.SLEEPING;
                        stateTicks = 0;
                        sleepingConfirmed = false;
                    },
                    () -> {
                        sleepDeniedThisNight = true;
                        state = resume;
                        stateTicks = 0;
                    }
            );
            return;
        }

        stateTicks++;
        switch (state) {
            case SEARCHING_FOREST -> tickSearchingForest(cfg);
            case FETCHING_GEAR -> tickFetchingGear(cfg);
            case CRAFTING_ROCKETS -> tickCraftingRockets(cfg);
            case FLYING_TO_FOREST -> tickFlying(cfg, State.CHOPPING, State.TRAVELING_TO_FOREST);
            case TRAVELING_TO_FOREST -> tickTravelingToForest(cfg);
            case CHOPPING -> tickChopping(cfg);
            case COLLECTING_DROPS -> tickCollectingDrops(cfg);
            case FLYING_HOME -> tickFlying(cfg, pendingHomeArrivalState, pendingHomeArrivalState);
            case RETURNING_HOME -> tickReturningHome(cfg);
            case DEPOSITING -> tickDepositing(cfg);
            case STASHING_BUFFER -> tickStashingBuffer(cfg);
            case STASHING_SHULKER -> tickStashingShulker(cfg);
            case SLEEPING -> tickSleeping(cfg);
            default -> {}
        }
    }

    private void requestApproval(
            BotApprovalManager.ActionType type,
            String title,
            String details,
            Runnable onApprove,
            Runnable onDeny
    ) {
        awaitingApproval = true;
        State prev = state;
        state = State.WAITING_APPROVAL;
        stateTicks = 0;
        BotApprovalManager.get().request(
                type, title, details,
                () -> {
                    awaitingApproval = false;
                    if (!active) return;
                    if (onApprove != null) onApprove.run();
                },
                () -> {
                    awaitingApproval = false;
                    if (!active) return;
                    if (onDeny != null) onDeny.run();
                    else stop(Lang.s("bot.msg.denied_stop", title));
                    if (state == State.WAITING_APPROVAL && active) {
                        state = prev;
                    }
                }
        );
    }

    private void enforceBaritoneZonePolicy(ChunkVaultSettings cfg) {
        String dim = mc.level.dimension().identifier().toString();
        boolean nearProtected = BaseAreaStore.isProtectedWithMargin(
                mc.player.blockPosition(), dim, Math.max(8, cfg.botZoneSafetyBuffer() + 4)
        );
        if (!nearProtected && state == State.CHOPPING) {
            BaritoneBridge.saveAndApplyAllowBreak(true);
            BaritoneBridge.saveAndApplyAllowPlace(false);
            BaritoneBridge.saveAndApplyMineScanDrops(cfg.botCollectDrops());
        } else {
            BaritoneBridge.saveAndApplyAllowBreak(false);
            BaritoneBridge.restoreAllowPlace();
        }
    }

    private void resetLegFlightFlags() {
        fetchedElytraThisLeg = false;
        fetchedRocketsThisLeg = false;
        fetchedChestplateThisLeg = false;
        checkedTotemsThisLeg = false;
        returnFlightAttempted = false;
    }

    private void beginTravelTo(
            ChunkVaultSettings cfg,
            BlockPos dest,
            State flightState,
            State arrivalState,
            State fallbackWalkState
    ) {
        if (dest == null) {
            state = fallbackWalkState;
            stateTicks = 0;
            return;
        }

        double distXZ = Math.hypot(mc.player.getX() - dest.getX(), mc.player.getZ() - dest.getZ());
        if (MaintenanceService.get().needsChestplateFromBase(mc.player, cfg)
                && !fetchedChestplateThisLeg
                && isNearBaseStorage(cfg)) {
            fetchedChestplateThisLeg = true;
            List<BlockPos> chestplates = StorageService.get().findBaseStorageChests(
                    mc, BotInventoryHelper::isChestplate, 128
            );
            if (!chestplates.isEmpty()) {
                pendingFlightTarget = dest;
                pendingFlightState = flightState;
                pendingPostFlightState = arrivalState;
                pendingFallbackWalkState = fallbackWalkState;
                requestApproval(
                        BotApprovalManager.ActionType.TAKE_FROM_STORAGE,
                        Lang.s("bot.approval.take_chestplate", chestplates.get(0).toShortString()),
                        chestplates.get(0).toShortString(),
                        () -> {
                            gearFetcher.start(chestplates, BotInventoryHelper::isChestplate, 1, cfg.botChestClickDelay());
                            state = State.FETCHING_GEAR;
                            stateTicks = 0;
                        },
                        () -> beginTravelTo(cfg, dest, flightState, arrivalState, fallbackWalkState)
                );
                return;
            }
        }

        if (cfg.botFetchTotems() && cfg.botTotemTargetCount() > 0 && !checkedTotemsThisLeg && isNearBaseStorage(cfg)) {
            checkedTotemsThisLeg = true;
            int haveTotems = BotInventoryHelper.countTotems(mc.player);
            if (haveTotems < cfg.botTotemTargetCount()) {
                int needTotems = cfg.botTotemTargetCount() - haveTotems;
                List<BlockPos> totemChests = StorageService.get().findBaseStorageChests(
                        mc, s -> s.is(net.minecraft.world.item.Items.TOTEM_OF_UNDYING), 128
                );
                if (!totemChests.isEmpty()) {
                    pendingFlightTarget = dest;
                    pendingFlightState = flightState;
                    pendingPostFlightState = arrivalState;
                    pendingFallbackWalkState = fallbackWalkState;
                    requestApproval(
                            BotApprovalManager.ActionType.TAKE_FROM_STORAGE,
                            Lang.s("bot.approval.take_totems", needTotems, totemChests.get(0).toShortString()),
                            totemChests.get(0).toShortString(),
                            () -> {
                                gearFetcher.start(
                                        totemChests,
                                        s -> s.is(net.minecraft.world.item.Items.TOTEM_OF_UNDYING),
                                        needTotems,
                                        cfg.botChestClickDelay()
                                );
                                state = State.FETCHING_GEAR;
                                stateTicks = 0;
                            },
                            () -> beginTravelTo(cfg, dest, flightState, arrivalState, fallbackWalkState)
                    );
                    return;
                } else if (haveTotems == 0) {
                    if (cfg.botAskIfNoTotems()) {
                        requestApproval(
                                BotApprovalManager.ActionType.PROCEED_WITHOUT_TOTEMS,
                                Lang.s("bot.approval.no_totems_proceed"),
                                Lang.s("bot.approval.no_totems_details"),
                                () -> beginTravelTo(cfg, dest, flightState, arrivalState, fallbackWalkState),
                                () -> stop(Lang.s("bot.msg.denied_stop", Lang.s("bot.approval.no_totems_proceed")))
                        );
                        return;
                    }
                    chat("§e[ChunkVault] " + Lang.s("bot.msg.no_totems_proceed"));
                }
            }
        }

        double minFlightDist = Math.min(80.0, Math.max(60.0, cfg.botElytraMinDist()));
        if (!cfg.botUseElytra() || distXZ < minFlightDist) {
            beginWalkWithApproval(dest, fallbackWalkState);
            return;
        }

        boolean hasElytra = BotInventoryHelper.hasUsableElytraInInventory(mc.player, cfg.botElytraMinDurability());
        int rockets = BotInventoryHelper.countSafeRockets(mc.player);

        if (!hasElytra && cfg.botFetchGearFromBase() && !fetchedElytraThisLeg && isNearBaseStorage(cfg)) {
            fetchedElytraThisLeg = true;
            List<BlockPos> chests = BotInventoryHelper.findBaseChestsContaining(
                    mc, s -> BotInventoryHelper.isHealthyElytra(s, cfg.botElytraMinDurability()), 128
            );
            if (!chests.isEmpty()) {
                pendingFlightTarget = dest;
                pendingFlightState = flightState;
                pendingPostFlightState = arrivalState;
                pendingFallbackWalkState = fallbackWalkState;
                requestApproval(
                        BotApprovalManager.ActionType.TAKE_FROM_STORAGE,
                        Lang.s("bot.approval.take_elytra", chests.get(0).toShortString()),
                        chests.get(0).toShortString(),
                        () -> {
                            gearFetcher.start(
                                    chests,
                                    s -> BotInventoryHelper.isHealthyElytra(s, cfg.botElytraMinDurability()),
                                    1,
                                    cfg.botChestClickDelay()
                            );
                            state = State.FETCHING_GEAR;
                            stateTicks = 0;
                        },
                        () -> beginWalkWithApproval(dest, fallbackWalkState)
                );
                return;
            }
        }

        if (hasElytra && rockets < cfg.botMinRockets() && cfg.botFetchGearFromBase()
                && !fetchedRocketsThisLeg && isNearBaseStorage(cfg)) {
            fetchedRocketsThisLeg = true;
            List<BlockPos> chests = BotInventoryHelper.findBaseChestsContaining(
                    mc, BotInventoryHelper::isSafeRocket, 128
            );
            if (!chests.isEmpty()) {
                int needed = Math.max(cfg.botMinRockets(), 32) - rockets;
                pendingFlightTarget = dest;
                pendingFlightState = flightState;
                pendingPostFlightState = arrivalState;
                pendingFallbackWalkState = fallbackWalkState;
                requestApproval(
                        BotApprovalManager.ActionType.TAKE_FROM_STORAGE,
                        Lang.s("bot.approval.take_rockets", chests.get(0).toShortString()),
                        chests.get(0).toShortString(),
                        () -> {
                            gearFetcher.start(chests, BotInventoryHelper::isSafeRocket, needed, cfg.botChestClickDelay());
                            state = State.FETCHING_GEAR;
                            stateTicks = 0;
                        },
                        () -> beginWalkWithApproval(dest, fallbackWalkState)
                );
                return;
            }
        }

        if (hasElytra && rockets < Math.max(cfg.botMinRockets(), 20) && FireworkCrafter.canCraft(mc.player)) {
            pendingFlightTarget = dest;
            pendingFlightState = flightState;
            pendingPostFlightState = arrivalState;
            pendingFallbackWalkState = fallbackWalkState;
            chat("§e[ChunkVault] " + Lang.s("autopilot.elytra.restock.crafting"));
            rocketCrafter.start(Math.max(cfg.botMinRockets(), 64));
            state = State.CRAFTING_ROCKETS;
            stateTicks = 0;
            return;
        }

        if (hasElytra && rockets >= cfg.botMinRockets()) {
            String details = "X:" + dest.getX() + " Z:" + dest.getZ() + " (~" + Math.round(distXZ) + "m)";
            requestApproval(
                    BotApprovalManager.ActionType.ELYTRA_FLIGHT,
                    Lang.s("bot.approval.fly", dest.getX() + ", " + dest.getZ()),
                    details,
                    () -> {
                        MaintenanceService.get().prepareForFlight(mc, cfg);
                        BaritoneBridge.stop();
                        if (ElytraAutopilot.get().startGoto(dest.getX(), null, dest.getZ(), true)) {
                            flightInitiatedByBot = true;
                            state = flightState;
                            stateTicks = 0;
                        } else {
                            beginWalkWithApproval(dest, fallbackWalkState);
                        }
                    },
                    () -> beginWalkWithApproval(dest, fallbackWalkState)
            );
            return;
        }

        beginWalkWithApproval(dest, fallbackWalkState);
    }

    private void beginWalkWithApproval(BlockPos dest, State walkState) {
        if (walkState != State.TRAVELING_TO_FOREST) {
            state = walkState;
            stateTicks = 0;
            return;
        }
        double distXZ = Math.hypot(mc.player.getX() - dest.getX(), mc.player.getZ() - dest.getZ());
        String details = "X:" + dest.getX() + " Z:" + dest.getZ() + " (~" + Math.round(distXZ) + "m)";
        requestApproval(
                BotApprovalManager.ActionType.WALK_TO_TARGET,
                Lang.s("bot.approval.walk", dest.getX() + ", " + dest.getZ()),
                details,
                () -> {
                    state = walkState;
                    stateTicks = 0;
                },
                () -> stop(Lang.s("bot.msg.denied_stop", Lang.s("bot.approval.walk", dest.getX() + ", " + dest.getZ())))
        );
    }

    private boolean isNearBaseStorage(ChunkVaultSettings cfg) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String curDim = mc.level.dimension().identifier().toString();
        if (base.isProtectedWithMargin(mc.player.blockPosition(), curDim, 128)) return true;
        if (curDim.equals(base.baseDimension)) {
            for (BlockPos p : base.gearChests) {
                if (mc.player.blockPosition().distSqr(p) <= 160 * 160) return true;
            }
            for (BlockPos p : base.depositChests) {
                if (mc.player.blockPosition().distSqr(p) <= 160 * 160) return true;
            }
            for (BlockPos p : base.bufferChests) {
                if (mc.player.blockPosition().distSqr(p) <= 160 * 160) return true;
            }
        }
        return false;
    }

    private void tickFetchingGear(ChunkVaultSettings cfg) {
        gearFetcher.tick();
        if (!gearFetcher.isFinished()) return;
        if (gearFetcher.getTakenCount() <= 0) {
            chat("§e[ChunkVault] " + Lang.s("bot.msg.gear_not_found"));
        }
        beginTravelTo(cfg, pendingFlightTarget, pendingFlightState, pendingPostFlightState, pendingFallbackWalkState);
    }

    private void tickCraftingRockets(ChunkVaultSettings cfg) {
        rocketCrafter.tick(mc, mc.player);
        if (!rocketCrafter.isFinished()) return;
        if (BotInventoryHelper.countSafeRockets(mc.player) >= cfg.botMinRockets()) {
            beginTravelTo(cfg, pendingFlightTarget, pendingFlightState, pendingPostFlightState, pendingFallbackWalkState);
        } else {
            beginWalkWithApproval(pendingFlightTarget,
                    pendingFallbackWalkState != null ? pendingFallbackWalkState : State.TRAVELING_TO_FOREST);
        }
    }

    private void tickFlying(ChunkVaultSettings cfg, State arrivalState, State fallbackWalkState) {
        if (stateTicks < 10) return;

        ElytraAutopilot ap = ElytraAutopilot.get();
        if (ap.state() == ElytraAutopilot.State.PAUSED_ALERT) {
            String reason = ap.alertReason() != null ? ap.alertReason() : "";
            ap.stop();
            flightInitiatedByBot = false;
            chat("§e[ChunkVault] " + Lang.s("bot.msg.fly_alert_fallback", reason));
            state = fallbackWalkState;
            stateTicks = 0;
            return;
        }

        if (!ap.isActive() && !mc.player.isFallFlying()) {
            flightInitiatedByBot = false;
            if (cfg.botSwapChestplateOnLand() && arrivalState == State.CHOPPING) {
                BotInventoryHelper.swapChestplateBack(mc);
            }
            if (arrivalState == State.CHOPPING) {
                BlockPos log = findNearestSafeLog(cfg);
                if (log != null) {
                    activeTargetLog = log;
                    enterChoppingWithApproval(cfg);
                } else {
                    state = State.TRAVELING_TO_FOREST;
                    stateTicks = 0;
                }
            } else {
                state = arrivalState;
                stateTicks = 0;
            }
        }
    }

    private void tickSearchingForest(ChunkVaultSettings cfg) {
        if ((needsInventoryCleanup(cfg) || needsPreDepartureCleanup(cfg)) && tryStartSmartCleanup(cfg)) {
            return;
        }
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        if (base.manualForestPos != null) {
            forestTarget = base.manualForestPos;
            BaseAreaStore.activeForestTarget = forestTarget;
            choppingApprovedForSpot = false;
            resetLegFlightFlags();
            beginTravelTo(cfg, forestTarget, State.FLYING_TO_FOREST, State.CHOPPING, State.TRAVELING_TO_FOREST);
            return;
        }

        String curDim = mc.level.dimension().identifier().toString();
        if (!"minecraft:overworld".equals(curDim)) {
            stop(Lang.s("bot.msg.overworld_only"));
            return;
        }

        if (searchFuture == null) {
            BlockPos nearby = findNearestSafeLog(cfg);
            if (nearby != null) {
                activeTargetLog = nearby;
                enterChoppingWithApproval(cfg);
                return;
            }

            OptionalLong seedOpt = cfg.effectiveBotSeed();
            if (cfg.botUseSeedSearch() && seedOpt.isPresent()) {
                chat("§b[ChunkVault] " + Lang.s("bot.msg.searching_biome", Lang.s(currentWood().langKey())));
                searchFuture = BotSeedOracle.get().findNearestOverworldBiomeAsync(
                        seedOpt.getAsLong(),
                        mc.player.blockPosition(),
                        currentWood().biomes(),
                        cfg.botSeedSearchRadius(),
                        32,
                        base.getZones(),
                        cfg.botBaseExcludeMargin(),
                        exhaustedSpots,
                        96
                );
            } else {
                stop(Lang.s("bot.msg.need_seed_or_forest"));
                return;
            }
        }

        if (searchFuture != null && searchFuture.isDone()) {
            try {
                Optional<BotSeedOracle.BiomeSearchResult> res = searchFuture.get();
                searchFuture = null;
                if (res.isPresent()) {
                    BotSeedOracle.BiomeSearchResult hit = res.get();
                    forestTarget = hit.pos();
                    BaseAreaStore.activeForestTarget = forestTarget;
                    lastTravelPos = mc.player.blockPosition();
                    stuckTravelTicks = 0;
                    choppingApprovedForSpot = false;
                    chat("§a[ChunkVault] " + Lang.s("bot.msg.found_biome",
                            hit.biome().identifier().getPath(), forestTarget.getX(), forestTarget.getZ(), Math.round(hit.distance())));
                    resetLegFlightFlags();
                    beginTravelTo(cfg, forestTarget, State.FLYING_TO_FOREST, State.CHOPPING, State.TRAVELING_TO_FOREST);
                } else {
                    stop(Lang.s("bot.msg.biome_not_found", cfg.botSeedSearchRadius()));
                }
            } catch (Exception e) {
                searchFuture = null;
                stop("Seed search error: " + e.getMessage());
            }
        }
    }

    private void tickTravelingToForest(ChunkVaultSettings cfg) {
        if (forestTarget == null) {
            state = State.SEARCHING_FOREST;
            stateTicks = 0;
            return;
        }
        if (!BaritoneBridge.isBusy()) {
            BaritoneBridge.gotoXZ(forestTarget.getX(), forestTarget.getZ());
        }

        travelScanTimer++;
        if (travelScanTimer >= 20) {
            travelScanTimer = 0;
            BlockPos log = findNearestSafeLog(cfg);
            if (log != null && !isNearExhaustedSpot(log, 64)) {
                BaritoneBridge.stop();
                activeTargetLog = log;
                enterChoppingWithApproval(cfg);
                return;
            }

            BlockPos cur = mc.player.blockPosition();
            if (lastTravelPos != null && cur.distSqr(lastTravelPos) < 4.0) {
                stuckTravelTicks += 20;
            } else {
                stuckTravelTicks = 0;
                lastTravelPos = cur;
            }
            if (stuckTravelTicks >= 400) {
                BaritoneBridge.stop();
                exhaustedSpots.add(forestTarget);
                forestTarget = null;
                BaseAreaStore.activeForestTarget = null;
                state = State.SEARCHING_FOREST;
                stateTicks = 0;
                return;
            }
        }

        double dx = mc.player.getX() - forestTarget.getX();
        double dz = mc.player.getZ() - forestTarget.getZ();
        if (dx * dx + dz * dz <= 256.0) {
            BaritoneBridge.stop();
            BlockPos log = findNearestSafeLog(cfg);
            if (log != null) {
                activeTargetLog = log;
                enterChoppingWithApproval(cfg);
            } else {
                exhaustedSpots.add(forestTarget);
                forestTarget = null;
                BaseAreaStore.activeForestTarget = null;
                state = State.SEARCHING_FOREST;
                stateTicks = 0;
            }
        }
    }

    private void enterChoppingWithApproval(ChunkVaultSettings cfg) {
        if (choppingApprovedForSpot) {
            MaintenanceService.get().prepareForGroundWork(mc, cfg);
            if (tripLogBaseline < 0 && mc.player != null) {
                tripLogBaseline = BotInventoryHelper.countMatchingItems(mc.player.getInventory(), this::isTargetLogStack);
            }
            baritoneMineIssued = false;
            baritoneMineIdleTicks = 0;
            state = State.CHOPPING;
            stateTicks = 0;
            return;
        }
        String details = Lang.s(currentWood().langKey())
                + (cfg.botTargetLogs() > 0 ? " (" + cfg.botTargetLogs() + ")" : "");
        String targetStr = activeTargetLog != null ? activeTargetLog.toShortString() : mc.player.blockPosition().toShortString();
        requestApproval(
                BotApprovalManager.ActionType.CHOP_WOOD,
                Lang.s("bot.approval.chop", targetStr),
                details,
                () -> {
                    MaintenanceService.get().prepareForGroundWork(mc, cfg);
                    if (tripLogBaseline < 0 && mc.player != null) {
                        tripLogBaseline = BotInventoryHelper.countMatchingItems(mc.player.getInventory(), this::isTargetLogStack);
                    }
                    baritoneMineIssued = false;
                    baritoneMineIdleTicks = 0;
                    choppingApprovedForSpot = true;
                    state = State.CHOPPING;
                    stateTicks = 0;
                },
                () -> stop(Lang.s("bot.msg.denied_stop", Lang.s("bot.approval.chop", targetStr)))
        );
    }

    public static int computeTotalCollectedLogs(int depositedTotal, int tripBaseline, int currentInvLogs) {
        return Math.max(0, depositedTotal) + Math.max(0, currentInvLogs - Math.max(0, tripBaseline));
    }

    private void tickChopping(ChunkVaultSettings cfg) {
        if (tripLogBaseline < 0 && mc.player != null) {
            tripLogBaseline = BotInventoryHelper.countMatchingItems(mc.player.getInventory(), this::isTargetLogStack);
        }
        if (mc.player != null) {
            int curInvLogs = BotInventoryHelper.countMatchingItems(mc.player.getInventory(), this::isTargetLogStack);
            choppedLogs = Math.max(choppedLogs, computeTotalCollectedLogs(depositedLogsTotal, tripLogBaseline, curInvLogs));
        }

        if (cfg.botTargetLogs() > 0 && choppedLogs >= cfg.botTargetLogs()) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            baritoneMineIssued = false;
            baritoneMineIdleTicks = 0;
            if (cfg.botCollectDrops() && findNearestPickableDrop(cfg, true) != null) {
                returnHomeAfterDrops = true;
                activeDropId = -1;
                dropApproachTicks = 0;
                dropUseBaritoneFallback = false;
                state = State.COLLECTING_DROPS;
                stateTicks = 0;
                return;
            }
            resetLegFlightFlags();
            enterReturnHomeWithApproval(cfg);
            return;
        }
        if (needsInventoryCleanupWhileChopping(cfg)) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            baritoneMineIssued = false;
            baritoneMineIdleTicks = 0;
            resetLegFlightFlags();
            tryStartSmartCleanup(cfg);
            return;
        }

        int axeSlot = BotInventoryHelper.findBestHealthyAxe(mc, cfg.botMinAxeDurability(), cfg.botAutoSwapAxe());
        if (axeSlot == -1) {
            chat("§e[ChunkVault] " + Lang.s("bot.msg.no_axe"));
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            baritoneMineIssued = false;
            baritoneMineIdleTicks = 0;
            resetLegFlightFlags();
            enterReturnHomeWithApproval(cfg);
            return;
        }

        String curDim = mc.level.dimension().identifier().toString();
        if (BaseAreaStore.isProtectedWithMargin(
                mc.player.blockPosition(), curDim, Math.max(8, cfg.botZoneSafetyBuffer() + 4))) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            baritoneMineIssued = false;
            baritoneMineIdleTicks = 0;
            exhaustedSpots.add(mc.player.blockPosition());
            choppingApprovedForSpot = false;
            if (cfg.botUseSeedSearch() && cfg.effectiveBotSeed().isPresent()) {
                forestTarget = null;
                BaseAreaStore.activeForestTarget = null;
                state = State.SEARCHING_FOREST;
                stateTicks = 0;
            } else {
                resetLegFlightFlags();
                enterReturnHomeWithApproval(cfg);
            }
            return;
        }

        if (!baritoneMineIssued) {
            BotDirectWalker.stop();
            BotBlockBreaker.stop(mc);
            if (axeSlot >= 0 && axeSlot < 9 && mc.player.getInventory().getSelectedSlot() != axeSlot) {
                mc.player.getInventory().setSelectedSlot(axeSlot);
            }
            Block[] targetBlocks = currentWood().logs().toArray(new Block[0]);
            if (BaritoneBridge.startMineBlocks(0, targetBlocks)) {
                baritoneMineIssued = true;
                baritoneMineIdleTicks = 0;
            } else {
                chat("§e[ChunkVault] " + Lang.s("bot.msg.no_baritone"));
                resetLegFlightFlags();
                enterReturnHomeWithApproval(cfg);
            }
            return;
        }

        if (BaritoneBridge.isMineActive() || BaritoneBridge.isBusy()) {
            baritoneMineIdleTicks = 0;
        } else {
            baritoneMineIdleTicks++;
            if (baritoneMineIdleTicks >= 40) {
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllMiningSettings();
                baritoneMineIssued = false;
                baritoneMineIdleTicks = 0;
                exhaustedSpots.add(mc.player.blockPosition());
                choppingApprovedForSpot = false;
                if (cfg.botCollectDrops() && findNearestPickableDrop(cfg, true) != null) {
                    returnHomeAfterDrops = false;
                    activeDropId = -1;
                    dropApproachTicks = 0;
                    dropUseBaritoneFallback = false;
                    state = State.COLLECTING_DROPS;
                    stateTicks = 0;
                    return;
                }
                if (cfg.botUseSeedSearch() && cfg.effectiveBotSeed().isPresent()) {
                    forestTarget = null;
                    BaseAreaStore.activeForestTarget = null;
                    state = State.SEARCHING_FOREST;
                    stateTicks = 0;
                } else {
                    resetLegFlightFlags();
                    enterReturnHomeWithApproval(cfg);
                }
            }
        }
    }

    private void tickPendingReplant(ChunkVaultSettings cfg) {
        replantTicks++;
        if (replantTicks > 20 || mc.level == null || mc.player == null) {
            pendingReplantSpot = null;
            return;
        }
        BlockState atSpot = mc.level.getBlockState(pendingReplantSpot);
        if (!atSpot.isAir() && !atSpot.canBeReplaced()) return;
        if (!isPlantableSoil(mc.level.getBlockState(pendingReplantSpot.below())) || isProtectedLog(cfg, pendingReplantSpot)) {
            pendingReplantSpot = null;
            return;
        }

        Item saplingItem = WoodType.saplingForLog(lastChoppedLogBlock);
        if (saplingItem == null) saplingItem = currentWood().defaultSapling();
        int saplingSlot = BotInventoryHelper.findItemInHotbarOrPull(mc, saplingItem);
        if (saplingSlot == -1) {
            pendingReplantSpot = null;
            return;
        }

        BlockPos soilPos = pendingReplantSpot.below();
        Vec3 hitVec = Vec3.atCenterOf(soilPos).add(0, 0.5, 0);
        int prevSlot = mc.player.getInventory().getSelectedSlot();
        BotInventoryHelper.lookAt(mc.player, hitVec);
        mc.player.getInventory().setSelectedSlot(saplingSlot);
        mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(hitVec, Direction.UP, soilPos, false));
        mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
        mc.player.getInventory().setSelectedSlot(prevSlot);
        pendingReplantSpot = null;
    }

    private void tickCollectingDrops(ChunkVaultSettings cfg) {
        if (ticksSinceLastLogBroken < 1000) {
            ticksSinceLastLogBroken++;
        }
        long now = System.currentTimeMillis();
        unreachableDrops.entrySet().removeIf(e -> e.getValue() <= now);

        ItemEntity drop = findNearestPickableDrop(cfg, true);
        if (drop == null && !returnHomeAfterDrops && (cfg.botReplantSaplings() || cfg.botDepositSaplings())) {
            drop = findNearestPickableDrop(cfg, false);
        }

        if (drop == null) {
            if (stateTicks < 14 && ticksSinceLastLogBroken <= 18) {
                BaritoneBridge.stop();
                return;
            }
            finishDropCollection(cfg);
            return;
        }
        if (stateTicks > 160) {
            finishDropCollection(cfg);
            return;
        }

        if (drop.getId() != activeDropId) {
            activeDropId = drop.getId();
            dropApproachTicks = 0;
            dropUseBaritoneFallback = false;
            BotDirectWalker.stop();
        }
        dropApproachTicks++;
        if (dropApproachTicks > 50) {
            unreachableDrops.put(drop.getId(), now + 15_000L);
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            activeDropId = -1;
            dropApproachTicks = 0;
            dropUseBaritoneFallback = false;
            return;
        }
        double dropHorizDist = Math.hypot(drop.getX() - mc.player.getX(), drop.getZ() - mc.player.getZ());
        if (dropHorizDist <= TravelService.DIRECT_WALK_MAX_DIST && !dropUseBaritoneFallback) {
            if (BaritoneBridge.isBusy()) BaritoneBridge.stop();
            BotDirectWalker.WalkResult wr = BotDirectWalker.walkToward(mc.player, mc.level, drop.position(), 0.55);
            if (wr == BotDirectWalker.WalkResult.STUCK) {
                dropUseBaritoneFallback = true;
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(drop.blockPosition(), 0);
            }
        } else {
            BotDirectWalker.stop();
            if (!BaritoneBridge.isBusy() && mc.player.distanceToSqr(drop) > 1.2) {
                BaritoneBridge.gotoNear(drop.blockPosition(), 0);
            }
        }
    }

    private void finishDropCollection(ChunkVaultSettings cfg) {
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        activeDropId = -1;
        dropApproachTicks = 0;
        dropUseBaritoneFallback = false;
        if (returnHomeAfterDrops) {
            returnHomeAfterDrops = false;
            resetLegFlightFlags();
            if (cfg.botTargetLogs() > 0 && choppedLogs >= cfg.botTargetLogs()) {
                enterReturnHomeWithApproval(cfg);
            } else if (!tryStartSmartCleanup(cfg)) {
                enterReturnHomeWithApproval(cfg);
            }
        } else {
            state = State.CHOPPING;
            stateTicks = 0;
        }
    }

    private void enterReturnHomeWithApproval(ChunkVaultSettings cfg) {
        List<BlockPos> chests = selectGathererDepositChests();
        if (chests.isEmpty()) {
            stop(Lang.s("bot.msg.done_no_chests", choppedLogs));
            return;
        }
        pendingHomeArrivalState = State.RETURNING_HOME;
        String chestCoord = chests.get(0).toShortString();
        String details = chestCoord + " (" + choppedLogs + ")";
        requestApproval(
                BotApprovalManager.ActionType.DEPOSIT_TO_CHEST,
                Lang.s("bot.approval.deposit", chestCoord),
                details,
                () -> {
                    state = State.RETURNING_HOME;
                    stateTicks = 0;
                },
                () -> stop(Lang.s("bot.msg.denied_stop", Lang.s("bot.approval.deposit", chestCoord)))
        );
    }

    private void tickReturningHome(ChunkVaultSettings cfg) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        List<BlockPos> chests = selectGathererDepositChests();
        if (chests.isEmpty()) {
            stop(Lang.s("bot.msg.done_no_chests", choppedLogs));
            return;
        }
        String curDim = mc.level.dimension().identifier().toString();
        if (!curDim.equals(base.baseDimension)) {
            stop(Lang.s("bot.msg.wrong_base_dim", base.baseDimension));
            return;
        }

        BlockPos homeChest = chests.get(0);
        pendingHomeArrivalState = State.RETURNING_HOME;
        if (!returnFlightAttempted
                && TravelService.chooseTravelMode(mc, cfg, homeChest, false) == TravelService.TravelMode.ELYTRA_FLIGHT) {
            returnFlightAttempted = true;
            String details = "X:" + homeChest.getX() + " Z:" + homeChest.getZ();
            requestApproval(
                    BotApprovalManager.ActionType.ELYTRA_FLIGHT,
                    Lang.s("bot.approval.fly_home", homeChest.getX() + ", " + homeChest.getZ()),
                    details,
                    () -> {
                        MaintenanceService.get().prepareForFlight(mc, cfg);
                        BaritoneBridge.stop();
                        if (ElytraAutopilot.get().startGoto(homeChest.getX(), null, homeChest.getZ(), true)) {
                            flightInitiatedByBot = true;
                            state = State.FLYING_HOME;
                            stateTicks = 0;
                        } else {
                            depositor.start(chests, s -> shouldDepositStack(cfg, s), cfg.botChestClickDelay());
                            state = State.DEPOSITING;
                            stateTicks = 0;
                        }
                    },
                    () -> {
                        depositor.start(chests, s -> shouldDepositStack(cfg, s), cfg.botChestClickDelay());
                        state = State.DEPOSITING;
                        stateTicks = 0;
                    }
            );
            return;
        }

        depositor.start(chests, s -> shouldDepositStack(cfg, s), cfg.botChestClickDelay());
        state = State.DEPOSITING;
        stateTicks = 0;
    }

    private void tickDepositing(ChunkVaultSettings cfg) {
        BotChestDepositor.State ds = depositor.tick();
        if (ds == BotChestDepositor.State.DONE) {
            depositedLogsTotal = choppedLogs;
            tripLogBaseline = -1;
            chat("§a[ChunkVault] " + Lang.s("bot.msg.deposited", choppedLogs));
            if (cfg.botTargetLogs() > 0 && choppedLogs >= cfg.botTargetLogs()) {
                stop(Lang.s("bot.msg.target_reached", cfg.botTargetLogs()));
                return;
            }
            if (BotInventoryHelper.findBestHealthyAxe(mc, cfg.botMinAxeDurability(), cfg.botAutoSwapAxe()) == -1) {
                stop(Lang.s("bot.msg.no_axe_stop"));
                return;
            }
            if ((needsInventoryCleanup(cfg) || needsPreDepartureCleanup(cfg)) && tryStartSmartCleanup(cfg)) {
                return;
            }
            BlockPos target = forestTarget != null ? forestTarget : BaseAreaStore.state().manualForestPos;
            if (target != null) {
                resetLegFlightFlags();
                beginTravelTo(cfg, target, State.FLYING_TO_FOREST, State.CHOPPING, State.TRAVELING_TO_FOREST);
            } else {
                state = State.SEARCHING_FOREST;
                stateTicks = 0;
            }
        } else if (ds == BotChestDepositor.State.ALL_FULL) {
            stop(Lang.s("bot.msg.chests_full"));
        } else if (ds == BotChestDepositor.State.FAILED) {
            blacklistChests(depositor.getFailedChests());
            stop(Lang.s("bot.msg.deposit_failed"));
        }
    }

    private void tickStashingBuffer(ChunkVaultSettings cfg) {
        BotChestDepositor.State ds = depositor.tick();
        if (!depositor.isFinished()) return;

        bufferCleanupAttempted = true;
        pendingHomeArrivalState = State.RETURNING_HOME;
        if (ds == BotChestDepositor.State.ALL_FULL || ds == BotChestDepositor.State.FAILED) {
            blacklistChests(depositor.getFailedChests());
            if ("AUTO".equals(cfg.botSmartCleanupMode())
                    && BotInventoryHelper.hasStorableClutterInMainInv(mc.player)
                    && BotInventoryHelper.findBufferShulkerSlot(mc.player) >= 0
                    && BotInventoryHelper.findAnyPickaxeSlot(mc.player) >= 0) {
                shulkerStasher.start(cfg.botChestClickDelay());
                state = State.STASHING_SHULKER;
                stateTicks = 0;
                return;
            }
            stop(Lang.s(ds == BotChestDepositor.State.ALL_FULL ? "bot.msg.chests_full" : "bot.msg.deposit_failed"));
            return;
        }
        if (needsInventoryCleanup(cfg)) {
            stop(Lang.s("bot.msg.inv_still_full",
                    BotInventoryHelper.countFreeMainSlots(mc.player.getInventory()), cfg.botMinFreeSlots()));
            return;
        }
        chat("§a[ChunkVault] " + Lang.s("bot.msg.buffer_stashed",
                BotInventoryHelper.countFreeMainSlots(mc.player.getInventory())));
        BlockPos target = forestTarget != null ? forestTarget : BaseAreaStore.state().manualForestPos;
        if (target != null) {
            resetLegFlightFlags();
            beginTravelTo(cfg, target, State.FLYING_TO_FOREST, State.CHOPPING, State.TRAVELING_TO_FOREST);
        } else {
            state = State.SEARCHING_FOREST;
            stateTicks = 0;
        }
    }

    private void tickStashingShulker(ChunkVaultSettings cfg) {
        BotShulkerStasher.State ss = shulkerStasher.tick();
        if (!shulkerStasher.isFinished()) return;

        bufferCleanupAttempted = true;
        if (ss == BotShulkerStasher.State.FAILED) {
            stop(Lang.s("bot.msg.shulker_stash_failed"));
            return;
        }
        if (needsInventoryCleanup(cfg)) {
            stop(Lang.s("bot.msg.inv_still_full",
                    BotInventoryHelper.countFreeMainSlots(mc.player.getInventory()), cfg.botMinFreeSlots()));
            return;
        }
        chat("§a[ChunkVault] " + Lang.s("bot.msg.buffer_stashed",
                BotInventoryHelper.countFreeMainSlots(mc.player.getInventory())));
        BlockPos target = forestTarget != null ? forestTarget : BaseAreaStore.state().manualForestPos;
        if (target != null) {
            resetLegFlightFlags();
            beginTravelTo(cfg, target, State.FLYING_TO_FOREST, State.CHOPPING, State.TRAVELING_TO_FOREST);
        } else {
            state = State.SEARCHING_FOREST;
            stateTicks = 0;
        }
    }

    public static boolean shouldStopChoppingForInventory(
            int freeSlots,
            int minFreeSlots,
            int partialTargetLogRoom,
            int currentTargetLogsInInv,
            int targetLogsGoal
    ) {
        if (freeSlots <= 0 && partialTargetLogRoom <= 0) {
            return true;
        }
        if (partialTargetLogRoom >= 12 && freeSlots >= 1) {
            return false;
        }
        if (targetLogsGoal > 0
                && currentTargetLogsInInv < targetLogsGoal
                && (targetLogsGoal - currentTargetLogsInInv) <= partialTargetLogRoom
                && freeSlots >= 1) {
            return false;
        }
        return freeSlots <= Math.max(0, minFreeSlots) && partialTargetLogRoom < 12;
    }

    public static boolean isColumnHeightValid(int blocksAboveSolidGround, int maxChopHeight) {
        return blocksAboveSolidGround >= 1 && blocksAboveSolidGround <= Math.max(1, maxChopHeight);
    }

    private boolean isTargetLogStack(ItemStack s) {
        if (s == null || s.isEmpty()) return false;
        if (s.getItem() instanceof BlockItem bi) {
            return currentWood().matchesLog(bi.getBlock());
        }
        return s.is(ItemTags.LOGS);
    }

    private boolean needsInventoryCleanup(ChunkVaultSettings cfg) {
        if (mc.player == null) return false;
        if (BotInventoryHelper.countFreeMainSlots(mc.player.getInventory()) > cfg.botMinFreeSlots()) {
            return false;
        }
        tryDropMiningJunkInPlace(cfg);
        return BotInventoryHelper.countFreeMainSlots(mc.player.getInventory()) <= cfg.botMinFreeSlots();
    }

    private boolean needsInventoryCleanupWhileChopping(ChunkVaultSettings cfg) {
        if (mc.player == null) return false;
        var inv = mc.player.getInventory();
        int freeSlots = BotInventoryHelper.countFreeMainSlots(inv);
        if (freeSlots <= cfg.botMinFreeSlots()) {
            tryDropMiningJunkInPlace(cfg);
            freeSlots = BotInventoryHelper.countFreeMainSlots(inv);
        }
        int partialRoom = BotInventoryHelper.countPartialStackRoom(inv, this::isTargetLogStack);
        int currentLogs = BotInventoryHelper.countMatchingItems(inv, this::isTargetLogStack);
        return shouldStopChoppingForInventory(
                freeSlots, cfg.botMinFreeSlots(), partialRoom, currentLogs, cfg.botTargetLogs()
        );
    }

    private void tryDropMiningJunkInPlace(ChunkVaultSettings cfg) {
        if (mc.player == null || mc.level == null) return;
        String curDim = mc.level.dimension().identifier().toString();
        if (BaseAreaStore.state().isInsideAnyBase(mc.player.blockPosition(), curDim)) return;
        for (int i = 0; i < 3; i++) {
            if (BotInventoryHelper.countFreeMainSlots(mc.player.getInventory()) > cfg.botMinFreeSlots() + 1) {
                break;
            }
            int junkSlot = BotInventoryHelper.findBestJunkSlotToDrop(mc.player.getInventory(), Set.of());
            if (junkSlot < 0 || !BotInventoryHelper.dropSlotStackAway(mc, junkSlot)) {
                break;
            }
        }
    }

    private boolean needsPreDepartureCleanup(ChunkVaultSettings cfg) {
        return mc.player != null
                && BotInventoryHelper.countFreeMainSlots(mc.player.getInventory()) <= cfg.botMinFreeSlots() + 2
                && BotInventoryHelper.hasStorableClutterInMainInv(mc.player)
                && !"OFF".equals(cfg.botSmartCleanupMode())
                && !bufferCleanupAttempted;
    }

    private int countDepositableLogs(ChunkVaultSettings cfg) {
        if (mc.player == null) return 0;
        var inv = mc.player.getInventory();
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && shouldDepositStack(cfg, s)) {
                total += s.getCount();
            }
        }
        return total;
    }

    private void blacklistChests(Collection<BlockPos> failed) {
        if (failed == null || failed.isEmpty()) return;
        long until = System.currentTimeMillis() + 300_000L;
        for (BlockPos pos : failed) {
            if (pos != null) unreachableChests.put(pos.immutable(), until);
        }
    }

    public static List<BlockPos> prioritizeBufferThenDeposit(List<BlockPos> bufferChests, List<BlockPos> depositChests) {
        LinkedHashSet<BlockPos> ordered = new LinkedHashSet<>();
        if (bufferChests != null) {
            for (BlockPos p : bufferChests) {
                if (p != null) ordered.add(p.immutable());
            }
        }
        if (depositChests != null) {
            for (BlockPos p : depositChests) {
                if (p != null) ordered.add(p.immutable());
            }
        }
        return new ArrayList<>(ordered);
    }

    private List<BlockPos> selectGathererDepositChests() {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        List<BlockPos> buffers = selectCandidateChests(base.bufferChests, true);
        List<BlockPos> deposits = selectCandidateChests(base.depositChests, false);
        return prioritizeBufferThenDeposit(buffers, deposits);
    }

    private List<BlockPos> selectCandidateChests(List<BlockPos> raw, boolean explicitBuffer) {
        if (raw == null || raw.isEmpty() || mc.player == null || mc.level == null) return List.of();
        long now = System.currentTimeMillis();
        unreachableChests.entrySet().removeIf(e -> e.getValue() <= now);

        String curDim = mc.level.dimension().identifier().toString();
        Set<BlockPos> openedChests = new HashSet<>();
        try {
            for (ContainerDatabase.ContainerEntry entry : ContainerDatabase.inDimension(curDim)) {
                if (entry.opened() && entry.pos() != null) {
                    openedChests.add(entry.pos());
                }
            }
        } catch (Throwable ignored) {
        }

        BaseAreaStore.BaseState base = BaseAreaStore.state();
        List<BlockPos> coreAnchors = new ArrayList<>();
        if (curDim.equals(base.baseDimension)) {
            if (base.manualBedPos != null) coreAnchors.add(base.manualBedPos);
            coreAnchors.addAll(base.beds);
            coreAnchors.addAll(base.craftingTables);
            coreAnchors.addAll(base.furnaces);
            coreAnchors.addAll(base.enderChests);
        }
        if (coreAnchors.isEmpty()) {
            BaseAreaStore.BaseZone smallest = null;
            long bestArea = Long.MAX_VALUE;
            for (BaseAreaStore.BaseZone z : base.zonesForDimension(curDim)) {
                if (!z.enabled()) continue;
                long area = (long) (z.maxX() - z.minX() + 1) * (z.maxZ() - z.minZ() + 1);
                if (area < bestArea) {
                    bestArea = area;
                    smallest = z;
                }
            }
            if (smallest != null) {
                coreAnchors.add(new BlockPos((smallest.minX() + smallest.maxX()) / 2, 64, (smallest.minZ() + smallest.maxZ()) / 2));
            }
        }

        List<BlockPos> loadedFiltered = new ArrayList<>(raw.size());
        for (BlockPos p : raw) {
            if (p != null && BotInventoryHelper.isValidLoadedContainer(mc.level, p)) {
                loadedFiltered.add(p);
            }
        }
        return rankChestsForBase(
                loadedFiltered,
                mc.player.blockPosition(),
                openedChests,
                coreAnchors,
                unreachableChests.keySet(),
                explicitBuffer,
                12
        );
    }

    public static List<BlockPos> rankChestsForBase(
            List<BlockPos> candidates,
            BlockPos playerPos,
            Set<BlockPos> openedChests,
            List<BlockPos> coreAnchors,
            Set<BlockPos> blacklisted,
            boolean explicitBuffer,
            int maxClusterSize
    ) {
        if (candidates == null || candidates.isEmpty()) return List.of();
        Set<BlockPos> black = blacklisted != null ? blacklisted : Set.of();
        Set<BlockPos> opened = openedChests != null ? openedChests : Set.of();
        List<BlockPos> anchors = coreAnchors != null ? coreAnchors : List.of();

        List<BlockPos> usable = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        for (BlockPos p : candidates) {
            if (p != null && !black.contains(p) && seen.add(p)) {
                usable.add(p);
            }
        }
        if (usable.isEmpty()) return List.of();

        List<BlockPos> picked;
        if (explicitBuffer) {
            picked = usable;
        } else {
            List<BlockPos> t1 = new ArrayList<>();
            List<BlockPos> t2 = new ArrayList<>();
            List<BlockPos> t3 = new ArrayList<>();
            List<BlockPos> t4 = new ArrayList<>();
            for (BlockPos p : usable) {
                boolean isOpened = opened.contains(p);
                boolean surface = p.getY() >= 50;
                boolean nearCore = isNearAnyAnchorXZ(p, anchors, 128);
                if (surface && isOpened && (anchors.isEmpty() || nearCore)) {
                    t1.add(p);
                } else if (surface && !anchors.isEmpty() && nearCore) {
                    t2.add(p);
                } else if (surface && isOpened) {
                    t3.add(p);
                } else if (surface) {
                    t4.add(p);
                }
            }
            if (!t1.isEmpty()) picked = t1;
            else if (!t2.isEmpty()) picked = t2;
            else if (!t3.isEmpty()) picked = t3;
            else if (!t4.isEmpty()) picked = t4;
            else picked = usable;
        }

        if (playerPos != null) {
            picked.sort(Comparator.comparingDouble(pos -> pos.distSqr(playerPos)));
        }
        BlockPos anchor = picked.get(0);
        int limit = Math.max(1, maxClusterSize);
        List<BlockPos> cluster = new ArrayList<>(Math.min(limit, picked.size()));
        for (BlockPos p : picked) {
            long dx = (long) p.getX() - anchor.getX();
            long dz = (long) p.getZ() - anchor.getZ();
            if (dx * dx + dz * dz <= 48L * 48L && Math.abs(p.getY() - anchor.getY()) <= 16) {
                cluster.add(p);
                if (cluster.size() >= limit) break;
            }
        }
        return cluster;
    }

    private static boolean isNearAnyAnchorXZ(BlockPos pos, List<BlockPos> anchors, int radius) {
        if (anchors == null || anchors.isEmpty()) return false;
        long rSq = (long) radius * radius;
        for (BlockPos a : anchors) {
            if (a == null) continue;
            long dx = (long) pos.getX() - a.getX();
            long dz = (long) pos.getZ() - a.getZ();
            if (dx * dx + dz * dz <= rSq) return true;
        }
        return false;
    }

    private boolean tryStartSmartCleanup(ChunkVaultSettings cfg) {
        if (!needsInventoryCleanup(cfg) && !needsPreDepartureCleanup(cfg)) return false;
        int depositableLogs = countDepositableLogs(cfg);
        boolean hasClutter = BotInventoryHelper.hasStorableClutterInMainInv(mc.player);
        String mode = cfg.botSmartCleanupMode();
        if (depositableLogs >= 32 || (depositableLogs > 0 && (!hasClutter || "OFF".equals(mode) || bufferCleanupAttempted))) {
            resetLegFlightFlags();
            enterReturnHomeWithApproval(cfg);
            return true;
        }
        if ("OFF".equals(mode) || bufferCleanupAttempted || !hasClutter) {
            stop(Lang.s("bot.msg.inv_still_full",
                    BotInventoryHelper.countFreeMainSlots(mc.player.getInventory()), cfg.botMinFreeSlots()));
            return true;
        }

        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String curDim = mc.level.dimension().identifier().toString();
        boolean inBaseDim = curDim.equals(base.baseDimension);
        List<BlockPos> explicitBuffers = inBaseDim ? selectCandidateChests(base.bufferChests, true) : List.of();
        List<BlockPos> fallbackBuffers = (explicitBuffers.isEmpty() && inBaseDim)
                ? selectCandidateChests(base.depositChests, false)
                : List.of();
        List<BlockPos> bufferTargets = !explicitBuffers.isEmpty() ? explicitBuffers : fallbackBuffers;

        boolean shulkerAvail = ("AUTO".equals(mode) || "SHULKER".equals(mode))
                && BotInventoryHelper.findBufferShulkerSlot(mc.player) >= 0
                && BotInventoryHelper.findAnyPickaxeSlot(mc.player) >= 0;

        if ("SHULKER".equals(mode)) {
            if (shulkerAvail) {
                requestShulkerStashApproval();
                return true;
            }
            stop(Lang.s("bot.msg.inv_full_no_buffer", BotInventoryHelper.countFreeMainSlots(mc.player.getInventory())));
            return true;
        }

        if ("AUTO".equals(mode)) {
            if (!explicitBuffers.isEmpty()) {
                BlockPos firstChest = explicitBuffers.get(0);
                double distXZ = Math.hypot(mc.player.getX() - firstChest.getX(), mc.player.getZ() - firstChest.getZ());
                if (distXZ < cfg.botElytraMinDist() || !shulkerAvail) {
                    requestBufferChestStashApproval(cfg, explicitBuffers);
                    return true;
                }
            }
            if (shulkerAvail) {
                requestShulkerStashApproval();
                return true;
            }
            if (!explicitBuffers.isEmpty()) {
                requestBufferChestStashApproval(cfg, explicitBuffers);
                return true;
            }
            if (!fallbackBuffers.isEmpty()) {
                requestBufferChestStashApproval(cfg, fallbackBuffers);
                return true;
            }
            stop(Lang.s("bot.msg.inv_full_no_buffer", BotInventoryHelper.countFreeMainSlots(mc.player.getInventory())));
            return true;
        }

        if ("BASE_CHEST".equals(mode) && !bufferTargets.isEmpty()) {
            requestBufferChestStashApproval(cfg, bufferTargets);
            return true;
        }

        stop(Lang.s("bot.msg.inv_full_no_buffer", BotInventoryHelper.countFreeMainSlots(mc.player.getInventory())));
        return true;
    }

    private void requestShulkerStashApproval() {
        String spotStr = mc.player.blockPosition().toShortString();
        requestApproval(
                BotApprovalManager.ActionType.DEPOSIT_TO_CHEST,
                Lang.s("bot.approval.stash_shulker", spotStr),
                spotStr,
                () -> {
                    shulkerStasher.start(ChunkVaultSettings.get().botChestClickDelay());
                    state = State.STASHING_SHULKER;
                    stateTicks = 0;
                },
                () -> stop(Lang.s("bot.msg.denied_stop", Lang.s("bot.approval.stash_shulker", spotStr)))
        );
    }

    private void requestBufferChestStashApproval(ChunkVaultSettings cfg, List<BlockPos> bufferTargets) {
        BlockPos firstChest = bufferTargets.get(0);
        double distXZ = Math.hypot(mc.player.getX() - firstChest.getX(), mc.player.getZ() - firstChest.getZ());
        requestApproval(
                BotApprovalManager.ActionType.DEPOSIT_TO_CHEST,
                Lang.s("bot.approval.stash_buffer", firstChest.toShortString()),
                firstChest.toShortString(),
                () -> {
                    depositor.start(bufferTargets, s -> !BotInventoryHelper.isEssentialBotItem(s),
                            cfg.botChestClickDelay(), true);
                    pendingHomeArrivalState = State.STASHING_BUFFER;
                    if (TravelService.chooseTravelMode(mc, cfg, firstChest, false) == TravelService.TravelMode.ELYTRA_FLIGHT) {
                        MaintenanceService.get().prepareForFlight(mc, cfg);
                        BaritoneBridge.stop();
                        if (ElytraAutopilot.get().startGoto(firstChest.getX(), null, firstChest.getZ(), true)) {
                            flightInitiatedByBot = true;
                            state = State.FLYING_HOME;
                            stateTicks = 0;
                            return;
                        }
                    }
                    state = State.STASHING_BUFFER;
                    stateTicks = 0;
                },
                () -> stop(Lang.s("bot.msg.denied_stop", Lang.s("bot.approval.stash_buffer", firstChest.toShortString())))
        );
    }

    private void tickSleeping(ChunkVaultSettings cfg) {
        BlockPos bed = BotSafety.effectiveBedPos();
        if (bed == null || !mc.level.isDarkOutside()) {
            BaritoneBridge.stop();
            state = stateBeforeSleep != State.SLEEPING ? stateBeforeSleep : State.SEARCHING_FOREST;
            stateTicks = 0;
            return;
        }
        if (mc.player.isSleeping()) {
            sleepingConfirmed = true;
            BaritoneBridge.stop();
            return;
        }
        if (sleepingConfirmed) {
            state = stateBeforeSleep != State.SLEEPING ? stateBeforeSleep : State.SEARCHING_FOREST;
            stateTicks = 0;
            return;
        }

        if (mc.player.distanceToSqr(Vec3.atCenterOf(bed)) > 9.0) {
            if (!BaritoneBridge.isBusy()) BaritoneBridge.gotoNear(bed, 2);
            if (stateTicks > 2400) {
                BaritoneBridge.stop();
                state = stateBeforeSleep != State.SLEEPING ? stateBeforeSleep : State.SEARCHING_FOREST;
                stateTicks = 0;
            }
            return;
        }

        BaritoneBridge.stop();
        if (stateTicks % 20 == 1) {
            Vec3 center = Vec3.atCenterOf(bed);
            BotInventoryHelper.lookAt(mc.player, center);
            mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                    new BlockHitResult(center, Direction.UP, bed, false));
        }

        if (stateTicks > 2600) {
            state = stateBeforeSleep != State.SLEEPING ? stateBeforeSleep : State.SEARCHING_FOREST;
            stateTicks = 0;
        }
    }

    private WoodType currentWood() {
        return WoodType.byName(ChunkVaultSettings.get().botWoodType());
    }

    private boolean shouldDepositStack(ChunkVaultSettings cfg, ItemStack stack) {
        return isLootDepositable(stack, currentWood(), cfg.botDepositSaplings());
    }

    public static boolean isLootDepositable(ItemStack stack, WoodType wood, boolean depositSaplings) {
        if (stack == null || stack.isEmpty()) return false;
        if (stack.is(net.minecraft.world.item.Items.ELYTRA) || BotInventoryHelper.isChestplate(stack)) {
            return false;
        }
        if (stack.is(ItemTags.LOGS)) return true;
        if (stack.getItem() instanceof BlockItem bi && (wood == null ? WoodType.ANY : wood).matchesLog(bi.getBlock())) {
            return true;
        }
        return depositSaplings && stack.is(ItemTags.SAPLINGS);
    }

    private BlockPos findReachableStandPosForLog(BlockPos logPos, double maxReach) {
        if (logPos == null || mc.level == null || mc.player == null) return null;
        if (BotBlockBreaker.isWithinReach(mc.player, logPos, maxReach)) {
            return mc.player.blockPosition();
        }
        BlockPos playerPos = mc.player.blockPosition();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                int x = logPos.getX() + dx;
                int z = logPos.getZ() + dz;
                if (!mc.level.hasChunkAt(m.set(x, logPos.getY(), z))) continue;
                for (int y = Math.max(mc.level.getMinY() + 1, logPos.getY() - 5);
                     y <= Math.min(mc.level.getMaxY() - 2, logPos.getY() + 1); y++) {
                    BlockPos stand = new BlockPos(x, y, z);
                    if (!BotBlockBreaker.canReachFromStandPos(stand, logPos, maxReach)) continue;
                    BlockPos below = stand.below();
                    if (!LocalPathfinder.isSafeSolidFloor(mc.level, below)) {
                        continue;
                    }
                    if (!LocalPathfinder.isSafePassable(mc.level, stand)
                            || !LocalPathfinder.isSafePassable(mc.level, stand.above())) {
                        continue;
                    }
                    double score = stand.distSqr(playerPos) + stand.distSqr(logPos) * 0.25;
                    if (score < bestScore) {
                        bestScore = score;
                        best = stand;
                    }
                }
            }
        }
        return best;
    }

    private BlockPos findNextLogInActiveTree(ChunkVaultSettings cfg) {
        if (activeTreeAnchor == null || mc.player == null || mc.level == null) return null;
        int minY = Math.max(mc.level.getMinY(), activeTreeAnchor.getY() - 1);
        int maxY = Math.min(mc.level.getMaxY() - 1, activeTreeAnchor.getY() + cfg.botMaxChopHeight());
        BlockPos playerPos = mc.player.blockPosition();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int x = activeTreeAnchor.getX() + dx;
                int z = activeTreeAnchor.getZ() + dz;
                if (!mc.level.hasChunkAt(m.set(x, activeTreeAnchor.getY(), z))) continue;
                for (int y = minY; y <= maxY; y++) {
                    m.set(x, y, z);
                    BlockState st = mc.level.getBlockState(m);
                    if (!isTargetLog(st.getBlock())) continue;
                    BlockPos imm = m.immutable();
                    if (unreachableLogs.containsKey(imm)) continue;
                    if (isProtectedLog(cfg, imm)) continue;
                    if (isTooHighAboveSoil(cfg, imm)) continue;
                    if (findReachableStandPosForLog(imm, 4.4) == null) continue;
                    double score = (double) (y - activeTreeAnchor.getY()) * 100.0 + imm.distSqr(playerPos);
                    if (score < bestScore) {
                        bestScore = score;
                        best = imm;
                    }
                }
            }
        }
        return best;
    }

    private BlockPos findTrunkStandPos(BlockPos logPos) {
        if (logPos == null || mc.level == null) return logPos;
        int maxDown = Math.max(6, ChunkVaultSettings.get().botMaxChopHeight() + 2);
        BlockPos.MutableBlockPos m = logPos.mutable();
        for (int i = 1; i <= maxDown; i++) {
            m.setY(logPos.getY() - i);
            BlockState below = mc.level.getBlockState(m);
            if (!isTargetLog(below.getBlock())
                    && !below.isAir()
                    && !below.canBeReplaced()
                    && !below.is(BlockTags.LEAVES)
                    && (below.isSolid() || isPlantableSoil(below))) {
                return new BlockPos(logPos.getX(), logPos.getY() - i + 1, logPos.getZ());
            }
        }
        return logPos;
    }

    private BlockPos findNearestSafeLog(ChunkVaultSettings cfg) {
        long now = System.currentTimeMillis();
        unreachableLogs.entrySet().removeIf(e -> e.getValue() <= now);

        BlockPos playerPos = mc.player.blockPosition();
        int r = cfg.botScanRadius();
        int minY = Math.max(mc.level.getMinY(), playerPos.getY() - 12);
        int maxY = Math.min(mc.level.getMaxY() - 1, playerPos.getY() + cfg.botMaxChopHeight() + 8);
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int x = playerPos.getX() + dx;
                int z = playerPos.getZ() + dz;
                if (!mc.level.hasChunkAt(m.set(x, playerPos.getY(), z))) continue;
                int lowestColY = Integer.MIN_VALUE;
                for (int y = minY; y <= maxY; y++) {
                    m.set(x, y, z);
                    BlockState st = mc.level.getBlockState(m);
                    if (!isTargetLog(st.getBlock())) continue;
                    BlockPos imm = m.immutable();
                    if (unreachableLogs.containsKey(imm)) continue;
                    if (isProtectedLog(cfg, imm)) continue;
                    if (isTooHighAboveSoil(cfg, imm)) continue;
                    if (lowestColY == Integer.MIN_VALUE) {
                        lowestColY = y;
                    } else if (y - playerPos.getY() > 5) {
                        continue;
                    }
                    double score = (double) dx * dx + (double) dz * dz + Math.max(0, y - playerPos.getY()) * 24.0;
                    if (score < bestScore) {
                        bestScore = score;
                        best = imm;
                    }
                }
            }
        }
        return best;
    }

    private boolean isTooHighAboveSoil(ChunkVaultSettings cfg, BlockPos logPos) {
        int limit = cfg.botMaxChopHeight();
        BlockPos.MutableBlockPos m = logPos.mutable();
        for (int i = 1; i <= limit; i++) {
            m.setY(logPos.getY() - i);
            BlockState below = mc.level.getBlockState(m);
            if (isTargetLog(below.getBlock()) || below.isAir() || below.canBeReplaced() || below.is(BlockTags.LEAVES)) {
                continue;
            }
            if (below.isSolid() || isPlantableSoil(below)) {
                return !isColumnHeightValid(i, limit);
            }
            return true;
        }
        return true;
    }

    private boolean isTargetLog(Block block) {
        return currentWood().matchesLog(block);
    }

    private boolean isProtectedLog(ChunkVaultSettings cfg, BlockPos pos) {
        String dim = mc.level.dimension().identifier().toString();
        return BaseAreaStore.isProtectedWithMargin(pos, dim, cfg.botZoneSafetyBuffer());
    }

    private static boolean isPlantableSoil(BlockState state) {
        return state.is(Blocks.DIRT)
                || state.is(Blocks.GRASS_BLOCK)
                || state.is(Blocks.PODZOL)
                || state.is(Blocks.COARSE_DIRT)
                || state.is(Blocks.ROOTED_DIRT)
                || state.is(Blocks.MOSS_BLOCK)
                || state.is(Blocks.MUD)
                || state.is(Blocks.PALE_MOSS_BLOCK);
    }

    private ItemEntity findNearestPickableDrop(ChunkVaultSettings cfg, boolean logsOnly) {
        if (mc.player == null || mc.level == null) return null;
        AABB box = mc.player.getBoundingBox().inflate(12.0, 8.0, 12.0);
        List<ItemEntity> items = mc.level.getEntitiesOfClass(ItemEntity.class, box, e -> {
            if (!e.isAlive() || e.getItem().isEmpty()) return false;
            if (unreachableDrops.containsKey(e.getId())) return false;
            ItemStack s = e.getItem();
            boolean wantedType = s.is(ItemTags.LOGS) || (!logsOnly && s.is(ItemTags.SAPLINGS));
            return wantedType && BotInventoryHelper.canFitItemStack(mc.player.getInventory(), s);
        });
        ItemEntity nearest = null;
        double bestDistSq = Double.MAX_VALUE;
        for (ItemEntity e : items) {
            double d = mc.player.distanceToSqr(e);
            if (d < bestDistSq) {
                bestDistSq = d;
                nearest = e;
            }
        }
        return nearest;
    }

    private void blacklistLog(BlockPos pos) {
        if (pos != null) unreachableLogs.put(pos.immutable(), System.currentTimeMillis() + 60_000L);
    }

    private boolean isNearExhaustedSpot(BlockPos pos, int radius) {
        long rSq = (long) radius * radius;
        for (BlockPos spot : exhaustedSpots) {
            long dx = (long) pos.getX() - spot.getX();
            long dz = (long) pos.getZ() - spot.getZ();
            if (dx * dx + dz * dz <= rSq) return true;
        }
        return false;
    }

    private void cancelSearchFuture() {
        if (searchFuture != null) {
            searchFuture.cancel(true);
            searchFuture = null;
        }
    }

    private void disconnectAndStop(String reason) {
        if (mc.getConnection() != null && mc.getConnection().getConnection() != null) {
            mc.getConnection().getConnection().disconnect(Component.literal(reason));
        }
        onDisconnect();
    }

    private void chat(String msg) {
        if (mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }
}

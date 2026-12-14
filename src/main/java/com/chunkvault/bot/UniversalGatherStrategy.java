package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.BaritoneBridge;
import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Universal {@link GatherStrategy} for any vanilla block or item (single or multi-item batch):
 * builds a unified dependency plan via {@link ResourcePlanner} (base storage fetch ->
 * raw mining -> furnace/blast-furnace smelting -> workstation placement -> 2x2/3x3 crafting ->
 * smithing -> base deposit / shulker stash fallback).
 */
public final class UniversalGatherStrategy implements GatherStrategy {

    private enum Phase {
        IDLE,
        WAITING_APPROVAL,
        TRANSIT_DIM,
        TRAVEL_TO_TARGET,
        FETCH_STEP,
        ESCAPE_BASE_ZONE,
        MINE_STEP,
        CRAFT_PICKAXE,
        PLACE_WORKSTATION,
        CRAFT_STEP,
        SMELT_STEP,
        SMITH_STEP,
        DEPOSIT_STEP,
        STASH_STEP,
        DONE,
        FAILED
    }

    private final BotStorageFetcher fetcher;
    private final BotChestDepositor depositor;
    private final BotShulkerStasher stasher;
    private final BotAutoCrafter crafter;
    private final BotPickaxeCrafter pickaxeCrafter;
    private final BotAutoSmelter smelter;
    private final BotAutoSmither smither;
    private final BotSafety safety;
    private final BotDoorOpener escapeDoorOpener = new BotDoorOpener();

    private ResourcePlanner.CraftingPlan plan;
    private final List<ResourcePlanner.TargetItem> targetItems = new ArrayList<>();
    private final Map<String, Integer> initialTargetInvCounts = new LinkedHashMap<>();
    private final Set<Item> targetItemSet = new HashSet<>();
    private String targetItemId = "";
    private int targetCount;
    private int finalCollectedSnapshot = -1;
    private int stepIndex;
    private Phase phase = Phase.IDLE;
    private Phase phaseAfterTransit = Phase.IDLE;
    private Phase phaseAfterTravel = Phase.IDLE;
    private BlockPos pendingTravelDest;
    private boolean travelWaitingForSurface;
    private int surfaceLastCmdTick = -1000;
    private BlockPos pendingEscapePos;
    private double escapeLastX;
    private double escapeLastZ;
    private int escapeStuckTicks;
    private boolean escapePathIssued;
    private int escapeLastGotoTick = -1000;
    private BlockPos pendingPlacePos;

    private int mineGoalInvCount;
    private boolean mineBaritoneStarted;
    private int mineIdleTicks;
    private int stateTicks;
    private int placeTicks;
    private int placeAttempts;
    private int junkDropCooldown;
    private int pickaxeCraftAttemptsForStep;
    private boolean combatPauseLogged;

    public UniversalGatherStrategy() {
        Minecraft mc = Minecraft.getInstance();
        this.fetcher = new BotStorageFetcher(mc);
        this.depositor = new BotChestDepositor(mc);
        this.stasher = new BotShulkerStasher(mc);
        this.crafter = new BotAutoCrafter(mc);
        this.pickaxeCrafter = new BotPickaxeCrafter(mc);
        this.smelter = new BotAutoSmelter(mc);
        this.smither = new BotAutoSmither(mc);
        this.safety = new BotSafety(mc);
    }

    @Override
    public GatherRequest.ResourceKind kind() {
        return GatherRequest.ResourceKind.ITEM;
    }

    @Override
    public boolean start(GatherRequest request, BotContext ctx) {
        if (request == null || request.variant() == null) return false;
        return startBatch(List.of(request), ctx);
    }

    /**
     * Plans and executes a batch of consecutive {@code ITEM} orders in a single shared pass,
     * pre-calculating combined raw resources, smelting, and template duplications up front.
     */
    public boolean startBatch(List<GatherRequest> requests, BotContext ctx) {
        Minecraft mc = ctx != null ? ctx.mc() : null;
        if (mc == null || mc.player == null || mc.level == null || requests == null || requests.isEmpty()) {
            return false;
        }
        resetAllHelpers();

        Map<String, Integer> merged = new LinkedHashMap<>();
        for (GatherRequest req : requests) {
            if (req == null || req.variant() == null) continue;
            String id = VanillaRecipeCatalog.normalizeId(req.variant());
            int cnt = Math.max(1, req.targetCount());
            merged.merge(id, cnt, Integer::sum);
        }
        if (merged.isEmpty()) return false;

        targetItems.clear();
        initialTargetInvCounts.clear();
        targetItemSet.clear();
        targetCount = 0;
        for (Map.Entry<String, Integer> e : merged.entrySet()) {
            String id = e.getKey();
            int cnt = e.getValue();
            targetItems.add(new ResourcePlanner.TargetItem(id, cnt));
            initialTargetInvCounts.put(id, BotInventoryHelper.countItemById(mc.player, id));
            Item item = BotInventoryHelper.itemById(id);
            if (item != null) targetItemSet.add(item);
            targetCount += cnt;
        }
        targetItemId = targetItems.get(0).itemId();
        finalCollectedSnapshot = -1;

        Map<String, Integer> inv = BotInventoryHelper.snapshotInventoryCounts(mc.player);
        String storageMode = ctx.settings().botBaseStorageMode();
        Map<String, Integer> storage = "OFF".equals(storageMode)
            ? Map.of()
            : StorageService.get().countItemsInBaseStorage(mc.level);
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        boolean hasSilk = BotInventoryHelper.hasSilkTouchPickaxe(mc.player);
        boolean hasTable = findWorkstationPos(mc, base.craftingTables, Blocks.CRAFTING_TABLE) != null;
        boolean hasFurnace = findFurnacePos(mc, base.furnaces, null) != null;
        boolean hasSmithingTable = findWorkstationPos(mc, base.smithingTables, Blocks.SMITHING_TABLE) != null;
        ResourcePlanner.Capabilities caps = new ResourcePlanner.Capabilities(hasSilk, hasTable, hasFurnace, hasSmithingTable);

        plan = ResourcePlanner.planBatch(targetItems, inv, storage, caps);
        if (!plan.isFeasible()) {
            String missing = plan.unobtainable().isEmpty()
                ? targetItemId
                : VanillaRecipeCatalog.get().displayName(plan.unobtainable().get(0));
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.univ.unobtainable", missing));
            phase = Phase.FAILED;
            return false;
        }

        String label = formatTargetsLabel();
        boolean hasFetchStep = plan.steps().stream().anyMatch(st -> st instanceof ResourcePlanner.FetchFromBase);
        if ("ASK".equals(storageMode) && hasFetchStep) {
            phase = Phase.WAITING_APPROVAL;
            stateTicks = 0;
            BotApprovalManager.get().request(
                BotApprovalManager.ActionType.TAKE_FROM_STORAGE,
                "Взять ресурсы со склада базы (" + label + ")?",
                "Разрешить = взять со склада | Отклонить = добыть с нуля",
                () -> {
                    chat(mc, "§b[ChunkVault] " + Lang.s("bot.univ.plan", label, targetCount, plan.summarize()));
                    stepIndex = 0;
                    advanceToNextStep(ctx);
                },
                () -> {
                    plan = ResourcePlanner.planBatch(targetItems, inv, Map.of(), caps);
                    if (!plan.isFeasible()) {
                        String missing = plan.unobtainable().isEmpty()
                            ? targetItemId
                            : VanillaRecipeCatalog.get().displayName(plan.unobtainable().get(0));
                        chat(mc, "§c[ChunkVault] " + Lang.s("bot.univ.unobtainable", missing));
                        phase = Phase.FAILED;
                        return;
                    }
                    chat(mc, "§b[ChunkVault] " + Lang.s("bot.univ.plan", label, targetCount, plan.summarize()));
                    stepIndex = 0;
                    advanceToNextStep(ctx);
                }
            );
            return true;
        }

        chat(mc, "§b[ChunkVault] " + Lang.s("bot.univ.plan", label, targetCount, plan.summarize()));
        stepIndex = 0;
        advanceToNextStep(ctx);
        return phase != Phase.FAILED;
    }

    @Override
    public BotTask.Status tick(BotContext ctx) {
        Minecraft mc = ctx.mc();
        ChunkVaultSettings cfg = ctx.settings();
        if (mc == null) {
            cleanupActiveControllers(null);
            phase = Phase.FAILED;
            return BotTask.Status.FAILED;
        }
        if (mc.player == null || mc.level == null) {
            if (mc.getConnection() != null) {
                return BotTask.Status.RUNNING;
            }
            cleanupActiveControllers(mc);
            phase = Phase.FAILED;
            return BotTask.Status.FAILED;
        }

        if (phase == Phase.DONE) return BotTask.Status.SUCCEEDED;
        if (phase == Phase.FAILED || phase == Phase.IDLE) return BotTask.Status.FAILED;
        if (phase == Phase.WAITING_APPROVAL) return BotTask.Status.RUNNING;

        stateTicks++;

        // Survival: low HP disconnect & player proximity
        BotSafety.SafetyAction threat = safety.checkThreats(
            cfg.botLowHpDisconnect(), cfg.botMinHealth(), cfg.botEnemyAction(), cfg.botEnemyRange());
        if (threat == BotSafety.SafetyAction.DISCONNECT_LOW_HP || threat == BotSafety.SafetyAction.DISCONNECT_ENEMY) {
            cleanupActiveControllers(mc);
            if (mc.getConnection() != null) {
                mc.getConnection().getConnection().disconnect(Component.literal("[ChunkVault] Safety disconnect"));
            }
            phase = Phase.FAILED;
            return BotTask.Status.FAILED;
        }
        if (safety.tickAutoEat(cfg.botAutoEat(), cfg.botMinHunger())) {
            return BotTask.Status.RUNNING;
        }

        // CombatGuard yield while KillAura/ApexAura is fighting
        if (phase == Phase.MINE_STEP && CombatGuard.isCombatPaused(mc, cfg)) {
            if (mineBaritoneStarted) {
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllMiningSettings();
                mineBaritoneStarted = false;
            }
            if (!combatPauseLogged) {
                combatPauseLogged = true;
                chat(mc, "§e[ChunkVault] " + Lang.s("bot.msg.combat_paused"));
            }
            return BotTask.Status.RUNNING;
        }
        combatPauseLogged = false;

        switch (phase) {
            case TRANSIT_DIM -> tickTransitDim(mc, ctx);
            case TRAVEL_TO_TARGET -> tickTravelToTarget(mc, cfg, ctx);
            case FETCH_STEP -> tickFetchStep(mc, cfg, ctx);
            case ESCAPE_BASE_ZONE -> tickEscapeBaseZone(mc, cfg, ctx);
            case MINE_STEP -> tickMineStep(mc, cfg, ctx);
            case CRAFT_PICKAXE -> tickCraftPickaxe(mc, cfg, ctx);
            case PLACE_WORKSTATION -> tickPlaceWorkstation(mc, cfg, ctx);
            case CRAFT_STEP -> tickCraftStep(mc, ctx);
            case SMELT_STEP -> tickSmeltStep(mc, ctx);
            case SMITH_STEP -> tickSmithStep(mc, ctx);
            case DEPOSIT_STEP -> tickDepositStep(mc, cfg);
            case STASH_STEP -> tickStashStep(mc);
            default -> {}
        }

        if (phase == Phase.DONE) return BotTask.Status.SUCCEEDED;
        if (phase == Phase.FAILED) return BotTask.Status.FAILED;
        return BotTask.Status.RUNNING;
    }

    @Override
    public void stop(BotContext ctx, String reason) {
        Minecraft mc = ctx != null ? ctx.mc() : Minecraft.getInstance();
        cleanupActiveControllers(mc);
        resetAllHelpers();
        phase = Phase.IDLE;
        if (reason != null && !reason.isEmpty() && mc != null && mc.player != null) {
            chat(mc, "§e[ChunkVault] " + reason);
        }
    }

    @Override
    public String statusText() {
        String name = formatTargetsLabel();
        return switch (phase) {
            case WAITING_APPROVAL -> Lang.s("bot.state.waiting_approval");
            case TRANSIT_DIM -> Lang.s("bot.quartz.transit_nether");
            case TRAVEL_TO_TARGET -> name + " -> ...";
            case FETCH_STEP -> Lang.s("bot.univ.status_fetch", name);
            case ESCAPE_BASE_ZONE, MINE_STEP -> {
                String resName = currentStep() instanceof ResourcePlanner.MineResource mr
                    ? VanillaRecipeCatalog.get().displayName(mr.itemId())
                    : name;
                yield Lang.s("bot.univ.status_mine", resName);
            }
            case CRAFT_PICKAXE -> Lang.s("bot.univ.status_craft_pickaxe");
            case PLACE_WORKSTATION -> Lang.s("bot.univ.status_place", name);
            case CRAFT_STEP -> Lang.s("bot.univ.status_craft", name);
            case SMELT_STEP -> Lang.s("bot.univ.status_smelt", name);
            case SMITH_STEP -> Lang.s("bot.univ.status_smith", name);
            case DEPOSIT_STEP, STASH_STEP -> Lang.s("bot.univ.status_deposit", name);
            default -> name + " (" + collectedCount() + "/" + targetCount + ")";
        };
    }

    @Override
    public int collectedCount() {
        if (finalCollectedSnapshot >= 0) return finalCollectedSnapshot;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || targetItems.isEmpty()) return 0;
        int total = 0;
        for (ResourcePlanner.TargetItem ti : targetItems) {
            int init = initialTargetInvCounts.getOrDefault(ti.itemId(), 0);
            int cur = BotInventoryHelper.countItemById(mc.player, ti.itemId());
            total += Math.max(0, Math.min(ti.count(), cur - init));
        }
        return total;
    }

    @Override
    public HudProgress hudProgress(int queueRemaining) {
        String title = formatTargetsLabel();
        int totalSteps = plan != null ? Math.max(1, plan.steps().size()) : 1;
        int displayStep = Math.min(totalSteps, Math.max(1, stepIndex + 1));
        int collected = collectedCount();
        String countText = collected + "/" + Math.max(1, targetCount);

        double stepFrac = 0.0;
        String phaseLine = statusText();
        Minecraft mc = Minecraft.getInstance();
        if (phase == Phase.MINE_STEP && mc.player != null && currentStep() instanceof ResourcePlanner.MineResource mr) {
            int cur = BotInventoryHelper.countItemById(mc.player, mr.itemId());
            int startInv = Math.max(0, mineGoalInvCount - mr.count());
            int gained = Math.max(0, Math.min(mr.count(), cur - startInv));
            stepFrac = (double) gained / Math.max(1, mr.count());
            String resName = VanillaRecipeCatalog.get().displayName(mr.itemId());
            phaseLine = Lang.s("bot.univ.status_mine", resName) + " " + gained + "/" + mr.count();
        } else if (phase == Phase.DONE) {
            stepFrac = 1.0;
        }

        double ratio;
        if (plan != null && !plan.steps().isEmpty()) {
            double progressSteps = phase == Phase.DONE ? totalSteps : Math.min(totalSteps, stepIndex + stepFrac);
            ratio = Math.max(0.0, Math.min(1.0, progressSteps / totalSteps));
        } else {
            ratio = Math.max(0.0, Math.min(1.0, (double) collected / Math.max(1, targetCount)));
        }

        String detail = Lang.s("bot.hud.step", displayStep, totalSteps);
        if (queueRemaining > 0) {
            detail += " • " + Lang.s("bot.hud.queue", queueRemaining);
        }
        return new HudProgress(title, countText, phaseLine, detail, ratio);
    }

    private String formatTargetsLabel() {
        if (targetItems.size() <= 1) {
            return VanillaRecipeCatalog.get().displayName(targetItemId);
        }
        return VanillaRecipeCatalog.get().displayName(targetItemId) + " (+" + (targetItems.size() - 1) + ")";
    }

    private ResourcePlanner.PlanStep currentStep() {
        if (plan == null || stepIndex < 0 || stepIndex >= plan.steps().size()) return null;
        return plan.steps().get(stepIndex);
    }

    private void advanceToNextStep(BotContext ctx) {
        Minecraft mc = ctx.mc();
        ChunkVaultSettings cfg = ctx.settings();
        if (plan == null || stepIndex >= plan.steps().size()) {
            startFinalDeposit(mc, cfg, ctx);
            return;
        }

        ResourcePlanner.PlanStep step = plan.steps().get(stepIndex);
        if (step instanceof ResourcePlanner.FetchFromBase fetch) {
            beginFetchStep(mc, cfg, ctx, fetch);
        } else if (step instanceof ResourcePlanner.MineResource mine) {
            beginMineStep(mc, cfg, ctx, mine);
        } else if (step instanceof ResourcePlanner.PlaceWorkstation place) {
            beginPlaceWorkstation(mc, cfg, ctx, place);
        } else if (step instanceof ResourcePlanner.CraftItem craft) {
            beginCraftStep(mc, cfg, ctx, craft);
        } else if (step instanceof ResourcePlanner.SmeltItem smelt) {
            beginSmeltStep(mc, cfg, ctx, smelt);
        } else if (step instanceof ResourcePlanner.SmithItem smith) {
            beginSmithStep(mc, cfg, ctx, smith);
        } else {
            stepIndex++;
            advanceToNextStep(ctx);
        }
    }

    // --- Smart Travel (Elytra now OR climb to surface -> switch to Elytra) ---

    private boolean startSmartTravelTo(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, BlockPos dest, Phase nextPhase) {
        if (dest == null || mc.player == null || mc.level == null) return false;
        double distSq = mc.player.blockPosition().distSqr(dest);
        if (distSq <= 48.0 * 48.0) return false;

        TravelService.TravelMode mode = TravelService.chooseTravelMode(mc, cfg, dest, false);
        if (mode == TravelService.TravelMode.ELYTRA_FLIGHT
            && ctx.travel().startElytraGoto(mc, cfg, dest, true)) {
            pendingTravelDest = dest;
            travelWaitingForSurface = false;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = nextPhase;
            stateTicks = 0;
            return true;
        }

        // Far away and currently underground: climb directly to the surface first, then take off on Elytra.
        if (distSq > 96.0 * 96.0 && TravelService.canUseElytraFromSurface(mc, cfg, dest)) {
            pendingTravelDest = dest;
            travelWaitingForSurface = true;
            surfaceLastCmdTick = 0;
            String curDim = mc.level.dimension().identifier().toString();
            if (!BaseAreaStore.state().isProtectedWithMargin(mc.player.blockPosition(), curDim, 10)) {
                BaritoneBridge.saveAndApplyAllowBreak(true);
                BaritoneBridge.saveAndApplyAllowPlace(true);
            }
            if (!BaritoneBridge.execute("surface")) {
                BaritoneBridge.gotoXZ(dest.getX(), dest.getZ());
            }
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = nextPhase;
            stateTicks = 0;
            return true;
        }
        return false;
    }

    // --- Step Initializers ---

    private void beginFetchStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, ResourcePlanner.FetchFromBase fetch) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        String curDim = mc.level.dimension().identifier().toString();
        if (!curDim.equals(baseDim)) {
            if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                phase = Phase.TRANSIT_DIM;
                phaseAfterTransit = Phase.FETCH_STEP;
                stateTicks = 0;
                return;
            }
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }

        Item target = BotInventoryHelper.itemById(fetch.itemId());
        if (target == null) {
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }

        List<BlockPos> chests = StorageService.get().findBaseStorageChests(
            mc, s -> !s.isEmpty() && s.is(target), 256);
        if (chests.isEmpty()) {
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }

        BlockPos first = chests.get(0);
        if (startSmartTravelTo(mc, cfg, ctx, first, Phase.FETCH_STEP)) {
            return;
        }

        fetcher.start(chests, s -> !s.isEmpty() && s.is(target), fetch.count(), cfg.botChestClickDelay());
        phase = Phase.FETCH_STEP;
        stateTicks = 0;
    }

    private void beginMineStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, ResourcePlanner.MineResource mine) {
        String curDim = mc.level.dimension().identifier().toString();
        if (!curDim.equals(mine.dimension())) {
            if (ctx.travel().startPortalTransit(mc, mine.dimension(), null)) {
                phase = Phase.TRANSIT_DIM;
                phaseAfterTransit = Phase.MINE_STEP;
                stateTicks = 0;
            } else {
                chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.no_portal"));
                phase = Phase.FAILED;
            }
            return;
        }

        mineGoalInvCount = BotInventoryHelper.countItemById(mc.player, mine.itemId()) + mine.count();
        mineBaritoneStarted = false;
        mineIdleTicks = 0;
        pickaxeCraftAttemptsForStep = 0;
        junkDropCooldown = 0;
        MaintenanceService.get().prepareForGroundWork(mc, cfg);

        BaseAreaStore.BaseState base = BaseAreaStore.state();
        if (base.isProtectedWithMargin(mc.player.blockPosition(), curDim, 10)) {
            pendingEscapePos = findNearestPosOutsideBase(mc.level, mc.player.blockPosition(), curDim, base);
            if (pendingEscapePos != null) {
                escapeDoorOpener.reset();
                escapeDoorOpener.clearCooldowns();
                escapeLastX = mc.player.getX();
                escapeLastZ = mc.player.getZ();
                escapeStuckTicks = 0;
                escapePathIssued = false;
                escapeLastGotoTick = -1000;
                phase = Phase.ESCAPE_BASE_ZONE;
                stateTicks = 0;
                return;
            }
        }
        phase = Phase.MINE_STEP;
        stateTicks = 0;
    }

    private void beginPlaceWorkstation(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, ResourcePlanner.PlaceWorkstation place) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        String curDim = mc.level.dimension().identifier().toString();
        if (!curDim.equals(baseDim)) {
            if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                phase = Phase.TRANSIT_DIM;
                phaseAfterTransit = Phase.PLACE_WORKSTATION;
                stateTicks = 0;
                return;
            }
            phase = Phase.FAILED;
            return;
        }

        BlockPos baseAnchor = pickBaseWorkAnchor(base, mc.player.blockPosition());
        if (startSmartTravelTo(mc, cfg, ctx, baseAnchor, Phase.PLACE_WORKSTATION)) {
            return;
        }

        pendingPlacePos = findPlacementSpotNearPlayer(mc.level, mc.player);
        placeTicks = 0;
        placeAttempts = 0;
        phase = Phase.PLACE_WORKSTATION;
        stateTicks = 0;
    }

    private void beginCraftStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, ResourcePlanner.CraftItem craft) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        BlockPos tablePos = null;
        if (craft.requiresTable()) {
            String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
            String curDim = mc.level.dimension().identifier().toString();
            if (!curDim.equals(baseDim)) {
                if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                    phase = Phase.TRANSIT_DIM;
                    phaseAfterTransit = Phase.CRAFT_STEP;
                    stateTicks = 0;
                    return;
                }
                phase = Phase.FAILED;
                return;
            }
            tablePos = findWorkstationPos(mc, base.craftingTables, Blocks.CRAFTING_TABLE);
            if (tablePos == null) {
                chat(mc, "§c[ChunkVault] Не найден верстак на базе");
                phase = Phase.FAILED;
                return;
            }
            if (startSmartTravelTo(mc, cfg, ctx, tablePos, Phase.CRAFT_STEP)) {
                return;
            }
        }

        crafter.start(craft.recipe(), craft.batches(), craft.requiresTable(), craft.slotItemIds(), tablePos, cfg.botChestClickDelay());
        phase = Phase.CRAFT_STEP;
        stateTicks = 0;
    }

    private void beginSmeltStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, ResourcePlanner.SmeltItem smelt) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        String curDim = mc.level.dimension().identifier().toString();
        if (!curDim.equals(baseDim)) {
            if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                phase = Phase.TRANSIT_DIM;
                phaseAfterTransit = Phase.SMELT_STEP;
                stateTicks = 0;
                return;
            }
            phase = Phase.FAILED;
            return;
        }
        BlockPos furnacePos = findFurnacePos(mc, base.furnaces, smelt.inputItemId());
        if (furnacePos == null) {
            chat(mc, "§c[ChunkVault] Не найдена подходящая печь на базе");
            phase = Phase.FAILED;
            return;
        }
        if (startSmartTravelTo(mc, cfg, ctx, furnacePos, Phase.SMELT_STEP)) {
            return;
        }

        smelter.start(smelt.inputItemId(), smelt.outputItemId(), smelt.count(),
            smelt.fuelItemId(), smelt.fuelCount(), furnacePos, cfg.botChestClickDelay());
        phase = Phase.SMELT_STEP;
        stateTicks = 0;
    }

    private void beginSmithStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, ResourcePlanner.SmithItem smith) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        String curDim = mc.level.dimension().identifier().toString();
        if (!curDim.equals(baseDim)) {
            if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                phase = Phase.TRANSIT_DIM;
                phaseAfterTransit = Phase.SMITH_STEP;
                stateTicks = 0;
                return;
            }
            phase = Phase.FAILED;
            return;
        }
        BlockPos smithingPos = findWorkstationPos(mc, base.smithingTables, Blocks.SMITHING_TABLE);
        if (smithingPos == null) {
            chat(mc, "§c[ChunkVault] Не найден стол кузнеца на базе");
            phase = Phase.FAILED;
            return;
        }
        if (startSmartTravelTo(mc, cfg, ctx, smithingPos, Phase.SMITH_STEP)) {
            return;
        }

        smither.start(smith.templateItemId(), smith.baseItemId(), smith.additionItemId(),
            smith.outputItemId(), smith.count(), smithingPos, cfg.botChestClickDelay());
        phase = Phase.SMITH_STEP;
        stateTicks = 0;
    }

    private void startFinalDeposit(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        if (finalCollectedSnapshot < 0) {
            finalCollectedSnapshot = collectedCount();
        }
        if (targetItemSet.isEmpty()) {
            finishDone(mc);
            return;
        }

        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        String curDim = mc.level.dimension().identifier().toString();
        if (!curDim.equals(baseDim)) {
            if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                phase = Phase.TRANSIT_DIM;
                phaseAfterTransit = Phase.DEPOSIT_STEP;
                stateTicks = 0;
                return;
            }
            finishDone(mc);
            return;
        }

        Predicate<ItemStack> matchTarget = s -> !s.isEmpty() && targetItemSet.contains(s.getItem());
        BlockPos playerPos = mc.player.blockPosition();
        List<BlockPos> bufferRanked = WoodcutterBot.rankChestsForBase(
            base.bufferChests, playerPos, Set.of(), base.beds, Set.of(), true, 12);
        List<BlockPos> depositRanked = WoodcutterBot.rankChestsForBase(
            base.depositChests, playerPos, Set.of(), base.beds, Set.of(), false, 12);
        List<BlockPos> chests = WoodcutterBot.prioritizeBufferThenDeposit(bufferRanked, depositRanked);

        if (chests.isEmpty()) {
            if (canUseShulkerFallback(cfg, mc.player)) {
                stasher.start(cfg.botChestClickDelay(), matchTarget);
                phase = Phase.STASH_STEP;
                stateTicks = 0;
                return;
            }
            finishDone(mc);
            return;
        }

        BlockPos first = chests.get(0);
        if (startSmartTravelTo(mc, cfg, ctx, first, Phase.DEPOSIT_STEP)) {
            return;
        }

        depositor.start(chests, matchTarget, cfg.botChestClickDelay());
        phase = Phase.DEPOSIT_STEP;
        stateTicks = 0;
    }

    private void finishDone(Minecraft mc) {
        chat(mc, "§a[ChunkVault] " + Lang.s("bot.univ.done", formatTargetsLabel(), collectedCount()));
        phase = Phase.DONE;
    }

    // --- Step Tickers ---

    private void tickTransitDim(Minecraft mc, BotContext ctx) {
        TravelService.PortalState ps = ctx.travel().tickPortalTransit(mc);
        if (ps == TravelService.PortalState.FAILED) {
            String targetDim = ctx.travel().portalTargetDim();
            if (targetDim != null && !targetDim.isEmpty()
                && targetDim.equals(mc.level.dimension().identifier().toString())) {
                ps = TravelService.PortalState.DONE;
            }
        }
        if (ps == TravelService.PortalState.DONE) {
            Phase next = phaseAfterTransit;
            phaseAfterTransit = Phase.IDLE;
            resumePhase(mc, ctx.settings(), ctx, next);
        } else if (ps == TravelService.PortalState.FAILED) {
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.portal_failed"));
            phase = Phase.FAILED;
        }
    }

    private void tickTravelToTarget(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        if (travelWaitingForSurface) {
            if (pendingTravelDest == null
                || mc.player.blockPosition().distSqr(pendingTravelDest) <= 36.0 * 36.0) {
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllMiningSettings();
                travelWaitingForSurface = false;
                Phase next = phaseAfterTravel;
                phaseAfterTravel = Phase.IDLE;
                pendingTravelDest = null;
                resumePhase(mc, cfg, ctx, next);
                return;
            }
            if (stateTicks % 15 == 5
                && TravelService.chooseTravelMode(mc, cfg, pendingTravelDest, false) == TravelService.TravelMode.ELYTRA_FLIGHT) {
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllMiningSettings();
                if (ctx.travel().startElytraGoto(mc, cfg, pendingTravelDest, true)) {
                    travelWaitingForSurface = false;
                    stateTicks = 0;
                    return;
                }
            }
            if (!BaritoneBridge.isBusy() && (stateTicks - surfaceLastCmdTick >= 40)) {
                surfaceLastCmdTick = stateTicks;
                boolean underSky = mc.level.canSeeSky(mc.player.blockPosition().above());
                if (!underSky) {
                    if (!BaritoneBridge.execute("surface")) {
                        BaritoneBridge.gotoXZ(pendingTravelDest.getX(), pendingTravelDest.getZ());
                    }
                } else {
                    // Already under sky (e.g. ocean surface / tree canopy): move toward destination for clear takeoff
                    BaritoneBridge.gotoXZ(pendingTravelDest.getX(), pendingTravelDest.getZ());
                }
            }
            return;
        }

        if (stateTicks < 10) return;
        ElytraAutopilot ap = ElytraAutopilot.get();
        if (ap.state() == ElytraAutopilot.State.PAUSED_ALERT) {
            ap.stop();
        }
        if (!ap.isActive() && !mc.player.isFallFlying()) {
            MaintenanceService.get().prepareForGroundWork(mc, cfg);
            Phase next = phaseAfterTravel;
            phaseAfterTravel = Phase.IDLE;
            pendingTravelDest = null;
            resumePhase(mc, cfg, ctx, next);
        }
    }

    private void resumePhase(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, Phase next) {
        switch (next) {
            case FETCH_STEP -> beginFetchStep(mc, cfg, ctx, (ResourcePlanner.FetchFromBase) currentStep());
            case MINE_STEP -> beginMineStep(mc, cfg, ctx, (ResourcePlanner.MineResource) currentStep());
            case PLACE_WORKSTATION -> {
                pendingPlacePos = findPlacementSpotNearPlayer(mc.level, mc.player);
                placeTicks = 0;
                placeAttempts = 0;
                phase = Phase.PLACE_WORKSTATION;
                stateTicks = 0;
            }
            case CRAFT_STEP -> beginCraftStep(mc, cfg, ctx, (ResourcePlanner.CraftItem) currentStep());
            case SMELT_STEP -> beginSmeltStep(mc, cfg, ctx, (ResourcePlanner.SmeltItem) currentStep());
            case SMITH_STEP -> beginSmithStep(mc, cfg, ctx, (ResourcePlanner.SmithItem) currentStep());
            case DEPOSIT_STEP -> startFinalDeposit(mc, cfg, ctx);
            default -> advanceToNextStep(ctx);
        }
    }

    private void tickFetchStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        BotStorageFetcher.State st = fetcher.tick();
        if (!fetcher.isFinished()) return;
        if (st == BotStorageFetcher.State.FAILED && !fetcher.failReason().isEmpty()) {
            chat(mc, "§e[ChunkVault] Склад: " + fetcher.failReason());
        }
        stepIndex++;
        advanceToNextStep(ctx);
    }

    private void tickEscapeBaseZone(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        String curDim = mc.level.dimension().identifier().toString();
        if (!BaseAreaStore.state().isProtectedWithMargin(mc.player.blockPosition(), curDim, 10)) {
            escapeDoorOpener.reset();
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            phase = Phase.MINE_STEP;
            stateTicks = 0;
            return;
        }
        if (pendingEscapePos == null) {
            pendingEscapePos = findNearestPosOutsideBase(mc.level, mc.player.blockPosition(), curDim, BaseAreaStore.state());
            if (pendingEscapePos == null) {
                escapeDoorOpener.reset();
                BotDirectWalker.stop();
                BaritoneBridge.stop();
                chat(mc, "§c[ChunkVault] Не удалось найти выход за пределы базы");
                phase = Phase.FAILED;
                return;
            }
        }

        // If we're currently opening or walking through a door to exit a base room, let BotDoorOpener drive.
        if (escapeDoorOpener.isActive()) {
            BotDoorOpener.Result dr = escapeDoorOpener.tick(mc);
            if (dr == BotDoorOpener.Result.DONE || dr == BotDoorOpener.Result.FAILED) {
                escapePathIssued = false;
                escapeStuckTicks = 0;
                escapeLastGotoTick = -1000;
                escapeLastX = mc.player.getX();
                escapeLastZ = mc.player.getZ();
            }
            return;
        }

        if (Math.hypot(mc.player.getX() - escapeLastX, mc.player.getZ() - escapeLastZ) >= 0.35) {
            escapeLastX = mc.player.getX();
            escapeLastZ = mc.player.getZ();
            escapeStuckTicks = 0;
        } else {
            escapeStuckTicks++;
        }

        boolean baritoneStoppedShort = escapePathIssued && !BaritoneBridge.isBusy() && escapeStuckTicks >= 15;
        if (escapeStuckTicks >= 35 || baritoneStoppedShort) {
            if (escapeDoorOpener.tryEngage(mc, pendingEscapePos)) {
                escapePathIssued = false;
                escapeStuckTicks = 0;
                return;
            }
        }

        // Never start mining while still trapped inside the protected base zone.
        if (stateTicks > 1200) {
            escapeDoorOpener.reset();
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            chat(mc, "§c[ChunkVault] Не удалось выйти за пределы базы для добычи");
            phase = Phase.FAILED;
            return;
        }

        if (mc.player.distanceToSqr(Vec3.atCenterOf(pendingEscapePos)) <= 100.0) {
            if (BotDirectWalker.walkToward(mc.player, mc.level, Vec3.atCenterOf(pendingEscapePos), 1.5)
                == BotDirectWalker.WalkResult.STUCK) {
                BotDirectWalker.stop();
                if (!escapeDoorOpener.tryEngage(mc, pendingEscapePos)
                    && !BaritoneBridge.isBusy()
                    && (stateTicks - escapeLastGotoTick >= 30)) {
                    BaritoneBridge.gotoXZ(pendingEscapePos.getX(), pendingEscapePos.getZ());
                    escapePathIssued = true;
                    escapeLastGotoTick = stateTicks;
                }
            }
        } else {
            BotDirectWalker.stop();
            if ((!escapePathIssued || !BaritoneBridge.isBusy()) && (stateTicks - escapeLastGotoTick >= 30)) {
                BaritoneBridge.gotoXZ(pendingEscapePos.getX(), pendingEscapePos.getZ());
                escapePathIssued = true;
                escapeLastGotoTick = stateTicks;
            }
        }
    }

    private void tickMineStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        if (!(currentStep() instanceof ResourcePlanner.MineResource mine)) {
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }

        int curCount = BotInventoryHelper.countItemById(mc.player, mine.itemId());
        if (curCount >= mineGoalInvCount) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            mineBaritoneStarted = false;
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }

        // Smart junk drop when inventory is nearly full (without flying back to buffer chests)
        if (junkDropCooldown > 0) {
            junkDropCooldown--;
        } else {
            String curDim = mc.level.dimension().identifier().toString();
            int freeSlots = BotInventoryHelper.countFreeMainSlots(mc.player.getInventory());
            int minKeepFree = Math.max(2, cfg.botMinFreeSlots());
            if (freeSlots <= minKeepFree && !BaseAreaStore.state().isInsideAnyBase(mc.player.blockPosition(), curDim)) {
                int junkSlot = BotInventoryHelper.findBestJunkSlotToDrop(mc.player.getInventory(), protectedJunkItems());
                if (junkSlot >= 0) {
                    ItemStack droppedStack = mc.player.getInventory().getItem(junkSlot).copy();
                    if (BotInventoryHelper.dropSlotStackAway(mc, junkSlot)) {
                        junkDropCooldown = 4;
                        if (freeSlots <= 1) {
                            chat(mc, "§7[ChunkVault] " + Lang.s("bot.univ.dropped_junk",
                                    droppedStack.getHoverName().getString()));
                        }
                        return;
                    }
                }
            }
        }

        // Auto-craft replacement regular pickaxe if broken and inventory has materials
        if (!mine.isWoodLog() && !mine.requiresSilkTouch() && !isShovelMine(mine)
                && BotInventoryHelper.findStrictNonSilkPickaxeSlot(mc.player) < 0
                && pickaxeCraftAttemptsForStep < 3) {
            BlockPos nearbyTable = findWorkstationPos(mc, BaseAreaStore.state().craftingTables, Blocks.CRAFTING_TABLE);
            if (nearbyTable != null && nearbyTable.distSqr(mc.player.blockPosition()) > 16.0 * 16.0) {
                nearbyTable = null;
            }
            if (BotPickaxeCrafter.planFromInventory(
                    BotInventoryHelper.snapshotInventoryCounts(mc.player), nearbyTable != null).isPresent()) {
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllMiningSettings();
                mineBaritoneStarted = false;
                pickaxeCraftAttemptsForStep++;
                if (pickaxeCrafter.start(nearbyTable, cfg.botChestClickDelay())) {
                    phase = Phase.CRAFT_PICKAXE;
                    stateTicks = 0;
                    return;
                }
            }
        }

        selectBestToolForMine(mc, cfg, mine);

        if (!mineBaritoneStarted) {
            List<Block> blocks = new ArrayList<>();
            for (String bId : mine.blockIds()) {
                Block b = BotInventoryHelper.blockById(bId);
                if (b != null) blocks.add(b);
            }
            if (blocks.isEmpty()) {
                phase = Phase.FAILED;
                return;
            }
            BaritoneBridge.saveAndApplyAllowBreak(true);
            BaritoneBridge.saveAndApplyAllowPlace(true);
            BaritoneBridge.saveAndApplyMineScanDrops(true);
            if (BaritoneBridge.startMineBlocks(0, blocks.toArray(new Block[0]))) {
                mineBaritoneStarted = true;
                mineIdleTicks = 0;
            } else {
                BaritoneBridge.restoreAllMiningSettings();
                phase = Phase.FAILED;
            }
            return;
        }

        if (BaritoneBridge.isMineActive() || BaritoneBridge.isBusy()) {
            mineIdleTicks = 0;
        } else {
            mineIdleTicks++;
            if (mineIdleTicks >= 80) {
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllMiningSettings();
                mineBaritoneStarted = false;
                if (BotInventoryHelper.countItemById(mc.player, mine.itemId()) > 0 || stateTicks > 600) {
                    stepIndex++;
                    advanceToNextStep(ctx);
                }
            }
        }
    }

    private void tickCraftPickaxe(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        BotPickaxeCrafter.State st = pickaxeCrafter.tick();
        if (!pickaxeCrafter.isFinished()) {
            return;
        }
        if (st == BotPickaxeCrafter.State.DONE) {
            String pickName = VanillaRecipeCatalog.get().displayName(pickaxeCrafter.craftedPickaxeId());
            chat(mc, "§a[ChunkVault] " + Lang.s("bot.univ.crafted_pickaxe", pickName));
        }
        pickaxeCrafter.reset();
        mineBaritoneStarted = false;
        mineIdleTicks = 0;
        phase = Phase.MINE_STEP;
        stateTicks = 0;
    }

    private static boolean isShovelMine(ResourcePlanner.MineResource mine) {
        String id = mine.itemId();
        return id.equals("minecraft:sand") || id.equals("minecraft:red_sand")
                || id.equals("minecraft:gravel") || id.equals("minecraft:flint")
                || id.equals("minecraft:dirt") || id.equals("minecraft:clay_ball")
                || id.equals("minecraft:soul_sand") || id.equals("minecraft:soul_soil");
    }

    private Set<Item> protectedJunkItems() {
        Set<Item> protectedSet = new HashSet<>(targetItemSet);
        if (plan != null) {
            for (int i = Math.max(0, stepIndex); i < plan.steps().size(); i++) {
                ResourcePlanner.PlanStep st = plan.steps().get(i);
                if (st instanceof ResourcePlanner.MineResource mr) {
                    addProtectedItemId(protectedSet, mr.itemId());
                } else if (st instanceof ResourcePlanner.CraftItem ci) {
                    addProtectedItemId(protectedSet, ci.recipe().outputItemId());
                    for (String ing : ci.slotItemIds().values()) {
                        addProtectedItemId(protectedSet, ing);
                    }
                } else if (st instanceof ResourcePlanner.SmeltItem sm) {
                    addProtectedItemId(protectedSet, sm.inputItemId());
                    addProtectedItemId(protectedSet, sm.outputItemId());
                    addProtectedItemId(protectedSet, sm.fuelItemId());
                } else if (st instanceof ResourcePlanner.SmithItem smi) {
                    addProtectedItemId(protectedSet, smi.templateItemId());
                    addProtectedItemId(protectedSet, smi.baseItemId());
                    addProtectedItemId(protectedSet, smi.additionItemId());
                    addProtectedItemId(protectedSet, smi.outputItemId());
                } else if (st instanceof ResourcePlanner.PlaceWorkstation pw) {
                    addProtectedItemId(protectedSet, pw.blockItemId());
                }
            }
        }
        // Protect basic pickaxe crafting materials when we don't have a spare pickaxe
        protectedSet.add(net.minecraft.world.item.Items.DIAMOND);
        protectedSet.add(net.minecraft.world.item.Items.IRON_INGOT);
        protectedSet.add(net.minecraft.world.item.Items.STICK);
        return protectedSet;
    }

    private static void addProtectedItemId(Set<Item> set, String itemId) {
        Item item = BotInventoryHelper.itemById(itemId);
        if (item != null) {
            set.add(item);
        }
    }

    private void tickPlaceWorkstation(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        if (!(currentStep() instanceof ResourcePlanner.PlaceWorkstation place)) {
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }
        Block targetBlock = switch (place.blockItemId()) {
            case "minecraft:furnace" -> Blocks.FURNACE;
            case "minecraft:smithing_table" -> Blocks.SMITHING_TABLE;
            default -> Blocks.CRAFTING_TABLE;
        };
        String dim = mc.level.dimension().identifier().toString();
        BaseAreaStore.BaseState base = BaseAreaStore.state();

        if (pendingPlacePos != null && mc.level.getBlockState(pendingPlacePos).is(targetBlock)) {
            if (targetBlock == Blocks.FURNACE) base.addFurnace(pendingPlacePos, dim);
            else if (targetBlock == Blocks.SMITHING_TABLE) base.addSmithingTable(pendingPlacePos, dim);
            else base.addCraftingTable(pendingPlacePos, dim);
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }

        BlockPos nearbyExisting = findNearbyBlock(mc.level, mc.player.blockPosition(), targetBlock, 8);
        if (nearbyExisting != null) {
            if (targetBlock == Blocks.FURNACE) base.addFurnace(nearbyExisting, dim);
            else if (targetBlock == Blocks.SMITHING_TABLE) base.addSmithingTable(nearbyExisting, dim);
            else base.addCraftingTable(nearbyExisting, dim);
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }

        if (pendingPlacePos == null) {
            pendingPlacePos = findPlacementSpotNearPlayer(mc.level, mc.player);
            if (pendingPlacePos == null) {
                phase = Phase.FAILED;
                return;
            }
        }

        int itemSlot = BotInventoryHelper.findItemSlotById(mc.player, place.blockItemId());
        if (itemSlot < 0) {
            phase = Phase.FAILED;
            return;
        }
        int hotbar = itemSlot < 9 ? itemSlot : BotInventoryHelper.findSpareHotbarSlot(mc.player.getInventory());
        if (itemSlot >= 9) {
            BotInventoryHelper.moveSlotToHotbar(mc, itemSlot, hotbar);
            return;
        }
        if (mc.player.getInventory().getSelectedSlot() != hotbar) {
            mc.player.getInventory().setSelectedSlot(hotbar);
        }

        placeTicks++;
        if (placeTicks % 8 == 2) {
            BlockPos floor = pendingPlacePos.below();
            Vec3 hitPos = Vec3.atCenterOf(floor).add(0.0, 0.5, 0.0);
            BotInventoryHelper.lookAt(mc.player, hitPos);
            mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND,
                new BlockHitResult(hitPos, Direction.UP, floor, false));
            placeAttempts++;
        }
        if (placeAttempts > 6 || placeTicks > 100) {
            phase = Phase.FAILED;
        }
    }

    private void tickCraftStep(Minecraft mc, BotContext ctx) {
        BotAutoCrafter.State st = crafter.tick();
        if (!crafter.isFinished()) return;
        if (st == BotAutoCrafter.State.FAILED) {
            String reason = crafter.failReason();
            if (!reason.isEmpty()) {
                chat(mc, "§c[ChunkVault] Ошибка крафта: " + reason);
            }
            phase = Phase.FAILED;
            return;
        }
        stepIndex++;
        advanceToNextStep(ctx);
    }

    private void tickSmeltStep(Minecraft mc, BotContext ctx) {
        BotAutoSmelter.State st = smelter.tick();
        if (!smelter.isFinished()) return;
        if (st == BotAutoSmelter.State.FAILED) {
            String reason = smelter.failReason();
            if (!reason.isEmpty()) {
                chat(mc, "§c[ChunkVault] Ошибка переплавки: " + reason);
            }
            phase = Phase.FAILED;
            return;
        }
        stepIndex++;
        advanceToNextStep(ctx);
    }

    private void tickSmithStep(Minecraft mc, BotContext ctx) {
        BotAutoSmither.State st = smither.tick();
        if (!smither.isFinished()) return;
        if (st == BotAutoSmither.State.FAILED) {
            String reason = smither.failReason();
            if (!reason.isEmpty()) {
                chat(mc, "§c[ChunkVault] Ошибка улучшения: " + reason);
            }
            phase = Phase.FAILED;
            return;
        }
        stepIndex++;
        advanceToNextStep(ctx);
    }

    private void tickDepositStep(Minecraft mc, ChunkVaultSettings cfg) {
        BotChestDepositor.State st = depositor.tick();
        if (!depositor.isFinished()) return;
        if (st == BotChestDepositor.State.FAILED && canUseShulkerFallback(cfg, mc.player)
            && hasRemainingTargetItems(mc.player)) {
            Predicate<ItemStack> matchTarget = s -> !s.isEmpty() && targetItemSet.contains(s.getItem());
            stasher.start(cfg.botChestClickDelay(), matchTarget);
            phase = Phase.STASH_STEP;
            stateTicks = 0;
            return;
        }
        finishDone(mc);
    }

    private void tickStashStep(Minecraft mc) {
        stasher.tick();
        if (!stasher.isFinished()) return;
        finishDone(mc);
    }

    // --- Helpers ---

    private void resetAllHelpers() {
        fetcher.reset();
        depositor.reset();
        stasher.reset();
        crafter.reset();
        pickaxeCrafter.reset();
        smelter.reset();
        smither.reset();
        safety.reset();
        escapeDoorOpener.reset();
        escapeDoorOpener.clearCooldowns();
        CombatGuard.reset();
        plan = null;
        stepIndex = 0;
        mineBaritoneStarted = false;
        mineIdleTicks = 0;
        junkDropCooldown = 0;
        pickaxeCraftAttemptsForStep = 0;
        stateTicks = 0;
        pendingTravelDest = null;
        travelWaitingForSurface = false;
        surfaceLastCmdTick = -1000;
        pendingEscapePos = null;
        escapeStuckTicks = 0;
        escapePathIssued = false;
        escapeLastGotoTick = -1000;
        pendingPlacePos = null;
        combatPauseLogged = false;
        finalCollectedSnapshot = -1;
    }

    private void cleanupActiveControllers(Minecraft mc) {
        escapeDoorOpener.reset();
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        BaritoneBridge.restoreAllMiningSettings();
        if (mc != null) {
            TravelService.get().resetPortalTransit();
        }
    }

    private boolean hasRemainingTargetItems(LocalPlayer player) {
        if (player == null || targetItemSet.isEmpty()) return false;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack st = player.getInventory().getItem(i);
            if (!st.isEmpty() && targetItemSet.contains(st.getItem())) return true;
        }
        return false;
    }

    private static boolean canUseShulkerFallback(ChunkVaultSettings cfg, LocalPlayer player) {
        if (cfg == null || player == null) return false;
        String mode = cfg.botSmartCleanupMode();
        if ("OFF".equals(mode) || "BASE_CHEST".equals(mode)) return false;
        return hasShulkerBoxInInventory(player);
    }

    private static boolean hasShulkerBoxInInventory(LocalPlayer player) {
        if (player == null) return false;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            if (isShulkerStack(player.getInventory().getItem(i))) return true;
        }
        return false;
    }

    private static boolean isShulkerStack(ItemStack st) {
        return !st.isEmpty() && st.getItem() instanceof BlockItem bi && bi.getBlock() instanceof ShulkerBoxBlock;
    }

    private static void selectBestToolForMine(Minecraft mc, ChunkVaultSettings cfg, ResourcePlanner.MineResource mine) {
        if (mc.player == null) return;
        int slot;
        if (mine.isWoodLog()) {
            slot = BotInventoryHelper.findBestHealthyAxe(mc, cfg.botMinAxeDurability(), cfg.botAutoSwapAxe());
        } else if (mine.requiresSilkTouch()) {
            slot = BotInventoryHelper.findSilkTouchPickaxeSlot(mc.player);
        } else if (mine.itemId().equals("minecraft:sand") || mine.itemId().equals("minecraft:red_sand")
            || mine.itemId().equals("minecraft:gravel") || mine.itemId().equals("minecraft:flint")
            || mine.itemId().equals("minecraft:dirt") || mine.itemId().equals("minecraft:clay_ball")
            || mine.itemId().equals("minecraft:soul_sand") || mine.itemId().equals("minecraft:soul_soil")) {
            slot = BotInventoryHelper.findBestShovelSlot(mc.player);
        } else {
            slot = BotInventoryHelper.findNonSilkPickaxeSlot(mc.player);
        }
        if (slot < 0) return;
        int hotbar = slot < 9 ? slot : BotInventoryHelper.findSpareHotbarSlot(mc.player.getInventory());
        if (slot >= 9) {
            BotInventoryHelper.moveSlotToHotbar(mc, slot, hotbar);
            return;
        }
        if (mc.player.getInventory().getSelectedSlot() != hotbar) {
            mc.player.getInventory().setSelectedSlot(hotbar);
        }
    }

    /**
     * Returns {@code true} if vanilla Minecraft allows smelting {@code inputItemId}
     * inside a {@link Blocks#BLAST_FURNACE} (2x speed).
     */
    private static boolean isBlastFurnaceCompatible(String inputItemId) {
        if (inputItemId == null || inputItemId.isEmpty()) return false;
        String id = VanillaRecipeCatalog.normalizeId(inputItemId);
        if (id.equals("minecraft:raw_iron")
            || id.equals("minecraft:raw_gold")
            || id.equals("minecraft:raw_copper")
            || id.equals("minecraft:ancient_debris")
            || id.endsWith("_ore")) {
            return true;
        }
        return (id.startsWith("minecraft:iron_") || id.startsWith("minecraft:golden_") || id.startsWith("minecraft:chainmail_"))
            && (id.endsWith("_sword") || id.endsWith("_pickaxe") || id.endsWith("_axe")
                || id.endsWith("_shovel") || id.endsWith("_hoe")
                || id.endsWith("_helmet") || id.endsWith("_chestplate")
                || id.endsWith("_leggings") || id.endsWith("_boots")
                || id.endsWith("_horse_armor"));
    }

    /**
     * Finds the best furnace position for {@code inputItemId}.
     * Accepts and prefers {@link Blocks#BLAST_FURNACE} when {@code inputItemId} is blast-compatible
     * (or {@code null} during planning); otherwise requires a regular {@link Blocks#FURNACE}.
     */
    private static BlockPos findFurnacePos(Minecraft mc, List<BlockPos> saved, String inputItemId) {
        if (mc == null || mc.level == null || mc.player == null) return null;
        boolean allowBlast = inputItemId == null || isBlastFurnaceCompatible(inputItemId);
        BlockPos origin = mc.player.blockPosition();

        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;

        if (saved != null) {
            for (BlockPos p : saved) {
                if (p == null) continue;
                boolean unloaded = !mc.level.isLoaded(p);
                BlockState st = unloaded ? null : mc.level.getBlockState(p);
                boolean isRegular = unloaded || st.is(Blocks.FURNACE);
                boolean isBlast = !unloaded && st.is(Blocks.BLAST_FURNACE);
                if (!isRegular && !(allowBlast && isBlast)) continue;

                double score = workstationScore(origin, p) - (isBlast && allowBlast ? 12.0 : 0.0);
                if (score < bestScore) {
                    bestScore = score;
                    best = p;
                }
            }
        }

        BlockPos nearBlast = allowBlast ? findNearbyBlock(mc.level, origin, Blocks.BLAST_FURNACE, 24) : null;
        if (nearBlast != null) {
            double score = workstationScore(origin, nearBlast) - 12.0;
            if (score < bestScore) {
                bestScore = score;
                best = nearBlast;
            }
        }

        BlockPos nearFurnace = findNearbyBlock(mc.level, origin, Blocks.FURNACE, 24);
        if (nearFurnace != null) {
            double score = workstationScore(origin, nearFurnace);
            if (score < bestScore) {
                best = nearFurnace;
            }
        }
        return best;
    }

    private static BlockPos findWorkstationPos(Minecraft mc, List<BlockPos> saved, Block expectedBlock) {
        if (mc == null || mc.level == null || mc.player == null) return null;
        BlockPos origin = mc.player.blockPosition();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        if (saved != null) {
            for (BlockPos p : saved) {
                if (p == null) continue;
                if (!mc.level.isLoaded(p) || mc.level.getBlockState(p).is(expectedBlock)) {
                    double sc = workstationScore(origin, p);
                    if (sc < bestScore) {
                        bestScore = sc;
                        best = p;
                    }
                }
            }
        }
        BlockPos nearby = findNearbyBlock(mc.level, origin, expectedBlock, 24);
        if (nearby != null && workstationScore(origin, nearby) < bestScore) {
            best = nearby;
        }
        return best;
    }

    private static double workstationScore(BlockPos origin, BlockPos target) {
        double horiz = Math.hypot(target.getX() - origin.getX(), target.getZ() - origin.getZ());
        double vert = Math.abs(target.getY() - origin.getY());
        return horiz + vert * 3.5;
    }

    private static BlockPos findNearbyBlock(ClientLevel level, BlockPos origin, Block block, int radius) {
        if (level == null || origin == null || block == null) return null;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -6; dy <= 6; dy++) {
                    m.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (level.getBlockState(m).is(block)) {
                        double sc = workstationScore(origin, m);
                        if (sc < bestScore) {
                            bestScore = sc;
                            best = m.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private static BlockPos pickBaseWorkAnchor(BaseAreaStore.BaseState base, BlockPos fallback) {
        if (base.craftingTables != null && !base.craftingTables.isEmpty()) return base.craftingTables.get(0);
        if (base.furnaces != null && !base.furnaces.isEmpty()) return base.furnaces.get(0);
        if (base.depositChests != null && !base.depositChests.isEmpty()) return base.depositChests.get(0);
        if (base.bufferChests != null && !base.bufferChests.isEmpty()) return base.bufferChests.get(0);
        if (base.effectiveBedPos() != null) return base.effectiveBedPos();
        return fallback;
    }

    private static BlockPos findNearestPosOutsideBase(ClientLevel level, BlockPos origin, String dim, BaseAreaStore.BaseState base) {
        for (int r = 12; r <= 96; r += 8) {
            for (int[] dir : new int[][]{{r, 0}, {-r, 0}, {0, r}, {0, -r}, {r, r}, {-r, r}, {r, -r}, {-r, -r}}) {
                BlockPos p = new BlockPos(origin.getX() + dir[0], origin.getY(), origin.getZ() + dir[1]);
                if (!base.isProtectedWithMargin(p, dim, 12)) {
                    return p;
                }
            }
        }
        return null;
    }

    private static BlockPos findPlacementSpotNearPlayer(ClientLevel level, LocalPlayer player) {
        if (level == null || player == null) return null;
        BlockPos origin = player.blockPosition();
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    for (int dy = -1; dy <= 1; dy++) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        if (!level.getBlockState(pos).canBeReplaced()) continue;
                        if (!LocalPathfinder.isSafeSolidFloor(level, pos.below())) continue;
                        if (!level.getEntities(null, new AABB(pos)).isEmpty()) continue;
                        return pos;
                    }
                }
            }
        }
        return null;
    }

    private static void chat(Minecraft mc, String msg) {
        if (mc != null && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }
}

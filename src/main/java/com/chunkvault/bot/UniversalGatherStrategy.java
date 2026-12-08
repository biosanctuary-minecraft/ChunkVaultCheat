package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.BaritoneBridge;
import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.save.ContainerContentReader;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Universal {@link GatherStrategy} for any vanilla block or item: builds a dependency plan via
 * {@link ResourcePlanner} (base storage fetch -> Silk Touch check / raw mining -> auto furnace smelting
 * with fuel -> workstation auto-crafting & placement -> 2x2 / 3x3 crafting -> deposit to base buffer).
 */
public final class UniversalGatherStrategy implements GatherStrategy {

    private static final int MAX_REPLAN_ATTEMPTS = 8;

    private enum Phase {
        IDLE,
        WAITING_APPROVAL,
        TRANSIT_DIM,
        TRAVEL_TO_TARGET,
        STASH_SHULKER,
        FREE_INVENTORY,
        FETCH_STEP,
        ESCAPE_BASE_ZONE,
        MINE_STEP,
        PLACE_WORKSTATION,
        CRAFT_STEP,
        SMELT_STEP,
        SMITH_STEP,
        DEPOSIT_STEP,
        DONE,
        FAILED
    }

    private final BotStorageFetcher fetcher;
    private final BotChestDepositor depositor;
    private final BotShulkerStasher shulkerStasher;
    private final BotAutoCrafter crafter;
    private final BotAutoSmelter smelter;
    private final BotAutoSmither smither;
    private final BotSafety safety;

    private ResourcePlanner.CraftingPlan plan;
    private String targetItemId = "";
    private int targetCount;
    private int initialTargetInvCount;
    private int stepIndex;
    private Phase phase = Phase.IDLE;
    private Phase phaseAfterTransit = Phase.IDLE;
    private Phase phaseAfterTravel = Phase.IDLE;
    private Phase phaseAfterFreeInv = Phase.IDLE;
    private boolean freeInvAttemptedForStep;
    private BlockPos pendingTravelDest;
    private BlockPos pendingEscapePos;
    private BlockPos pendingPlacePos;
    private int mineEscapeMargin = 48;

    private final Set<String> excludedStorageItems = new HashSet<>();
    private boolean storageAllowed = true;
    private int replanAttempts;

    private int mineGoalInvCount;
    private boolean mineBaritoneStarted;
    private int mineIdleTicks;
    private int stateTicks;
    private int placeTicks;
    private int placeAttempts;
    private boolean combatPauseLogged;

    public UniversalGatherStrategy() {
        Minecraft mc = Minecraft.getInstance();
        this.fetcher = new BotStorageFetcher(mc);
        this.depositor = new BotChestDepositor(mc);
        this.shulkerStasher = new BotShulkerStasher(mc);
        this.crafter = new BotAutoCrafter(mc);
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
        Minecraft mc = ctx.mc();
        if (mc == null || mc.player == null || mc.level == null || request == null || request.variant() == null) {
            return false;
        }
        resetAllHelpers();

        targetItemId = VanillaRecipeCatalog.normalizeId(request.variant());
        targetCount = Math.max(1, request.targetCount());
        initialTargetInvCount = BotInventoryHelper.countItemById(mc.player, targetItemId);

        String storageMode = ctx.settings().botBaseStorageMode();
        storageAllowed = !"OFF".equals(storageMode);

        Map<String, Integer> inv = BotInventoryHelper.snapshotInventoryCounts(mc.player);
        Map<String, Integer> storage = buildFilteredStorageMap(mc);
        ResourcePlanner.Capabilities caps = snapshotCapabilities(mc);

        plan = ResourcePlanner.plan(targetItemId, targetCount, inv, storage, caps);
        if (!plan.isFeasible()) {
            String missing = plan.unobtainable().isEmpty()
                    ? targetItemId
                    : VanillaRecipeCatalog.get().displayName(plan.unobtainable().get(0));
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.univ.unobtainable", missing));
            phase = Phase.FAILED;
            return false;
        }

        boolean hasFetchStep = plan.steps().stream().anyMatch(st -> st instanceof ResourcePlanner.FetchFromBase);
        if ("ASK".equals(storageMode) && hasFetchStep) {
            String itemName = VanillaRecipeCatalog.get().displayName(targetItemId);
            phase = Phase.WAITING_APPROVAL;
            stateTicks = 0;
            BotApprovalManager.get().request(
                    BotApprovalManager.ActionType.TAKE_FROM_STORAGE,
                    "Взять ресурсы со склада базы (" + itemName + ")?",
                    "Разрешить = взять со склада | Отклонить = добыть с нуля",
                    () -> {
                        storageAllowed = true;
                        chat(mc, "§b[ChunkVault] " + Lang.s("bot.univ.plan", itemName, targetCount, plan.summarize()));
                        stepIndex = 0;
                        freeInvAttemptedForStep = false;
                        advanceToNextStep(ctx);
                    },
                    () -> {
                        storageAllowed = false;
                        plan = ResourcePlanner.plan(targetItemId, targetCount, inv, Map.of(), caps);
                        if (!plan.isFeasible()) {
                            String missing = plan.unobtainable().isEmpty()
                                    ? targetItemId
                                    : VanillaRecipeCatalog.get().displayName(plan.unobtainable().get(0));
                            chat(mc, "§c[ChunkVault] " + Lang.s("bot.univ.unobtainable", missing));
                            phase = Phase.FAILED;
                            return;
                        }
                        chat(mc, "§b[ChunkVault] " + Lang.s("bot.univ.plan", itemName, targetCount, plan.summarize()));
                        stepIndex = 0;
                        freeInvAttemptedForStep = false;
                        advanceToNextStep(ctx);
                    }
            );
            return true;
        }

        chat(mc, "§b[ChunkVault] " + Lang.s("bot.univ.plan",
                VanillaRecipeCatalog.get().displayName(targetItemId), targetCount, plan.summarize()));
        stepIndex = 0;
        freeInvAttemptedForStep = false;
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
            case STASH_SHULKER -> tickStashShulkerStep(mc, cfg, ctx);
            case FREE_INVENTORY -> tickFreeInventoryStep(mc, cfg, ctx);
            case FETCH_STEP -> tickFetchStep(mc, cfg, ctx);
            case ESCAPE_BASE_ZONE -> tickEscapeBaseZone(mc, cfg, ctx);
            case MINE_STEP -> tickMineStep(mc, cfg, ctx);
            case PLACE_WORKSTATION -> tickPlaceWorkstation(mc, cfg, ctx);
            case CRAFT_STEP -> tickCraftStep(mc, ctx);
            case SMELT_STEP -> tickSmeltStep(mc, ctx);
            case SMITH_STEP -> tickSmithStep(mc, ctx);
            case DEPOSIT_STEP -> tickDepositStep(mc);
            default -> {}
        }

        if (phase == Phase.DONE) return BotTask.Status.SUCCEEDED;
        if (phase == Phase.FAILED) {
            closeOpenMenu(mc);
            return BotTask.Status.FAILED;
        }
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
        String name = VanillaRecipeCatalog.get().displayName(targetItemId);
        return switch (phase) {
            case WAITING_APPROVAL -> Lang.s("bot.state.waiting_approval");
            case TRANSIT_DIM -> Lang.s("bot.quartz.transit_nether");
            case TRAVEL_TO_TARGET -> name + " -> ...";
            case STASH_SHULKER, FREE_INVENTORY -> Lang.s("bot.univ.status_deposit", name);
            case FETCH_STEP -> Lang.s("bot.univ.status_fetch", name);
            case ESCAPE_BASE_ZONE, MINE_STEP -> {
                String resName = currentStep() instanceof ResourcePlanner.MineResource mr
                        ? VanillaRecipeCatalog.get().displayName(mr.itemId())
                        : name;
                yield Lang.s("bot.univ.status_mine", resName);
            }
            case PLACE_WORKSTATION -> Lang.s("bot.univ.status_place", name);
            case CRAFT_STEP -> Lang.s("bot.univ.status_craft", name);
            case SMELT_STEP -> Lang.s("bot.univ.status_smelt", name);
            case SMITH_STEP -> Lang.s("bot.univ.status_smith", name);
            case DEPOSIT_STEP -> Lang.s("bot.univ.status_deposit", name);
            default -> name + " (" + collectedCount() + "/" + targetCount + ")";
        };
    }

    @Override
    public int collectedCount() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || targetItemId.isEmpty()) return 0;
        return Math.max(0, BotInventoryHelper.countItemById(mc.player, targetItemId) - initialTargetInvCount);
    }

    private ResourcePlanner.PlanStep currentStep() {
        if (plan == null || stepIndex < 0 || stepIndex >= plan.steps().size()) return null;
        return plan.steps().get(stepIndex);
    }

    private void completeCurrentStep(BotContext ctx) {
        stepIndex++;
        freeInvAttemptedForStep = false;
        advanceToNextStep(ctx);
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
            completeCurrentStep(ctx);
        }
    }

    // --- Auto Inventory Unload (1. Shulker Stash on spot -> 2. Base Buffer Chest) ---

    private boolean tryStartFreeInventory(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, Phase resumePhase) {
        if (freeInvAttemptedForStep || mc == null || mc.player == null || mc.level == null) {
            return false;
        }
        Set<String> protectedIds = collectPlanProtectedItemIds();
        if (!hasUnloadableMainInvItem(mc.player, protectedIds)) {
            return false;
        }

        freeInvAttemptedForStep = true;
        phaseAfterFreeInv = resumePhase;

        // Priority 1: stash non-essential clutter into a buffer shulker right here (no flight needed).
        if (BotInventoryHelper.findBufferShulkerSlot(mc.player) >= 0
                && BotInventoryHelper.findAnyPickaxeSlot(mc.player) >= 0) {
            shulkerStasher.start(cfg.botChestClickDelay(), s -> isSafeToUnload(s, protectedIds));
            if (shulkerStasher.state() != BotShulkerStasher.State.FAILED) {
                chat(mc, "§e[ChunkVault] Инвентарь почти полон — убираю лишние вещи в буферный шалкер...");
                phase = Phase.STASH_SHULKER;
                stateTicks = 0;
                return true;
            }
            shulkerStasher.reset();
        }

        // Priority 2: fly/return to base buffer chests.
        return startBaseChestFreeInventory(mc, cfg, ctx, protectedIds);
    }

    private boolean startBaseChestFreeInventory(
            Minecraft mc,
            ChunkVaultSettings cfg,
            BotContext ctx,
            Set<String> protectedIds
    ) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        String curDim = mc.level.dimension().identifier().toString();

        if (!curDim.equals(baseDim)) {
            if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                chat(mc, "§e[ChunkVault] Инвентарь почти полон — возвращаюсь на базу для разгрузки лишних вещей");
                phase = Phase.TRANSIT_DIM;
                phaseAfterTransit = Phase.FREE_INVENTORY;
                stateTicks = 0;
                return true;
            }
            return false;
        }

        return beginFreeInventoryInBaseDim(mc, cfg, ctx, protectedIds);
    }

    private boolean beginFreeInventoryInBaseDim(
            Minecraft mc,
            ChunkVaultSettings cfg,
            BotContext ctx,
            Set<String> protectedIds
    ) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        BlockPos playerPos = mc.player.blockPosition();
        List<BlockPos> bufferRanked = WoodcutterBot.rankChestsForBase(
                base.bufferChests, playerPos, java.util.Set.of(), base.beds, java.util.Set.of(), true, 12);
        List<BlockPos> depositRanked = WoodcutterBot.rankChestsForBase(
                base.depositChests, playerPos, java.util.Set.of(), base.beds, java.util.Set.of(), false, 12);
        List<BlockPos> chests = WoodcutterBot.prioritizeBufferThenDeposit(bufferRanked, depositRanked);

        if (chests.isEmpty()) {
            return false;
        }

        BlockPos first = chests.get(0);
        if (TravelService.chooseTravelMode(mc, cfg, first, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                && ctx.travel().startElytraGoto(mc, cfg, first, true)) {
            chat(mc, "§e[ChunkVault] Инвентарь почти полон — лечу к буферному сундуку для разгрузки");
            pendingTravelDest = first;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = Phase.FREE_INVENTORY;
            stateTicks = 0;
            return true;
        }

        chat(mc, "§e[ChunkVault] Разгружаю лишние вещи из основного инвентаря в буферный сундук...");
        // mainInvOnly = true: never touches hotbar slots (0..8)
        depositor.start(chests, s -> isSafeToUnload(s, protectedIds), cfg.botChestClickDelay(), true);
        phase = Phase.FREE_INVENTORY;
        stateTicks = 0;
        return true;
    }

    private void tickStashShulkerStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        BotShulkerStasher.State st = shulkerStasher.tick();
        if (!shulkerStasher.isFinished()) return;

        int moved = shulkerStasher.movedTotal();
        shulkerStasher.reset();

        // If shulker stash failed or freed too little space, fall back to base buffer chests.
        if ((st == BotShulkerStasher.State.FAILED || moved == 0 || countEmptyPlayerSlots(mc.player) < 2)
                && hasUnloadableMainInvItem(mc.player, collectPlanProtectedItemIds())) {
            if (startBaseChestFreeInventory(mc, cfg, ctx, collectPlanProtectedItemIds())) {
                return;
            }
        }

        resumeAfterFreeInventory(mc, cfg, ctx);
    }

    private void tickFreeInventoryStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        depositor.tick();
        if (!depositor.isFinished()) return;

        depositor.reset();
        resumeAfterFreeInventory(mc, cfg, ctx);
    }

    private void resumeAfterFreeInventory(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        Phase resume = phaseAfterFreeInv;
        phaseAfterFreeInv = Phase.IDLE;
        switch (resume) {
            case FETCH_STEP -> beginFetchStep(mc, cfg, ctx, (ResourcePlanner.FetchFromBase) currentStep());
            case MINE_STEP -> beginMineStep(mc, cfg, ctx, (ResourcePlanner.MineResource) currentStep());
            default -> advanceToNextStep(ctx);
        }
    }

    private Set<String> collectPlanProtectedItemIds() {
        Set<String> ids = new HashSet<>();
        if (targetItemId != null && !targetItemId.isEmpty()) {
            ids.add(targetItemId);
        }
        if (plan == null) return ids;
        for (int i = Math.max(0, stepIndex); i < plan.steps().size(); i++) {
            ResourcePlanner.PlanStep st = plan.steps().get(i);
            if (st instanceof ResourcePlanner.FetchFromBase f) {
                ids.add(f.itemId());
            } else if (st instanceof ResourcePlanner.MineResource m) {
                ids.add(m.itemId());
            } else if (st instanceof ResourcePlanner.PlaceWorkstation p) {
                ids.add(p.blockItemId());
            } else if (st instanceof ResourcePlanner.CraftItem c) {
                ids.add(c.recipe().outputItemId());
                ids.addAll(c.slotItemIds().values());
            } else if (st instanceof ResourcePlanner.SmeltItem s) {
                ids.add(s.inputItemId());
                ids.add(s.outputItemId());
                ids.add(s.fuelItemId());
            } else if (st instanceof ResourcePlanner.SmithItem sm) {
                ids.add(sm.templateItemId());
                ids.add(sm.baseItemId());
                ids.add(sm.additionItemId());
                ids.add(sm.outputItemId());
            }
        }
        return ids;
    }

    private static boolean isSafeToUnload(ItemStack s, Set<String> protectedIds) {
        if (s == null || s.isEmpty()) return false;
        if (s.isDamageableItem() || s.isEnchanted()) return false;
        if (s.get(DataComponents.FOOD) != null) return false;
        if (ContainerContentReader.isShulkerStack(s)) return false;

        Item item = s.getItem();
        if (item == Items.TOTEM_OF_UNDYING
                || item == Items.FIREWORK_ROCKET
                || item == Items.ENDER_PEARL
                || item == Items.ENDER_CHEST
                || item == Items.WATER_BUCKET
                || item == Items.LAVA_BUCKET
                || item == Items.MILK_BUCKET
                || item == Items.BUCKET
                || item == Items.WIND_CHARGE
                || item == Items.EXPERIENCE_BOTTLE
                || item == Items.POTION
                || item == Items.SPLASH_POTION
                || item == Items.LINGERING_POTION) {
            return false;
        }

        String id = BuiltInRegistries.ITEM.getKey(item).toString();
        if (id.endsWith("_smithing_template")) return false;
        return !protectedIds.contains(id);
    }

    private static boolean hasUnloadableMainInvItem(LocalPlayer player, Set<String> protectedIds) {
        if (player == null) return false;
        Inventory inv = player.getInventory();
        for (int i = 9; i < 36; i++) {
            if (isSafeToUnload(inv.getItem(i), protectedIds)) {
                return true;
            }
        }
        return false;
    }

    private static int countEmptyPlayerSlots(LocalPlayer player) {
        if (player == null) return 0;
        Inventory inv = player.getInventory();
        int empty = 0;
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) empty++;
        }
        return empty;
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
            failStep(mc, "Не удалось перейти в измерение базы (" + baseDim + ") за ресурсом: "
                    + VanillaRecipeCatalog.get().displayName(fetch.itemId()));
            return;
        }

        // Proactively free inventory space before fetching (so both direct fetch and shulker unpacking succeed).
        if (countEmptyPlayerSlots(mc.player) < 3 && tryStartFreeInventory(mc, cfg, ctx, Phase.FETCH_STEP)) {
            return;
        }

        Item target = BotInventoryHelper.itemById(fetch.itemId());
        if (target == null) {
            failStep(mc, "Неизвестный предмет для забора со склада: " + fetch.itemId());
            return;
        }

        // maxDistance = 0 (unlimited within base zones) so chests are still found
        // when exiting a Nether portal > 256 blocks away from the base.
        List<BlockPos> chests = StorageService.get().findBaseStorageChests(
                mc, s -> !s.isEmpty() && s.is(target), 0);
        if (chests.isEmpty()) {
            tryReplanWithoutStorageItem(mc, cfg, ctx, fetch.itemId(), 0, fetch.count(),
                    "на складе базы не найден сундук с предметом");
            return;
        }

        BlockPos first = chests.get(0);
        if (TravelService.chooseTravelMode(mc, cfg, first, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                && ctx.travel().startElytraGoto(mc, cfg, first, true)) {
            pendingTravelDest = first;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = Phase.FETCH_STEP;
            stateTicks = 0;
            return;
        }

        fetcher.start(chests, s -> !s.isEmpty() && s.is(target), fetch.count(), cfg.botChestClickDelay());
        phase = Phase.FETCH_STEP;
        stateTicks = 0;
    }

    private void beginMineStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, ResourcePlanner.MineResource mine) {
        if (countEmptyPlayerSlots(mc.player) < 1 && tryStartFreeInventory(mc, cfg, ctx, Phase.MINE_STEP)) {
            return;
        }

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
        MaintenanceService.get().prepareForGroundWork(mc, cfg);

        BaseAreaStore.BaseState base = BaseAreaStore.state();
        if (base.isProtectedWithMargin(mc.player.blockPosition(), curDim, mineEscapeMargin)) {
            BlockPos escapeDest = pickSafeMiningOrigin(mc, curDim, base, mine, mineEscapeMargin);
            if (escapeDest == null) {
                failStep(mc, "Не найдена безопасная точка для добычи за пределами базы");
                return;
            }
            if (TravelService.chooseTravelMode(mc, cfg, escapeDest, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                    && ctx.travel().startElytraGoto(mc, cfg, escapeDest, true)) {
                pendingTravelDest = escapeDest;
                phase = Phase.TRAVEL_TO_TARGET;
                phaseAfterTravel = Phase.MINE_STEP;
                stateTicks = 0;
                return;
            }
            pendingEscapePos = escapeDest;
            phase = Phase.ESCAPE_BASE_ZONE;
            stateTicks = 0;
            return;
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
            failStep(mc, "Не удалось перейти в измерение базы для установки: "
                    + VanillaRecipeCatalog.get().displayName(place.blockItemId()));
            return;
        }

        BlockPos baseAnchor = pickBaseWorkAnchor(base, mc.player.blockPosition());
        if (baseAnchor != null
                && mc.player.blockPosition().distSqr(baseAnchor) > 48.0 * 48.0
                && TravelService.chooseTravelMode(mc, cfg, baseAnchor, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                && ctx.travel().startElytraGoto(mc, cfg, baseAnchor, true)) {
            pendingTravelDest = baseAnchor;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = Phase.PLACE_WORKSTATION;
            stateTicks = 0;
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
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        BlockPos tablePos = null;
        if (craft.requiresTable()) {
            String curDim = mc.level.dimension().identifier().toString();
            if (!curDim.equals(baseDim)) {
                if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                    phase = Phase.TRANSIT_DIM;
                    phaseAfterTransit = Phase.CRAFT_STEP;
                    stateTicks = 0;
                    return;
                }
                failStep(mc, "Не удалось перейти в измерение базы к верстаку");
                return;
            }
            tablePos = findWorkstationPos(mc, base.craftingTables, Blocks.CRAFTING_TABLE, baseDim);
            if (tablePos == null) {
                failStep(mc, "Не найден верстак на базе для крафта "
                        + VanillaRecipeCatalog.get().displayName(craft.recipe().outputItemId()));
                return;
            }
            if (TravelService.chooseTravelMode(mc, cfg, tablePos, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                    && ctx.travel().startElytraGoto(mc, cfg, tablePos, true)) {
                pendingTravelDest = tablePos;
                phase = Phase.TRAVEL_TO_TARGET;
                phaseAfterTravel = Phase.CRAFT_STEP;
                stateTicks = 0;
                return;
            }
        }

        crafter.start(craft.recipe(), craft.batches(), craft.requiresTable(), craft.slotItemIds(), tablePos, cfg.botChestClickDelay());
        if (crafter.state() == BotAutoCrafter.State.FAILED) {
            String reason = crafter.failReason();
            crafter.reset();
            failStep(mc, "Ошибка крафта: " + (reason.isEmpty() ? VanillaRecipeCatalog.get().displayName(craft.recipe().outputItemId()) : reason));
            return;
        }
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
            failStep(mc, "Не удалось перейти в измерение базы к печи");
            return;
        }
        BlockPos furnacePos = findWorkstationPos(mc, base.furnaces, Blocks.FURNACE, baseDim);
        if (furnacePos == null) {
            failStep(mc, "Не найдена печь на базе");
            return;
        }
        if (TravelService.chooseTravelMode(mc, cfg, furnacePos, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                && ctx.travel().startElytraGoto(mc, cfg, furnacePos, true)) {
            pendingTravelDest = furnacePos;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = Phase.SMELT_STEP;
            stateTicks = 0;
            return;
        }

        smelter.start(smelt.inputItemId(), smelt.outputItemId(), smelt.count(),
                smelt.fuelItemId(), smelt.fuelCount(), furnacePos, cfg.botChestClickDelay());
        if (smelter.state() == BotAutoSmelter.State.FAILED) {
            String reason = smelter.failReason();
            smelter.reset();
            failStep(mc, "Ошибка переплавки: " + (reason.isEmpty() ? "неизвестная причина" : reason));
            return;
        }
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
            failStep(mc, "Не удалось перейти в измерение базы к кузнечному столу");
            return;
        }
        BlockPos smithingPos = findWorkstationPos(mc, base.smithingTables, Blocks.SMITHING_TABLE, baseDim);
        if (smithingPos == null) {
            failStep(mc, "Не найден кузнечный стол на базе");
            return;
        }
        if (TravelService.chooseTravelMode(mc, cfg, smithingPos, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                && ctx.travel().startElytraGoto(mc, cfg, smithingPos, true)) {
            pendingTravelDest = smithingPos;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = Phase.SMITH_STEP;
            stateTicks = 0;
            return;
        }

        smither.start(smith.templateItemId(), smith.baseItemId(), smith.additionItemId(),
                smith.outputItemId(), smith.count(), smithingPos, cfg.botChestClickDelay());
        if (smither.state() == BotAutoSmither.State.FAILED) {
            String reason = smither.failReason();
            smither.reset();
            failStep(mc, "Ошибка улучшения на кузнечном столе: " + (reason.isEmpty() ? "неизвестная причина" : reason));
            return;
        }
        phase = Phase.SMITH_STEP;
        stateTicks = 0;
    }

    private void startFinalDeposit(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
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

        BlockPos playerPos = mc.player.blockPosition();
        List<BlockPos> bufferRanked = WoodcutterBot.rankChestsForBase(
                base.bufferChests, playerPos, java.util.Set.of(), base.beds, java.util.Set.of(), true, 12);
        List<BlockPos> depositRanked = WoodcutterBot.rankChestsForBase(
                base.depositChests, playerPos, java.util.Set.of(), base.beds, java.util.Set.of(), false, 12);
        List<BlockPos> chests = WoodcutterBot.prioritizeBufferThenDeposit(bufferRanked, depositRanked);

        if (chests.isEmpty()) {
            finishDone(mc);
            return;
        }

        BlockPos first = chests.get(0);
        if (TravelService.chooseTravelMode(mc, cfg, first, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                && ctx.travel().startElytraGoto(mc, cfg, first, true)) {
            pendingTravelDest = first;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = Phase.DEPOSIT_STEP;
            stateTicks = 0;
            return;
        }

        Item targetItem = BotInventoryHelper.itemById(targetItemId);
        if (targetItem == null) {
            finishDone(mc);
            return;
        }
        depositor.start(chests, s -> !s.isEmpty() && s.is(targetItem), cfg.botChestClickDelay());
        phase = Phase.DEPOSIT_STEP;
        stateTicks = 0;
    }

    private void finishDone(Minecraft mc) {
        chat(mc, "§a[ChunkVault] " + Lang.s("bot.univ.done",
                VanillaRecipeCatalog.get().displayName(targetItemId), collectedCount()));
        phase = Phase.DONE;
    }

    private void failStep(Minecraft mc, String message) {
        closeOpenMenu(mc);
        if (message != null && !message.isEmpty()) {
            chat(mc, "§c[ChunkVault] " + message);
        }
        phase = Phase.FAILED;
    }

    private void tryReplanWithoutStorageItem(
            Minecraft mc,
            ChunkVaultSettings cfg,
            BotContext ctx,
            String failedItemId,
            int taken,
            int needed,
            String reason
    ) {
        String itemName = VanillaRecipeCatalog.get().displayName(failedItemId);
        String details = (reason != null && !reason.isEmpty()) ? " — " + reason : "";
        boolean invFull = reason != null && reason.contains("инвентарь полон");

        if (invFull && tryStartFreeInventory(mc, cfg, ctx, Phase.FETCH_STEP)) {
            return;
        }

        if (invFull || replanAttempts >= MAX_REPLAN_ATTEMPTS || !excludedStorageItems.add(failedItemId)) {
            failStep(mc, "Не удалось забрать со склада: " + itemName
                    + " (взято " + taken + "/" + needed + ")" + details);
            return;
        }

        Map<String, Integer> inv = BotInventoryHelper.snapshotInventoryCounts(mc.player);
        Map<String, Integer> storage = buildFilteredStorageMap(mc);
        ResourcePlanner.Capabilities caps = snapshotCapabilities(mc);
        ResourcePlanner.CraftingPlan replanned = ResourcePlanner.plan(targetItemId, targetCount, inv, storage, caps);

        if (!replanned.isFeasible()) {
            String unobtainable = replanned.unobtainable().isEmpty()
                    ? itemName
                    : VanillaRecipeCatalog.get().displayName(replanned.unobtainable().get(0));
            failStep(mc, "Не удалось забрать со склада: " + itemName
                    + " (взято " + taken + "/" + needed + ")" + details
                    + "; добыть с нуля невозможно (нет: " + unobtainable + ")");
            return;
        }

        replanAttempts++;
        plan = replanned;
        stepIndex = 0;
        freeInvAttemptedForStep = false;
        pendingTravelDest = null;
        pendingEscapePos = null;
        pendingPlacePos = null;
        chat(mc, "§e[ChunkVault] Не удалось забрать со склада " + itemName
                + " (" + taken + "/" + needed + ")" + details
                + " -> переплан: " + plan.summarize());
        advanceToNextStep(ctx);
    }

    private Map<String, Integer> buildFilteredStorageMap(Minecraft mc) {
        if (!storageAllowed || mc == null || mc.level == null) {
            return Map.of();
        }
        Map<String, Integer> storage = new HashMap<>(StorageService.get().countItemsInBaseStorage(mc.level));
        storage.keySet().removeAll(excludedStorageItems);
        return storage;
    }

    private ResourcePlanner.Capabilities snapshotCapabilities(Minecraft mc) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        boolean hasSilk = BotInventoryHelper.hasSilkTouchPickaxe(mc.player);
        boolean hasTable = findWorkstationPos(mc, base.craftingTables, Blocks.CRAFTING_TABLE, baseDim) != null;
        boolean hasFurnace = findWorkstationPos(mc, base.furnaces, Blocks.FURNACE, baseDim) != null;
        boolean hasSmithingTable = findWorkstationPos(mc, base.smithingTables, Blocks.SMITHING_TABLE, baseDim) != null;
        return new ResourcePlanner.Capabilities(hasSilk, hasTable, hasFurnace, hasSmithingTable);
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
            switch (next) {
                case FREE_INVENTORY -> {
                    if (!beginFreeInventoryInBaseDim(mc, ctx.settings(), ctx, collectPlanProtectedItemIds())) {
                        resumeAfterFreeInventory(mc, ctx.settings(), ctx);
                    }
                }
                case FETCH_STEP -> beginFetchStep(mc, ctx.settings(), ctx, (ResourcePlanner.FetchFromBase) currentStep());
                case MINE_STEP -> beginMineStep(mc, ctx.settings(), ctx, (ResourcePlanner.MineResource) currentStep());
                case PLACE_WORKSTATION -> beginPlaceWorkstation(mc, ctx.settings(), ctx, (ResourcePlanner.PlaceWorkstation) currentStep());
                case CRAFT_STEP -> beginCraftStep(mc, ctx.settings(), ctx, (ResourcePlanner.CraftItem) currentStep());
                case SMELT_STEP -> beginSmeltStep(mc, ctx.settings(), ctx, (ResourcePlanner.SmeltItem) currentStep());
                case SMITH_STEP -> beginSmithStep(mc, ctx.settings(), ctx, (ResourcePlanner.SmithItem) currentStep());
                case DEPOSIT_STEP -> startFinalDeposit(mc, ctx.settings(), ctx);
                default -> advanceToNextStep(ctx);
            }
        } else if (ps == TravelService.PortalState.FAILED) {
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.portal_failed"));
            phase = Phase.FAILED;
        }
    }

    private void tickTravelToTarget(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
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
            switch (next) {
                case FREE_INVENTORY -> {
                    if (!beginFreeInventoryInBaseDim(mc, cfg, ctx, collectPlanProtectedItemIds())) {
                        resumeAfterFreeInventory(mc, cfg, ctx);
                    }
                }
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
    }

    private void tickFetchStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        BotStorageFetcher.State st = fetcher.tick();
        if (!fetcher.isFinished()) return;

        if (currentStep() instanceof ResourcePlanner.FetchFromBase fetch) {
            int taken = fetcher.getTakenCount();
            if (st != BotStorageFetcher.State.DONE || taken < fetch.count()) {
                String reason = fetcher.failReason();
                fetcher.reset();
                tryReplanWithoutStorageItem(mc, cfg, ctx, fetch.itemId(), taken, fetch.count(), reason);
                return;
            }
        }
        completeCurrentStep(ctx);
    }

    private void tickEscapeBaseZone(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        String curDim = mc.level.dimension().identifier().toString();
        if (!BaseAreaStore.state().isProtectedWithMargin(mc.player.blockPosition(), curDim, Math.max(24, mineEscapeMargin - 8))) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            phase = Phase.MINE_STEP;
            stateTicks = 0;
            return;
        }
        if (pendingEscapePos == null || stateTicks > 600) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            failStep(mc, "Не удалось выйти за пределы защищённой зоны базы для добычи");
            return;
        }
        if (mc.player.distanceToSqr(Vec3.atCenterOf(pendingEscapePos)) <= 100.0) {
            if (BotDirectWalker.walkToward(mc.player, mc.level, Vec3.atCenterOf(pendingEscapePos), 2.0)
                    == BotDirectWalker.WalkResult.STUCK && !BaritoneBridge.isBusy()) {
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(pendingEscapePos, 2);
            }
        } else {
            BotDirectWalker.stop();
            if (!BaritoneBridge.isBusy()) {
                BaritoneBridge.gotoNear(pendingEscapePos, 2);
            }
        }
    }

    private void tickMineStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        if (!(currentStep() instanceof ResourcePlanner.MineResource mine)) {
            completeCurrentStep(ctx);
            return;
        }

        // Auto-unload if inventory becomes completely full during mining.
        if (countEmptyPlayerSlots(mc.player) == 0 && !freeInvAttemptedForStep) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            mineBaritoneStarted = false;
            if (tryStartFreeInventory(mc, cfg, ctx, Phase.MINE_STEP)) {
                return;
            }
        }

        // Guard: if Baritone walks back toward the protected base (e.g. targeting wooden walls),
        // immediately abort mining and push further away from the base.
        String curDim = mc.level.dimension().identifier().toString();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        if (base.isProtectedWithMargin(mc.player.blockPosition(), curDim, 12)) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            mineBaritoneStarted = false;
            mineEscapeMargin = Math.min(192, mineEscapeMargin + 48);
            BlockPos escapeDest = pickSafeMiningOrigin(mc, curDim, base, mine, mineEscapeMargin);
            if (escapeDest == null) {
                failStep(mc, "Baritone пытается копать внутри базы; отойди дальше от базы или задай точку леса");
                return;
            }
            if (TravelService.chooseTravelMode(mc, cfg, escapeDest, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                    && ctx.travel().startElytraGoto(mc, cfg, escapeDest, true)) {
                pendingTravelDest = escapeDest;
                phase = Phase.TRAVEL_TO_TARGET;
                phaseAfterTravel = Phase.MINE_STEP;
                stateTicks = 0;
                return;
            }
            pendingEscapePos = escapeDest;
            phase = Phase.ESCAPE_BASE_ZONE;
            stateTicks = 0;
            return;
        }

        int curCount = BotInventoryHelper.countItemById(mc.player, mine.itemId());
        if (curCount >= mineGoalInvCount) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            mineBaritoneStarted = false;
            mineEscapeMargin = 48;
            completeCurrentStep(ctx);
            return;
        }

        selectBestToolForMine(mc, cfg, mine);

        if (!mineBaritoneStarted) {
            List<Block> blocks = new ArrayList<>();
            for (String bId : mine.blockIds()) {
                Block b = BotInventoryHelper.blockById(bId);
                if (b != null) blocks.add(b);
            }
            if (blocks.isEmpty()) {
                failStep(mc, "Не найдены блоки для добычи: " + VanillaRecipeCatalog.get().displayName(mine.itemId()));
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
                failStep(mc, "Baritone не смог запустить добычу: " + VanillaRecipeCatalog.get().displayName(mine.itemId()));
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
                if (BotInventoryHelper.countItemById(mc.player, mine.itemId()) >= mineGoalInvCount) {
                    mineEscapeMargin = 48;
                    completeCurrentStep(ctx);
                } else if (stateTicks > 600) {
                    failStep(mc, "Не удалось добыть нужное количество: "
                            + VanillaRecipeCatalog.get().displayName(mine.itemId()));
                }
            }
        }
    }

    private void tickPlaceWorkstation(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        if (!(currentStep() instanceof ResourcePlanner.PlaceWorkstation place)) {
            completeCurrentStep(ctx);
            return;
        }
        Block targetBlock = switch (place.blockItemId()) {
            case "minecraft:furnace" -> Blocks.FURNACE;
            case "minecraft:smithing_table" -> Blocks.SMITHING_TABLE;
            default -> Blocks.CRAFTING_TABLE;
        };
        String dim = mc.level.dimension().identifier().toString();
        BaseAreaStore.BaseState base = BaseAreaStore.state();

        // Already placed?
        if (pendingPlacePos != null && mc.level.getBlockState(pendingPlacePos).is(targetBlock)) {
            if (targetBlock == Blocks.FURNACE) base.addFurnace(pendingPlacePos, dim);
            else if (targetBlock == Blocks.SMITHING_TABLE) base.addSmithingTable(pendingPlacePos, dim);
            else base.addCraftingTable(pendingPlacePos, dim);
            completeCurrentStep(ctx);
            return;
        }

        BlockPos nearbyExisting = findNearbyBlock(mc.level, mc.player.blockPosition(), targetBlock, 8);
        if (nearbyExisting != null) {
            if (targetBlock == Blocks.FURNACE) base.addFurnace(nearbyExisting, dim);
            else if (targetBlock == Blocks.SMITHING_TABLE) base.addSmithingTable(nearbyExisting, dim);
            else base.addCraftingTable(nearbyExisting, dim);
            completeCurrentStep(ctx);
            return;
        }

        if (pendingPlacePos == null) {
            pendingPlacePos = findPlacementSpotNearPlayer(mc.level, mc.player);
            if (pendingPlacePos == null) {
                failStep(mc, "Нет свободного места для установки: "
                        + VanillaRecipeCatalog.get().displayName(place.blockItemId()));
                return;
            }
        }

        int itemSlot = BotInventoryHelper.findItemSlotById(mc.player, place.blockItemId());
        if (itemSlot < 0) {
            failStep(mc, "В инвентаре нет блока для установки: "
                    + VanillaRecipeCatalog.get().displayName(place.blockItemId()));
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
            failStep(mc, "Не удалось установить блок: "
                    + VanillaRecipeCatalog.get().displayName(place.blockItemId()));
        }
    }

    private void tickCraftStep(Minecraft mc, BotContext ctx) {
        BotAutoCrafter.State st = crafter.tick();
        if (!crafter.isFinished()) return;
        if (st == BotAutoCrafter.State.FAILED) {
            String reason = crafter.failReason();
            crafter.reset();
            failStep(mc, "Ошибка крафта: " + (reason.isEmpty() ? "неизвестная причина" : reason));
            return;
        }
        completeCurrentStep(ctx);
    }

    private void tickSmeltStep(Minecraft mc, BotContext ctx) {
        BotAutoSmelter.State st = smelter.tick();
        if (!smelter.isFinished()) return;
        if (st == BotAutoSmelter.State.FAILED) {
            String reason = smelter.failReason();
            smelter.reset();
            failStep(mc, "Ошибка переплавки: " + (reason.isEmpty() ? "неизвестная причина" : reason));
            return;
        }
        completeCurrentStep(ctx);
    }

    private void tickSmithStep(Minecraft mc, BotContext ctx) {
        BotAutoSmither.State st = smither.tick();
        if (!smither.isFinished()) return;
        if (st == BotAutoSmither.State.FAILED) {
            String reason = smither.failReason();
            smither.reset();
            failStep(mc, "Ошибка улучшения на кузнечном столе: " + (reason.isEmpty() ? "неизвестная причина" : reason));
            return;
        }
        completeCurrentStep(ctx);
    }

    private void tickDepositStep(Minecraft mc) {
        BotChestDepositor.State st = depositor.tick();
        if (!depositor.isFinished()) return;
        if (st == BotChestDepositor.State.FAILED) {
            depositor.reset();
            failStep(mc, "Не удалось сложить результат в сундук склада");
            return;
        }
        finishDone(mc);
    }

    // --- Helpers ---

    private void resetAllHelpers() {
        fetcher.reset();
        depositor.reset();
        shulkerStasher.reset();
        crafter.reset();
        smelter.reset();
        smither.reset();
        safety.reset();
        CombatGuard.reset();
        plan = null;
        stepIndex = 0;
        phaseAfterTransit = Phase.IDLE;
        phaseAfterTravel = Phase.IDLE;
        phaseAfterFreeInv = Phase.IDLE;
        freeInvAttemptedForStep = false;
        excludedStorageItems.clear();
        storageAllowed = true;
        replanAttempts = 0;
        mineEscapeMargin = 48;
        mineBaritoneStarted = false;
        mineIdleTicks = 0;
        stateTicks = 0;
        pendingTravelDest = null;
        pendingEscapePos = null;
        pendingPlacePos = null;
        combatPauseLogged = false;
    }

    private void cleanupActiveControllers(Minecraft mc) {
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        BaritoneBridge.restoreAllMiningSettings();
        closeOpenMenu(mc);
        if (mc != null) {
            TravelService.get().resetPortalTransit();
        }
    }

    private static void closeOpenMenu(Minecraft mc) {
        if (mc != null && mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
            mc.player.closeContainer();
        }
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

    private static BlockPos findWorkstationPos(Minecraft mc, List<BlockPos> saved, Block expectedBlock, String baseDim) {
        if (mc == null || mc.level == null || mc.player == null) return null;
        String curDim = mc.level.dimension().identifier().toString();
        String effectiveBaseDim = baseDim != null ? baseDim : "minecraft:overworld";
        boolean inBaseDim = curDim.equals(effectiveBaseDim);

        if (!inBaseDim) {
            if (saved != null) {
                for (BlockPos p : saved) {
                    if (p != null) return p;
                }
            }
            return null;
        }

        BlockPos origin = mc.player.blockPosition();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;

        if (saved != null) {
            for (BlockPos p : saved) {
                if (p == null) continue;
                if (mc.level.isLoaded(p) && !mc.level.getBlockState(p).is(expectedBlock)) {
                    continue;
                }
                double score = workstationScore(origin, p);
                if (score < bestScore) {
                    bestScore = score;
                    best = p;
                }
            }
        }

        BlockPos nearby = findNearbyBlock(mc.level, origin, expectedBlock, 24);
        if (nearby != null && workstationScore(origin, nearby) < bestScore) {
            best = nearby;
        }
        return best;
    }

    private static double workstationScore(BlockPos origin, BlockPos candidate) {
        double dx = candidate.getX() - origin.getX();
        double dy = candidate.getY() - origin.getY();
        double dz = candidate.getZ() - origin.getZ();
        // Strongly prefer workstations on the same floor/surface over underground basements.
        return dx * dx + dz * dz + (dy * dy) * 9.0;
    }

    private static BlockPos findNearbyBlock(ClientLevel level, BlockPos origin, Block block, int radius) {
        if (level == null || origin == null || block == null) return null;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -6; dy <= 6; dy++) {
                    m.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (level.getBlockState(m).is(block)) {
                        double d = m.distSqr(origin);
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

    private static BlockPos pickBaseWorkAnchor(BaseAreaStore.BaseState base, BlockPos fallback) {
        if (base.craftingTables != null && !base.craftingTables.isEmpty()) return base.craftingTables.get(0);
        if (base.furnaces != null && !base.furnaces.isEmpty()) return base.furnaces.get(0);
        if (base.depositChests != null && !base.depositChests.isEmpty()) return base.depositChests.get(0);
        if (base.bufferChests != null && !base.bufferChests.isEmpty()) return base.bufferChests.get(0);
        if (base.effectiveBedPos() != null) return base.effectiveBedPos();
        return fallback;
    }

    private static BlockPos pickSafeMiningOrigin(
            Minecraft mc,
            String dim,
            BaseAreaStore.BaseState base,
            ResourcePlanner.MineResource mine,
            int margin
    ) {
        if (mine.isWoodLog() && base.manualForestPos != null
                && !base.isProtectedWithMargin(base.manualForestPos, dim, 16)) {
            return base.manualForestPos;
        }
        return findNearestPosOutsideBase(mc.level, mc.player.blockPosition(), dim, base, margin);
    }

    private static BlockPos findNearestPosOutsideBase(
            ClientLevel level,
            BlockPos origin,
            String dim,
            BaseAreaStore.BaseState base,
            int margin
    ) {
        int safeMargin = Math.max(24, margin);
        for (int r = safeMargin; r <= 512; r += 16) {
            for (int[] dir : new int[][]{{r, 0}, {-r, 0}, {0, r}, {0, -r}, {r, r}, {-r, r}, {r, -r}, {-r, -r}}) {
                BlockPos p = new BlockPos(origin.getX() + dir[0], origin.getY(), origin.getZ() + dir[1]);
                if (!base.isProtectedWithMargin(p, dim, safeMargin)) {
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

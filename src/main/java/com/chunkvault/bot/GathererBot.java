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
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Universal {@link GatherStrategy} for any vanilla block/item or batch of items:
 * builds a unified dependency plan via {@link ResourcePlanner} (base storage fetch ->
 * Silk Touch check / raw mining -> auto furnace smelting with fuel -> workstation
 * auto-crafting & placement -> 2x2 / 3x3 crafting -> smithing -> deposit to base buffer),
 * with smart 2-tier inventory unloading, base-zone protection, surface-to-elytra switching,
 * and automatic replanning if a base chest fetch fails.
 */
public final class UniversalGatherStrategy implements GatherStrategy {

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

    private static final int MAX_REPLAN_ATTEMPTS = 8;
    private static final int BASE_MINE_ESCAPE_MARGIN = 48;

    private final BotStorageFetcher fetcher;
    private final BotChestDepositor depositor;
    private final BotShulkerStasher shulkerStasher;
    private final BotAutoCrafter crafter;
    private final BotAutoSmelter smelter;
    private final BotAutoSmither smither;
    private final BotSafety safety;

    private ResourcePlanner.CraftingPlan plan;
    private final List<ResourcePlanner.TargetItem> batchTargets = new ArrayList<>();
    private final Map<String, Integer> initialTargetCounts = new LinkedHashMap<>();
    private String targetItemId = "";
    private int targetCount;
    private int finalCollectedSnapshot = -1;

    private int stepIndex;
    private Phase phase = Phase.IDLE;
    private Phase phaseAfterTransit = Phase.IDLE;
    private Phase phaseAfterTravel = Phase.IDLE;
    private Phase phaseAfterUnload = Phase.IDLE;
    private BlockPos pendingTravelDest;
    private boolean travelWaitingForSurface;
    private int travelSurfaceTicks;
    private BlockPos pendingEscapePos;
    private BlockPos pendingPlacePos;

    private final Set<String> excludedStorageItems = new HashSet<>();
    private boolean storageAllowed = true;
    private int replanAttempts;
    private boolean unloadAttemptedForCurrentStep;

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
        if (request == null || request.variant() == null) return false;
        return startBatch(List.of(request), ctx);
    }

    /**
     * Starts a unified multi-item batch plan (e.g. a full tool/armor set queued together).
     */
    public boolean startBatch(List<GatherRequest> requests, BotContext ctx) {
        Minecraft mc = ctx.mc();
        if (mc == null || mc.player == null || mc.level == null || requests == null || requests.isEmpty()) {
            return false;
        }
        resetAllHelpers();

        Map<String, Integer> mergedTargets = new LinkedHashMap<>();
        for (GatherRequest req : requests) {
            if (req == null || req.variant() == null) continue;
            String norm = VanillaRecipeCatalog.normalizeId(req.variant());
            if (norm == null || norm.isEmpty()) continue;
            mergedTargets.merge(norm, Math.max(1, req.targetCount()), Integer::sum);
        }
        if (mergedTargets.isEmpty()) {
            return false;
        }

        targetCount = 0;
        for (Map.Entry<String, Integer> e : mergedTargets.entrySet()) {
            batchTargets.add(new ResourcePlanner.TargetItem(e.getKey(), e.getValue()));
            initialTargetCounts.put(e.getKey(), BotInventoryHelper.countItemById(mc.player, e.getKey()));
            if (targetItemId.isEmpty()) {
                targetItemId = e.getKey();
            }
            targetCount += e.getValue();
        }

        String storageMode = ctx.settings().botBaseStorageMode();
        storageAllowed = !"OFF".equals(storageMode);
        plan = buildPlan(mc, batchTargets, storageAllowed);
        if (!plan.isFeasible()) {
            String missing = plan.unobtainable().isEmpty()
                    ? displayOrderLabel()
                    : VanillaRecipeCatalog.get().displayName(plan.unobtainable().get(0));
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.univ.unobtainable", missing));
            phase = Phase.FAILED;
            return false;
        }

        boolean hasFetchStep = plan.steps().stream().anyMatch(st -> st instanceof ResourcePlanner.FetchFromBase);
        if ("ASK".equals(storageMode) && hasFetchStep) {
            String label = displayOrderLabel();
            phase = Phase.WAITING_APPROVAL;
            stateTicks = 0;
            BotApprovalManager.get().request(
                    BotApprovalManager.ActionType.TAKE_FROM_STORAGE,
                    "Взять ресурсы со склада базы (" + label + ")?",
                    "Разрешить = взять со склада | Отклонить = добыть с нуля",
                    () -> {
                        storageAllowed = true;
                        logPlan(mc);
                        stepIndex = 0;
                        advanceToNextStep(ctx);
                    },
                    () -> {
                        storageAllowed = false;
                        plan = buildPlan(mc, batchTargets, false);
                        if (!plan.isFeasible()) {
                            String missing = plan.unobtainable().isEmpty()
                                    ? displayOrderLabel()
                                    : VanillaRecipeCatalog.get().displayName(plan.unobtainable().get(0));
                            chat(mc, "§c[ChunkVault] " + Lang.s("bot.univ.unobtainable", missing));
                            phase = Phase.FAILED;
                            return;
                        }
                        logPlan(mc);
                        stepIndex = 0;
                        advanceToNextStep(ctx);
                    }
            );
            return true;
        }

        logPlan(mc);
        stepIndex = 0;
        advanceToNextStep(ctx);
        return phase != Phase.FAILED;
    }

    private void logPlan(Minecraft mc) {
        if (batchTargets.size() == 1) {
            chat(mc, "§b[ChunkVault] " + Lang.s("bot.univ.plan",
                    VanillaRecipeCatalog.get().displayName(targetItemId), targetCount, plan.summarize()));
        } else {
            chat(mc, "§b[ChunkVault] План для пачки (" + displayOrderLabel() + "): " + plan.summarize());
        }
    }

    private String displayOrderLabel() {
        if (batchTargets.size() <= 1) {
            return VanillaRecipeCatalog.get().displayName(targetItemId);
        }
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(3, batchTargets.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(", ");
            ResourcePlanner.TargetItem t = batchTargets.get(i);
            sb.append(VanillaRecipeCatalog.get().displayName(t.itemId())).append(" ×").append(t.count());
        }
        if (batchTargets.size() > limit) {
            sb.append(" +").append(batchTargets.size() - limit);
        }
        return sb.toString();
    }

    private ResourcePlanner.CraftingPlan buildPlan(
            Minecraft mc,
            List<ResourcePlanner.TargetItem> targets,
            boolean useStorage
    ) {
        Map<String, Integer> inv = BotInventoryHelper.snapshotInventoryCounts(mc.player);
        Map<String, Integer> storage = Map.of();
        if (useStorage) {
            Map<String, Integer> rawStorage = StorageService.get().countItemsInBaseStorage(mc.level);
            if (excludedStorageItems.isEmpty()) {
                storage = rawStorage;
            } else {
                Map<String, Integer> filtered = new HashMap<>(rawStorage);
                for (String ex : excludedStorageItems) {
                    filtered.remove(ex);
                }
                storage = filtered;
            }
        }
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        boolean hasSilk = BotInventoryHelper.hasSilkTouchPickaxe(mc.player);
        boolean hasTable = findWorkstationPos(mc, base.craftingTables, Blocks.CRAFTING_TABLE) != null;
        boolean hasFurnace = findWorkstationPos(mc, base.furnaces, Blocks.FURNACE) != null;
        boolean hasSmithingTable = findWorkstationPos(mc, base.smithingTables, Blocks.SMITHING_TABLE) != null;
        ResourcePlanner.Capabilities caps = new ResourcePlanner.Capabilities(hasSilk, hasTable, hasFurnace, hasSmithingTable);
        return ResourcePlanner.planBatch(targets, inv, storage, caps);
    }

    private List<ResourcePlanner.TargetItem> computeRemainingTargets(Minecraft mc) {
        List<ResourcePlanner.TargetItem> rem = new ArrayList<>();
        for (ResourcePlanner.TargetItem t : batchTargets) {
            int init = initialTargetCounts.getOrDefault(t.itemId(), 0);
            int have = Math.max(0, BotInventoryHelper.countItemById(mc.player, t.itemId()) - init);
            int left = t.count() - have;
            if (left > 0) {
                rem.add(new ResourcePlanner.TargetItem(t.itemId(), left));
            }
        }
        return rem;
    }

    private boolean tryReplanWithoutStorageItem(Minecraft mc, BotContext ctx, String failedItemId, String reason) {
        if (replanAttempts >= MAX_REPLAN_ATTEMPTS) {
            chat(mc, "§c[ChunkVault] Превышен лимит перепланирования (" + reason + ").");
            phase = Phase.FAILED;
            return false;
        }
        replanAttempts++;
        if (failedItemId != null && !failedItemId.isEmpty()) {
            excludedStorageItems.add(failedItemId);
        }
        List<ResourcePlanner.TargetItem> remaining = computeRemainingTargets(mc);
        if (remaining.isEmpty()) {
            startFinalDeposit(mc, ctx.settings(), ctx);
            return true;
        }
        ResourcePlanner.CraftingPlan replanned = buildPlan(mc, remaining, storageAllowed);
        if (!replanned.isFeasible()) {
            String missing = replanned.unobtainable().isEmpty()
                    ? displayOrderLabel()
                    : VanillaRecipeCatalog.get().displayName(replanned.unobtainable().get(0));
            chat(mc, "§c[ChunkVault] Не удалось перепланировать после сбоя (" + reason + "): недоступно " + missing);
            phase = Phase.FAILED;
            return false;
        }
        chat(mc, "§e[ChunkVault] Перепланирую без склада для "
                + VanillaRecipeCatalog.get().displayName(failedItemId)
                + " (" + reason + ") -> " + replanned.summarize());
        plan = replanned;
        stepIndex = 0;
        unloadAttemptedForCurrentStep = false;
        advanceToNextStep(ctx);
        return true;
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
            case STASH_SHULKER -> tickStashShulker(mc, cfg, ctx);
            case FREE_INVENTORY -> tickFreeInventory(mc, cfg, ctx);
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
        String name = displayOrderLabel();
        return switch (phase) {
            case WAITING_APPROVAL -> Lang.s("bot.state.waiting_approval");
            case TRANSIT_DIM -> Lang.s("bot.quartz.transit_nether");
            case TRAVEL_TO_TARGET -> name + " -> ...";
            case STASH_SHULKER -> "Разгрузка в шалкер (" + name + ")";
            case FREE_INVENTORY -> "Освобождение инвентаря (" + name + ")";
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
        if (finalCollectedSnapshot >= 0) {
            return finalCollectedSnapshot;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || batchTargets.isEmpty()) return 0;
        int sum = 0;
        for (ResourcePlanner.TargetItem t : batchTargets) {
            int init = initialTargetCounts.getOrDefault(t.itemId(), 0);
            sum += Math.max(0, BotInventoryHelper.countItemById(mc.player, t.itemId()) - init);
        }
        return sum;
    }

    private ResourcePlanner.PlanStep currentStep() {
        if (plan == null || stepIndex < 0 || stepIndex >= plan.steps().size()) return null;
        return plan.steps().get(stepIndex);
    }

    private void advanceToNextStep(BotContext ctx) {
        Minecraft mc = ctx.mc();
        ChunkVaultSettings cfg = ctx.settings();
        unloadAttemptedForCurrentStep = false;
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

    // --- Smart Surface + Elytra Travel Helper ---

    private boolean startSmartTravelTo(
            Minecraft mc,
            ChunkVaultSettings cfg,
            BotContext ctx,
            BlockPos dest,
            Phase nextPhase
    ) {
        if (dest == null) return false;
        if (TravelService.chooseTravelMode(mc, cfg, dest, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                && ctx.travel().startElytraGoto(mc, cfg, dest, true)) {
            pendingTravelDest = dest.immutable();
            travelWaitingForSurface = false;
            travelSurfaceTicks = 0;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = nextPhase;
            stateTicks = 0;
            return true;
        }
        // If deep underground in a mine while target is far away in Overworld and Elytra is ready,
        // walk out to the surface first and then automatically swap to Elytra and fly.
        if (TravelService.canUseElytraFromSurface(mc, cfg, dest)
                && TravelService.isDeepUnderSolidRoof(mc.level, mc.player)) {
            pendingTravelDest = dest.immutable();
            travelWaitingForSurface = true;
            travelSurfaceTicks = 0;
            phase = Phase.TRAVEL_TO_TARGET;
            phaseAfterTravel = nextPhase;
            stateTicks = 0;
            BaritoneBridge.saveAndApplyAllowBreak(true);
            BaritoneBridge.gotoNear(dest, 4);
            return true;
        }
        return false;
    }

    // --- Smart 2-Tier Inventory Unload (Shulker -> Base Buffer Chest) ---

    private boolean startSmartUnload(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx, Phase returnPhase) {
        Set<String> protectedIds = collectProtectedItemIds();
        if (!hasUnloadableMainInvItem(mc.player, protectedIds)) {
            return false;
        }

        // Tier 1: stash unneeded items into a Shulker Box in inventory
        if (hasShulkerBoxInInventory(mc.player)) {
            shulkerStasher.start(cfg.botChestClickDelay(), s -> !isProtectedFromUnload(s, protectedIds));
            if (!shulkerStasher.isFinished()) {
                phaseAfterUnload = returnPhase;
                phase = Phase.STASH_SHULKER;
                stateTicks = 0;
                chat(mc, "§e[ChunkVault] Инвентарь заполнен — складываю лишнее в шалкер…");
                return true;
            }
        }

        // Tier 2: deposit unneeded main-inv items to base buffer/deposit chests
        return startBaseBufferUnload(mc, cfg, ctx, returnPhase, protectedIds);
    }

    private boolean startBaseBufferUnload(
            Minecraft mc,
            ChunkVaultSettings cfg,
            BotContext ctx,
            Phase returnPhase,
            Set<String> protectedIds
    ) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        String curDim = mc.level.dimension().identifier().toString();
        if (!curDim.equals(baseDim)) {
            if (ctx.travel().startPortalTransit(mc, baseDim, null)) {
                phaseAfterUnload = returnPhase;
                phase = Phase.TRANSIT_DIM;
                phaseAfterTransit = Phase.FREE_INVENTORY;
                stateTicks = 0;
                return true;
            }
            return false;
        }

        BlockPos playerPos = mc.player.blockPosition();
        List<BlockPos> bufferRanked = WoodcutterBot.rankChestsForBase(
                base.bufferChests, playerPos, Set.of(), base.beds, Set.of(), true, 12);
        List<BlockPos> depositRanked = WoodcutterBot.rankChestsForBase(
                base.depositChests, playerPos, Set.of(), base.beds, Set.of(), false, 12);
        List<BlockPos> chests = WoodcutterBot.prioritizeBufferThenDeposit(bufferRanked, depositRanked);
        if (chests.isEmpty()) {
            return false;
        }

        BlockPos first = chests.get(0);
        if (startSmartTravelTo(mc, cfg, ctx, first, Phase.FREE_INVENTORY)) {
            phaseAfterUnload = returnPhase;
            return true;
        }

        depositor.start(chests, s -> !isProtectedFromUnload(s, protectedIds), cfg.botChestClickDelay(), true);
        phaseAfterUnload = returnPhase;
        phase = Phase.FREE_INVENTORY;
        stateTicks = 0;
        chat(mc, "§e[ChunkVault] Инвентарь заполнен — разгружаю лишнее на склад базы…");
        return true;
    }

    private Set<String> collectProtectedItemIds() {
        Set<String> ids = new HashSet<>();
        for (ResourcePlanner.TargetItem t : batchTargets) {
            if (t.itemId() != null && !t.itemId().isEmpty()) {
                ids.add(t.itemId());
            }
        }
        if (plan != null) {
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
                } else if (st instanceof ResourcePlanner.SmeltItem sm) {
                    ids.add(sm.inputItemId());
                    ids.add(sm.outputItemId());
                    ids.add(sm.fuelItemId());
                } else if (st instanceof ResourcePlanner.SmithItem si) {
                    ids.add(si.templateItemId());
                    ids.add(si.baseItemId());
                    ids.add(si.additionItemId());
                    ids.add(si.outputItemId());
                }
            }
        }
        return ids;
    }

    private boolean isProtectedFromUnload(ItemStack stack, Set<String> planProtectedIds) {
        if (stack == null || stack.isEmpty()) return true;
        Item item = stack.getItem();
        if (item == Items.ELYTRA
                || item == Items.FIREWORK_ROCKET
                || item == Items.TOTEM_OF_UNDYING
                || item == Items.ENDER_PEARL
                || item == Items.WATER_BUCKET
                || item == Items.FLINT_AND_STEEL
                || item == Items.SHIELD
                || item == Items.ENDER_CHEST
                || item == Items.CRAFTING_TABLE) {
            return true;
        }
        if (stack.has(DataComponents.FOOD)) return true;
        if (item instanceof BlockItem bi && bi.getBlock() instanceof ShulkerBoxBlock) return true;
        if (stack.isDamageableItem()) return true;
        String id = BuiltInRegistries.ITEM.getKey(item).toString();
        if (id.endsWith("_smithing_template")) return true;
        return planProtectedIds.contains(id);
    }

    private boolean hasUnloadableMainInvItem(LocalPlayer player, Set<String> protectedIds) {
        if (player == null) return false;
        var inv = player.getInventory();
        for (int i = 9; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && !isProtectedFromUnload(s, protectedIds)) {
                return true;
            }
        }
        return false;
    }

    private static int countFreeMainSlots(LocalPlayer player) {
        if (player == null) return 0;
        var inv = player.getInventory();
        int free = 0;
        for (int i = 0; i < 36; i++) {
            if (inv.getItem(i).isEmpty()) free++;
        }
        return free;
    }

    private static boolean hasShulkerBoxInInventory(LocalPlayer player) {
        if (player == null) return false;
        var inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && s.getItem() instanceof BlockItem bi && bi.getBlock() instanceof ShulkerBoxBlock) {
                return true;
            }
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
            tryReplanWithoutStorageItem(mc, ctx, fetch.itemId(), "нет портала на базу");
            return;
        }

        if (countFreeMainSlots(mc.player) < 2 && !unloadAttemptedForCurrentStep) {
            unloadAttemptedForCurrentStep = true;
            if (startSmartUnload(mc, cfg, ctx, Phase.FETCH_STEP)) {
                return;
            }
        }

        Item target = BotInventoryHelper.itemById(fetch.itemId());
        if (target == null) {
            stepIndex++;
            advanceToNextStep(ctx);
            return;
        }

        // maxDistance = 0 so base chests > 256 blocks away are still found and flown to
        List<BlockPos> chests = StorageService.get().findBaseStorageChests(
                mc, s -> !s.isEmpty() && s.is(target), 0);
        if (chests.isEmpty()) {
            tryReplanWithoutStorageItem(mc, ctx, fetch.itemId(), "нет в индексированных сундуках");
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

        if (countFreeMainSlots(mc.player) < 2 && !unloadAttemptedForCurrentStep) {
            unloadAttemptedForCurrentStep = true;
            if (startSmartUnload(mc, cfg, ctx, Phase.MINE_STEP)) {
                return;
            }
        }

        mineGoalInvCount = BotInventoryHelper.countItemById(mc.player, mine.itemId()) + mine.count();
        mineBaritoneStarted = false;
        mineIdleTicks = 0;
        MaintenanceService.get().prepareForGroundWork(mc, cfg);

        BaseAreaStore.BaseState base = BaseAreaStore.state();
        if (base.isProtectedWithMargin(mc.player.blockPosition(), curDim, BASE_MINE_ESCAPE_MARGIN)) {
            pendingEscapePos = findNearestPosOutsideBase(mc.player.blockPosition(), curDim, base, mine.isWoodLog());
            if (pendingEscapePos != null) {
                if (startSmartTravelTo(mc, cfg, ctx, pendingEscapePos, Phase.MINE_STEP)) {
                    return;
                }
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
        if (baseAnchor != null
                && mc.player.blockPosition().distSqr(baseAnchor) > 48.0 * 48.0
                && startSmartTravelTo(mc, cfg, ctx, baseAnchor, Phase.PLACE_WORKSTATION)) {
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
                chat(mc, "§c[ChunkVault] Не найден верстак на базе.");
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
        BlockPos furnacePos = findWorkstationPos(mc, base.furnaces, Blocks.FURNACE);
        if (furnacePos == null) {
            chat(mc, "§c[ChunkVault] Не найдена печь на базе.");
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
            chat(mc, "§c[ChunkVault] Не найден стол кузнеца на базе.");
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
                base.bufferChests, playerPos, Set.of(), base.beds, Set.of(), true, 12);
        List<BlockPos> depositRanked = WoodcutterBot.rankChestsForBase(
                base.depositChests, playerPos, Set.of(), base.beds, Set.of(), false, 12);
        List<BlockPos> chests = WoodcutterBot.prioritizeBufferThenDeposit(bufferRanked, depositRanked);

        if (chests.isEmpty()) {
            finishDone(mc);
            return;
        }

        BlockPos first = chests.get(0);
        if (startSmartTravelTo(mc, cfg, ctx, first, Phase.DEPOSIT_STEP)) {
            return;
        }

        Set<Item> targetItems = new HashSet<>();
        for (ResourcePlanner.TargetItem t : batchTargets) {
            Item it = BotInventoryHelper.itemById(t.itemId());
            if (it != null) targetItems.add(it);
        }
        if (targetItems.isEmpty()) {
            finishDone(mc);
            return;
        }
        depositor.start(chests, s -> !s.isEmpty() && targetItems.contains(s.getItem()), cfg.botChestClickDelay());
        phase = Phase.DEPOSIT_STEP;
        stateTicks = 0;
    }

    private void finishDone(Minecraft mc) {
        chat(mc, "§a[ChunkVault] " + Lang.s("bot.univ.done", displayOrderLabel(), collectedCount()));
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
            switch (next) {
                case FREE_INVENTORY -> {
                    if (!startBaseBufferUnload(mc, ctx.settings(), ctx, phaseAfterUnload, collectProtectedItemIds())) {
                        resumeAfterUnload(mc, ctx.settings(), ctx);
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
        if (travelWaitingForSurface) {
            travelSurfaceTicks++;
            if (pendingTravelDest == null) {
                travelWaitingForSurface = false;
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllowBreak();
                resumeAfterTravel(mc, cfg, ctx);
                return;
            }
            double distXZ = Math.hypot(
                    pendingTravelDest.getX() + 0.5 - mc.player.getX(),
                    pendingTravelDest.getZ() + 0.5 - mc.player.getZ()
            );
            if (distXZ <= 24.0) {
                travelWaitingForSurface = false;
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllowBreak();
                resumeAfterTravel(mc, cfg, ctx);
                return;
            }
            if (travelSurfaceTicks % 20 == 5
                    && TravelService.chooseTravelMode(mc, cfg, pendingTravelDest, false) == TravelService.TravelMode.ELYTRA_FLIGHT) {
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllowBreak();
                if (ctx.travel().startElytraGoto(mc, cfg, pendingTravelDest, true)) {
                    travelWaitingForSurface = false;
                    stateTicks = 0;
                    return;
                }
            }
            if (!BaritoneBridge.isBusy() && travelSurfaceTicks % 20 == 0) {
                BaritoneBridge.gotoNear(pendingTravelDest, 4);
            }
            if (travelSurfaceTicks > 1200) {
                travelWaitingForSurface = false;
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllowBreak();
                resumeAfterTravel(mc, cfg, ctx);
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
            resumeAfterTravel(mc, cfg, ctx);
        }
    }

    private void resumeAfterTravel(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        Phase next = phaseAfterTravel;
        phaseAfterTravel = Phase.IDLE;
        pendingTravelDest = null;
        switch (next) {
            case FREE_INVENTORY -> {
                if (!startBaseBufferUnload(mc, cfg, ctx, phaseAfterUnload, collectProtectedItemIds())) {
                    resumeAfterUnload(mc, cfg, ctx);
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

    private void tickStashShulker(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        shulkerStasher.tick();
        if (!shulkerStasher.isFinished()) return;
        if (countFreeMainSlots(mc.player) < 2) {
            Set<String> protectedIds = collectProtectedItemIds();
            if (hasUnloadableMainInvItem(mc.player, protectedIds)
                    && startBaseBufferUnload(mc, cfg, ctx, phaseAfterUnload, protectedIds)) {
                return;
            }
        }
        resumeAfterUnload(mc, cfg, ctx);
    }

    private void tickFreeInventory(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        depositor.tick();
        if (!depositor.isFinished()) return;
        resumeAfterUnload(mc, cfg, ctx);
    }

    private void resumeAfterUnload(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        Phase next = phaseAfterUnload;
        phaseAfterUnload = Phase.IDLE;
        switch (next) {
            case FETCH_STEP -> beginFetchStep(mc, cfg, ctx, (ResourcePlanner.FetchFromBase) currentStep());
            case MINE_STEP -> beginMineStep(mc, cfg, ctx, (ResourcePlanner.MineResource) currentStep());
            default -> advanceToNextStep(ctx);
        }
    }

    private void tickFetchStep(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        fetcher.tick();
        if (!fetcher.isFinished()) return;

        ResourcePlanner.PlanStep st = currentStep();
        if (st instanceof ResourcePlanner.FetchFromBase fetch) {
            if (!fetcher.isFulfilled() || fetcher.state() == BotStorageFetcher.State.FAILED) {
                if (countFreeMainSlots(mc.player) < 2 && !unloadAttemptedForCurrentStep) {
                    unloadAttemptedForCurrentStep = true;
                    if (startSmartUnload(mc, cfg, ctx, Phase.FETCH_STEP)) {
                        return;
                    }
                }
                String reason = fetcher.failReason() != null && !fetcher.failReason().isEmpty()
                        ? fetcher.failReason()
                        : "взято " + fetcher.getTakenCount() + "/" + fetcher.getDesiredCount();
                tryReplanWithoutStorageItem(mc, ctx, fetch.itemId(), reason);
                return;
            }
        }
        stepIndex++;
        advanceToNextStep(ctx);
    }

    private void tickEscapeBaseZone(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        String curDim = mc.level.dimension().identifier().toString();
        if (!BaseAreaStore.state().isProtectedWithMargin(mc.player.blockPosition(), curDim, BASE_MINE_ESCAPE_MARGIN)) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            phase = Phase.MINE_STEP;
            stateTicks = 0;
            return;
        }
        if (pendingEscapePos == null || stateTicks > 600) {
            BotDirectWalker.stop();
            BaritoneBridge.stop();
            phase = Phase.MINE_STEP;
            stateTicks = 0;
            return;
        }
        if (mc.player.distanceToSqr(Vec3.atCenterOf(pendingEscapePos)) <= 100.0) {
            if (BotDirectWalker.walkToward(mc.player, mc.level, Vec3.atCenterOf(pendingEscapePos), 1.5)
                    == BotDirectWalker.WalkResult.STUCK && !BaritoneBridge.isBusy()) {
                BotDirectWalker.stop();
                BaritoneBridge.gotoNear(pendingEscapePos, 1);
            }
        } else {
            BotDirectWalker.stop();
            if (!BaritoneBridge.isBusy()) {
                BaritoneBridge.gotoNear(pendingEscapePos, 1);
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

        // Prevent Baritone from wandering back into protected base territory while mining
        String curDim = mc.level.dimension().identifier().toString();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        if (base.isProtectedWithMargin(mc.player.blockPosition(), curDim, 6)) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            mineBaritoneStarted = false;
            pendingEscapePos = findNearestPosOutsideBase(mc.player.blockPosition(), curDim, base, mine.isWoodLog());
            if (pendingEscapePos != null) {
                if (startSmartTravelTo(mc, cfg, ctx, pendingEscapePos, Phase.MINE_STEP)) {
                    return;
                }
                phase = Phase.ESCAPE_BASE_ZONE;
                stateTicks = 0;
                return;
            }
        }

        // If inventory fills up during long mining, unload unneeded items and continue mining
        if (countFreeMainSlots(mc.player) == 0 && !unloadAttemptedForCurrentStep) {
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            mineBaritoneStarted = false;
            unloadAttemptedForCurrentStep = true;
            if (startSmartUnload(mc, cfg, ctx, Phase.MINE_STEP)) {
                return;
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
                chat(mc, "§c[ChunkVault] Нет свободного места рядом для установки " + place.blockItemId());
                phase = Phase.FAILED;
                return;
            }
        }

        int itemSlot = BotInventoryHelper.findItemSlotById(mc.player, place.blockItemId());
        if (itemSlot < 0) {
            chat(mc, "§c[ChunkVault] Нет предмета в инвентаре для установки: " + place.blockItemId());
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
            chat(mc, "§c[ChunkVault] Не удалось поставить рабочую станцию " + place.blockItemId());
            phase = Phase.FAILED;
        }
    }

    private void tickCraftStep(Minecraft mc, BotContext ctx) {
        BotAutoCrafter.State st = crafter.tick();
        if (!crafter.isFinished()) return;
        if (st == BotAutoCrafter.State.FAILED) {
            closeOpenMenu(mc);
            String reason = crafter.failReason();
            chat(mc, "§c[ChunkVault] Ошибка крафта" + (reason != null && !reason.isEmpty() ? ": " + reason : "."));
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
            closeOpenMenu(mc);
            String reason = smelter.failReason();
            chat(mc, "§c[ChunkVault] Ошибка переплавки" + (reason != null && !reason.isEmpty() ? ": " + reason : "."));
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
            closeOpenMenu(mc);
            String reason = smither.failReason();
            chat(mc, "§c[ChunkVault] Ошибка кузнечного стола" + (reason != null && !reason.isEmpty() ? ": " + reason : "."));
            phase = Phase.FAILED;
            return;
        }
        stepIndex++;
        advanceToNextStep(ctx);
    }

    private void tickDepositStep(Minecraft mc) {
        BotChestDepositor.State st = depositor.tick();
        if (!depositor.isFinished()) return;
        if (st == BotChestDepositor.State.FAILED) {
            closeOpenMenu(mc);
            phase = Phase.FAILED;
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
        batchTargets.clear();
        initialTargetCounts.clear();
        targetItemId = "";
        targetCount = 0;
        finalCollectedSnapshot = -1;
        stepIndex = 0;
        excludedStorageItems.clear();
        storageAllowed = true;
        replanAttempts = 0;
        unloadAttemptedForCurrentStep = false;
        mineBaritoneStarted = false;
        mineIdleTicks = 0;
        stateTicks = 0;
        pendingTravelDest = null;
        travelWaitingForSurface = false;
        travelSurfaceTicks = 0;
        pendingEscapePos = null;
        pendingPlacePos = null;
        combatPauseLogged = false;
        phaseAfterTransit = Phase.IDLE;
        phaseAfterTravel = Phase.IDLE;
        phaseAfterUnload = Phase.IDLE;
    }

    private void cleanupActiveControllers(Minecraft mc) {
        closeOpenMenu(mc);
        BotDirectWalker.stop();
        BaritoneBridge.stop();
        BaritoneBridge.restoreAllMiningSettings();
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

    private static BlockPos findWorkstationPos(Minecraft mc, List<BlockPos> saved, Block expectedBlock) {
        if (mc == null || mc.level == null || mc.player == null) return null;
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String baseDim = base.baseDimension != null ? base.baseDimension : "minecraft:overworld";
        String curDim = mc.level.dimension().identifier().toString();
        boolean inBaseDim = curDim.equals(baseDim);

        // When planning from another dimension (e.g. Nether), trust saved base workstation entries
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
                double sc = workstationScore(origin, p);
                if (sc < bestScore) {
                    bestScore = sc;
                    best = p;
                }
            }
        }

        BlockPos nearby = findNearbyBlock(mc.level, origin, expectedBlock, 24);
        if (nearby != null) {
            double sc = workstationScore(origin, nearby);
            if (sc < bestScore) {
                best = nearby;
            }
        }
        return best;
    }

    /** Prefers workstations on the same floor so the bot won't try to dig down to a basement station. */
    private static double workstationScore(BlockPos origin, BlockPos target) {
        double dx = target.getX() - origin.getX();
        double dy = target.getY() - origin.getY();
        double dz = target.getZ() - origin.getZ();
        return dx * dx + dz * dz + dy * dy * 9.0;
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

    private static BlockPos findNearestPosOutsideBase(
            BlockPos origin,
            String dim,
            BaseAreaStore.BaseState base,
            boolean isWoodLog
    ) {
        if (isWoodLog && base.manualForestPos != null
                && !base.isProtectedWithMargin(base.manualForestPos, dim, BASE_MINE_ESCAPE_MARGIN)) {
            return base.manualForestPos;
        }
        for (int r = 64; r <= 512; r += 32) {
            for (int[] dir : new int[][]{{r, 0}, {-r, 0}, {0, r}, {0, -r}, {r, r}, {-r, r}, {r, -r}, {-r, -r}}) {
                BlockPos p = new BlockPos(origin.getX() + dir[0], origin.getY(), origin.getZ() + dir[1]);
                if (!base.isProtectedWithMargin(p, dim, BASE_MINE_ESCAPE_MARGIN)) {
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

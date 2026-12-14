package com.chunkvault.bot;

import com.chunkvault.state.BaseAreaStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Autonomous replacement pickaxe planner & multi-tick crafter using resources already present
 * in the player's inventory (planks/logs -> sticks -> crafting table if needed -> pickaxe).
 */
public final class BotPickaxeCrafter {

    public enum State {
        IDLE,
        CRAFT_PLANKS,
        CRAFT_STICKS,
        CRAFT_TABLE,
        PLACE_TABLE,
        CRAFT_PICKAXE,
        DONE,
        FAILED
    }

    public record PickaxePlan(
            String pickaxeId,
            String headMaterialId,
            String logId,
            int logBatches,
            String planksId,
            int stickBatches,
            boolean craftTable,
            boolean placeTable
    ) {}

    private record TierSpec(String pickaxeId, List<String> headMaterials) {}

    private static final List<TierSpec> TIER_SPECS = List.of(
            new TierSpec("minecraft:diamond_pickaxe", List.of("minecraft:diamond")),
            new TierSpec("minecraft:iron_pickaxe", List.of("minecraft:iron_ingot")),
            new TierSpec("minecraft:stone_pickaxe", List.of(
                    "minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:blackstone")),
            new TierSpec("minecraft:wooden_pickaxe", List.of())
    );

    private static final Map<String, String> LOG_TO_PLANKS = Map.ofEntries(
            Map.entry("minecraft:oak_log", "minecraft:oak_planks"),
            Map.entry("minecraft:spruce_log", "minecraft:spruce_planks"),
            Map.entry("minecraft:birch_log", "minecraft:birch_planks"),
            Map.entry("minecraft:jungle_log", "minecraft:jungle_planks"),
            Map.entry("minecraft:acacia_log", "minecraft:acacia_planks"),
            Map.entry("minecraft:dark_oak_log", "minecraft:dark_oak_planks"),
            Map.entry("minecraft:mangrove_log", "minecraft:mangrove_planks"),
            Map.entry("minecraft:cherry_log", "minecraft:cherry_planks"),
            Map.entry("minecraft:pale_oak_log", "minecraft:pale_oak_planks"),
            Map.entry("minecraft:crimson_stem", "minecraft:crimson_planks"),
            Map.entry("minecraft:warped_stem", "minecraft:warped_planks")
    );

    private final Minecraft mc;
    private final BotAutoCrafter crafter;

    private State state = State.IDLE;
    private PickaxePlan plan;
    private BlockPos tablePos;
    private BlockPos pendingPlacePos;
    private int clickDelayTicks = 2;
    private int placeTicks;
    private int placeAttempts;
    private String failReason = "";

    public BotPickaxeCrafter(Minecraft mc) {
        this.mc = mc;
        this.crafter = new BotAutoCrafter(mc);
    }

    /**
     * Pure planner: determines the highest-tier pickaxe craftable strictly from {@code inv}
     * (including intermediate planks, sticks, and crafting table if {@code !hasNearbyTable}).
     */
    public static Optional<PickaxePlan> planFromInventory(Map<String, Integer> inv, boolean hasNearbyTable) {
        if (inv == null || inv.isEmpty()) {
            return Optional.empty();
        }
        int sticks = inv.getOrDefault("minecraft:stick", 0);
        int stickBatchesNeeded = sticks >= 2 ? 0 : 1;
        boolean hasTableInInv = inv.getOrDefault("minecraft:crafting_table", 0) > 0;
        boolean needPlaceTable = !hasNearbyTable;
        boolean needCraftTable = !hasNearbyTable && !hasTableInInv;

        int planksForSticksAndTable = stickBatchesNeeded * 2 + (needCraftTable ? 4 : 0);

        for (TierSpec tier : TIER_SPECS) {
            if ("minecraft:wooden_pickaxe".equals(tier.pickaxeId())) {
                Optional<PickaxePlan> wood = planWoodPickaxe(inv, planksForSticksAndTable, stickBatchesNeeded,
                        needCraftTable, needPlaceTable);
                if (wood.isPresent()) {
                    return wood;
                }
                continue;
            }
            for (String mat : tier.headMaterials()) {
                if (inv.getOrDefault(mat, 0) < 3) {
                    continue;
                }
                if (planksForSticksAndTable == 0) {
                    return Optional.of(new PickaxePlan(
                            tier.pickaxeId(), mat, null, 0, null, 0, needCraftTable, needPlaceTable));
                }
                PlankSupply supply = findPlankSupply(inv, planksForSticksAndTable);
                if (supply != null) {
                    return Optional.of(new PickaxePlan(
                            tier.pickaxeId(), mat, supply.logId(), supply.logBatches(),
                            supply.planksId(), stickBatchesNeeded, needCraftTable, needPlaceTable));
                }
            }
        }
        return Optional.empty();
    }

    private record PlankSupply(String planksId, String logId, int logBatches) {}

    private static PlankSupply findPlankSupply(Map<String, Integer> inv, int totalPlanksNeeded) {
        if (totalPlanksNeeded <= 0) {
            return new PlankSupply(null, null, 0);
        }
        List<String> plankTypes = new ArrayList<>(VanillaRecipeCatalog.get().tagMembers("minecraft:planks"));
        plankTypes.sort(Comparator.naturalOrder());
        for (String plankId : plankTypes) {
            if (inv.getOrDefault(plankId, 0) >= totalPlanksNeeded) {
                return new PlankSupply(plankId, null, 0);
            }
        }
        for (Map.Entry<String, String> entry : LOG_TO_PLANKS.entrySet()) {
            String logId = entry.getKey();
            String plankId = entry.getValue();
            int logs = inv.getOrDefault(logId, 0);
            int curPlanks = inv.getOrDefault(plankId, 0);
            if (logs <= 0) continue;
            int missing = Math.max(0, totalPlanksNeeded - curPlanks);
            int batches = (missing + 3) / 4;
            if (batches <= logs) {
                return new PlankSupply(plankId, batches > 0 ? logId : null, batches);
            }
        }
        // Fallback: any *_log or *_stem mapped via recipe catalog
        for (String itemId : inv.keySet()) {
            if (itemId == null) continue;
            if ((itemId.endsWith("_log") || itemId.endsWith("_stem")) && !LOG_TO_PLANKS.containsKey(itemId)) {
                int logs = inv.getOrDefault(itemId, 0);
                if (logs <= 0) continue;
                String base = itemId.endsWith("_log")
                        ? itemId.substring(0, itemId.length() - "_log".length())
                        : itemId.substring(0, itemId.length() - "_stem".length());
                String plankId = base + "_planks";
                if (VanillaRecipeCatalog.get().recipesFor(plankId).isEmpty()) continue;
                int curPlanks = inv.getOrDefault(plankId, 0);
                int missing = Math.max(0, totalPlanksNeeded - curPlanks);
                int batches = (missing + 3) / 4;
                if (batches <= logs) {
                    return new PlankSupply(plankId, batches > 0 ? itemId : null, batches);
                }
            }
        }
        return null;
    }

    private static Optional<PickaxePlan> planWoodPickaxe(
            Map<String, Integer> inv,
            int planksForSticksAndTable,
            int stickBatches,
            boolean craftTable,
            boolean placeTable
    ) {
        int totalPlanks = planksForSticksAndTable + 3;
        PlankSupply supply = findPlankSupply(inv, totalPlanks);
        if (supply == null) {
            return Optional.empty();
        }
        return Optional.of(new PickaxePlan(
                "minecraft:wooden_pickaxe", supply.planksId(), supply.logId(), supply.logBatches(),
                supply.planksId(), stickBatches, craftTable, placeTable));
    }

    public void reset() {
        crafter.reset();
        state = State.IDLE;
        plan = null;
        tablePos = null;
        pendingPlacePos = null;
        placeTicks = 0;
        placeAttempts = 0;
        failReason = "";
    }

    public boolean isFinished() {
        return state == State.DONE || state == State.FAILED;
    }

    public State state() {
        return state;
    }

    public String failReason() {
        return failReason;
    }

    public String craftedPickaxeId() {
        return plan != null ? plan.pickaxeId() : "";
    }

    public boolean start(BlockPos nearbyTable, int clickDelayTicks) {
        reset();
        if (mc == null || mc.player == null || mc.level == null) {
            fail("клиент недоступен");
            return false;
        }
        this.clickDelayTicks = Math.max(1, clickDelayTicks);
        this.tablePos = nearbyTable != null ? nearbyTable.immutable() : null;

        Map<String, Integer> inv = BotInventoryHelper.snapshotInventoryCounts(mc.player);
        Optional<PickaxePlan> opt = planFromInventory(inv, this.tablePos != null);
        if (opt.isEmpty()) {
            fail("недостаточно ресурсов в инвентаре для крафта кирки");
            return false;
        }
        this.plan = opt.get();
        advanceInitialOrNext();
        return state != State.FAILED;
    }

    public State tick() {
        if (mc == null || mc.player == null || mc.level == null || mc.gameMode == null) {
            fail("клиент или мир недоступен");
            return state;
        }
        if (state == State.IDLE || isFinished()) {
            return state;
        }
        switch (state) {
            case CRAFT_PLANKS, CRAFT_STICKS, CRAFT_TABLE, CRAFT_PICKAXE -> tickCraftSubstep();
            case PLACE_TABLE -> tickPlaceTable();
            default -> {}
        }
        return state;
    }

    private void advanceInitialOrNext() {
        if (plan.logBatches() > 0 && plan.logId() != null && plan.planksId() != null) {
            if (startPlanksCraft()) return;
        }
        if (plan.stickBatches() > 0 && plan.planksId() != null) {
            if (startSticksCraft()) return;
        }
        if (plan.craftTable() && plan.planksId() != null) {
            if (startTableCraft()) return;
        }
        if (plan.placeTable() && tablePos == null) {
            beginPlaceTable();
            return;
        }
        startPickaxeCraft();
    }

    private void tickCraftSubstep() {
        BotAutoCrafter.State st = crafter.tick();
        if (!crafter.isFinished()) {
            return;
        }
        if (st == BotAutoCrafter.State.FAILED) {
            fail(crafter.failReason().isEmpty() ? "ошибка крафта кирки" : crafter.failReason());
            return;
        }
        switch (state) {
            case CRAFT_PLANKS -> {
                if (plan.stickBatches() > 0) {
                    if (startSticksCraft()) return;
                }
                if (plan.craftTable()) {
                    if (startTableCraft()) return;
                }
                if (plan.placeTable() && tablePos == null) {
                    beginPlaceTable();
                    return;
                }
                startPickaxeCraft();
            }
            case CRAFT_STICKS -> {
                if (plan.craftTable()) {
                    if (startTableCraft()) return;
                }
                if (plan.placeTable() && tablePos == null) {
                    beginPlaceTable();
                    return;
                }
                startPickaxeCraft();
            }
            case CRAFT_TABLE -> {
                if (tablePos == null) {
                    beginPlaceTable();
                } else {
                    startPickaxeCraft();
                }
            }
            case CRAFT_PICKAXE -> state = State.DONE;
            default -> {}
        }
    }

    private boolean startPlanksCraft() {
        VanillaRecipeCatalog.RecipeDef recipe = findPlanksRecipe(plan.planksId(), plan.logId());
        if (recipe == null) {
            fail("не найден рецепт досок " + plan.planksId());
            return true;
        }
        Map<Integer, String> slots = new HashMap<>();
        slots.put(0, plan.logId());
        crafter.start(recipe, plan.logBatches(), false, slots, null, clickDelayTicks);
        if (crafter.state() == BotAutoCrafter.State.FAILED) {
            fail(crafter.failReason());
            return true;
        }
        state = State.CRAFT_PLANKS;
        return true;
    }

    private boolean startSticksCraft() {
        VanillaRecipeCatalog.RecipeDef recipe = findFirstRecipe("minecraft:stick", true);
        if (recipe == null) {
            fail("не найден рецепт палок");
            return true;
        }
        Map<Integer, String> slots = new HashMap<>();
        slots.put(0, plan.planksId());
        int idx2 = recipe.width() >= 1 ? recipe.width() : 1;
        slots.put(idx2, plan.planksId());
        crafter.start(recipe, plan.stickBatches(), false, slots, null, clickDelayTicks);
        if (crafter.state() == BotAutoCrafter.State.FAILED) {
            fail(crafter.failReason());
            return true;
        }
        state = State.CRAFT_STICKS;
        return true;
    }

    private boolean startTableCraft() {
        VanillaRecipeCatalog.RecipeDef recipe = findFirstRecipe("minecraft:crafting_table", true);
        if (recipe == null) {
            fail("не найден рецепт верстака");
            return true;
        }
        Map<Integer, String> slots = new HashMap<>();
        slots.put(0, plan.planksId());
        slots.put(1, plan.planksId());
        slots.put(2, plan.planksId());
        slots.put(3, plan.planksId());
        crafter.start(recipe, 1, false, slots, null, clickDelayTicks);
        if (crafter.state() == BotAutoCrafter.State.FAILED) {
            fail(crafter.failReason());
            return true;
        }
        state = State.CRAFT_TABLE;
        return true;
    }

    private void beginPlaceTable() {
        BlockPos nearby = findNearbyCraftingTable(mc.level, mc.player.blockPosition(), 6);
        if (nearby != null) {
            tablePos = nearby;
            startPickaxeCraft();
            return;
        }
        String dim = mc.level.dimension().identifier().toString();
        pendingPlacePos = findSafePlacementSpot(mc.level, mc.player, dim);
        if (pendingPlacePos == null) {
            fail("некуда поставить верстак для крафта кирки");
            return;
        }
        placeTicks = 0;
        placeAttempts = 0;
        state = State.PLACE_TABLE;
    }

    private void tickPlaceTable() {
        if (pendingPlacePos == null) {
            fail("нет позиции для верстака");
            return;
        }
        if (mc.level.getBlockState(pendingPlacePos).is(Blocks.CRAFTING_TABLE)) {
            tablePos = pendingPlacePos.immutable();
            startPickaxeCraft();
            return;
        }
        BlockPos nearby = findNearbyCraftingTable(mc.level, mc.player.blockPosition(), 6);
        if (nearby != null) {
            tablePos = nearby;
            startPickaxeCraft();
            return;
        }
        int itemSlot = BotInventoryHelper.findItemSlotById(mc.player, "minecraft:crafting_table");
        if (itemSlot < 0) {
            fail("верстак отсутствует в инвентаре");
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
        if (placeAttempts > 6 || placeTicks > 80) {
            fail("не удалось поставить верстак");
        }
    }

    private void startPickaxeCraft() {
        VanillaRecipeCatalog.RecipeDef recipe = findFirstRecipe(plan.pickaxeId(), false);
        if (recipe == null) {
            fail("не найден рецепт " + plan.pickaxeId());
            return;
        }
        if (tablePos == null) {
            tablePos = findNearbyCraftingTable(mc.level, mc.player.blockPosition(), 8);
        }
        if (tablePos == null) {
            fail("не найден верстак для крафта кирки");
            return;
        }
        Map<Integer, String> slots = new HashMap<>();
        slots.put(0, plan.headMaterialId());
        slots.put(1, plan.headMaterialId());
        slots.put(2, plan.headMaterialId());
        slots.put(4, "minecraft:stick");
        slots.put(7, "minecraft:stick");
        crafter.start(recipe, 1, true, slots, tablePos, clickDelayTicks);
        if (crafter.state() == BotAutoCrafter.State.FAILED) {
            fail(crafter.failReason());
            return;
        }
        state = State.CRAFT_PICKAXE;
    }

    private static VanillaRecipeCatalog.RecipeDef findPlanksRecipe(String planksId, String logId) {
        for (VanillaRecipeCatalog.RecipeDef r : VanillaRecipeCatalog.get().recipesFor(planksId)) {
            if ((r.type() == VanillaRecipeCatalog.RecipeType.CRAFTING_SHAPELESS
                    || r.type() == VanillaRecipeCatalog.RecipeType.CRAFTING_SHAPED)
                    && r.outputCount() >= 4
                    && r.ingredients().size() == 1
                    && r.ingredients().get(0).itemIds().contains(logId)) {
                return r;
            }
        }
        return null;
    }

    private static VanillaRecipeCatalog.RecipeDef findFirstRecipe(String outputId, boolean fit2x2) {
        for (VanillaRecipeCatalog.RecipeDef r : VanillaRecipeCatalog.get().recipesFor(outputId)) {
            if (r.type() != VanillaRecipeCatalog.RecipeType.CRAFTING_SHAPED
                    && r.type() != VanillaRecipeCatalog.RecipeType.CRAFTING_SHAPELESS) {
                continue;
            }
            if (fit2x2 && !r.fitsIn2x2()) continue;
            return r;
        }
        return null;
    }

    private static BlockPos findNearbyCraftingTable(ClientLevel level, BlockPos origin, int radius) {
        if (level == null || origin == null) return null;
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -3; dy <= 3; dy++) {
                    m.set(origin.getX() + dx, origin.getY() + dy, origin.getZ() + dz);
                    if (level.getBlockState(m).is(Blocks.CRAFTING_TABLE)) {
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

    private static BlockPos findSafePlacementSpot(ClientLevel level, LocalPlayer player, String dim) {
        if (level == null || player == null) return null;
        BlockPos origin = player.blockPosition();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    for (int dy = -1; dy <= 1; dy++) {
                        BlockPos pos = origin.offset(dx, dy, dz);
                        if (base.isProtected(pos, dim)) continue;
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

    private void fail(String reason) {
        this.failReason = reason != null ? reason : "";
        crafter.reset();
        this.state = State.FAILED;
    }
}

package com.chunkvault.bot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Recursive supply-chain planner that resolves any vanilla Minecraft item (or batch of items)
 * into concrete base storage fetches, raw gathering/mining steps (respecting Silk Touch),
 * furnace smelting (with coal/furnace auto-bootstrapping), workstation placement,
 * 2x2/3x3 crafting, and smithing steps.
 */
public final class ResourcePlanner {

    public record TargetItem(String itemId, int count) {}

    public record Capabilities(
            boolean hasSilkTouch,
            boolean hasCraftingTableAtBase,
            boolean hasFurnaceAtBase,
            boolean hasSmithingTableAtBase
    ) {
        public Capabilities(boolean hasSilkTouch, boolean hasCraftingTableAtBase, boolean hasFurnaceAtBase) {
            this(hasSilkTouch, hasCraftingTableAtBase, hasFurnaceAtBase, false);
        }
    }

    public sealed interface PlanStep permits
            FetchFromBase,
            MineResource,
            CraftItem,
            SmeltItem,
            SmithItem,
            PlaceWorkstation {}

    public record FetchFromBase(String itemId, int count) implements PlanStep {}

    public record MineResource(
            String itemId,
            int count,
            List<String> blockIds,
            String dimension,
            boolean requiresSilkTouch,
            boolean isWoodLog
    ) implements PlanStep {}

    public record CraftItem(
            VanillaRecipeCatalog.RecipeDef recipe,
            int batches,
            boolean requiresTable,
            Map<Integer, String> slotItemIds
    ) implements PlanStep {}

    public record SmeltItem(
            String inputItemId,
            String outputItemId,
            int count,
            String fuelItemId,
            int fuelCount
    ) implements PlanStep {}

    public record SmithItem(
            String templateItemId,
            String baseItemId,
            String additionItemId,
            String outputItemId,
            int count
    ) implements PlanStep {}

    public record PlaceWorkstation(String blockItemId) implements PlanStep {}

    public record CraftingPlan(
            String targetItemId,
            int targetCount,
            List<PlanStep> steps,
            List<String> unobtainable
    ) {
        public boolean isFeasible() {
            return unobtainable.isEmpty();
        }

        public String summarize() {
            int fetch = 0, mine = 0, craft = 0, smelt = 0, smith = 0, place = 0;
            for (PlanStep s : steps) {
                if (s instanceof FetchFromBase) fetch++;
                else if (s instanceof MineResource) mine++;
                else if (s instanceof CraftItem) craft++;
                else if (s instanceof SmeltItem) smelt++;
                else if (s instanceof SmithItem) smith++;
                else if (s instanceof PlaceWorkstation) place++;
            }
            return "fetch=" + fetch + ", mine=" + mine + ", smelt=" + smelt + ", craft=" + craft
                    + (smith > 0 ? ", smith=" + smith : "") + ", place=" + place;
        }
    }

    private static final int MAX_DEPTH = 10;

    private static final List<String> CANONICAL_PREFERRED = List.of(
            "minecraft:oak_planks",
            "minecraft:oak_log",
            "minecraft:cobblestone",
            "minecraft:coal",
            "minecraft:charcoal",
            "minecraft:white_wool",
            "minecraft:sand",
            "minecraft:iron_ingot",
            "minecraft:gold_ingot",
            "minecraft:copper_ingot",
            "minecraft:redstone",
            "minecraft:stick"
    );

    private static final class PlanContext {
        final VanillaRecipeCatalog catalog;
        final boolean hasSilkTouch;
        final Map<String, Integer> inv;
        final Map<String, Integer> base;
        final List<PlanStep> steps;
        final Set<String> visiting;
        final List<String> unobtainable;
        final Set<String> seedTemplates;
        boolean hasTable;
        boolean hasFurnace;
        boolean hasSmithingTable;
        double cost;

        PlanContext(
                VanillaRecipeCatalog catalog,
                boolean hasSilkTouch,
                Map<String, Integer> inv,
                Map<String, Integer> base,
                boolean hasTable,
                boolean hasFurnace,
                boolean hasSmithingTable
        ) {
            this.catalog = catalog;
            this.hasSilkTouch = hasSilkTouch;
            this.inv = new HashMap<>(inv);
            this.base = new HashMap<>(base);
            this.steps = new ArrayList<>();
            this.visiting = new HashSet<>();
            this.unobtainable = new ArrayList<>();
            this.seedTemplates = new HashSet<>();
            for (Map.Entry<String, Integer> e : this.inv.entrySet()) {
                if (e.getKey() != null && e.getKey().endsWith("_smithing_template") && e.getValue() > 0) {
                    this.seedTemplates.add(e.getKey());
                }
            }
            for (Map.Entry<String, Integer> e : this.base.entrySet()) {
                if (e.getKey() != null && e.getKey().endsWith("_smithing_template") && e.getValue() > 0) {
                    this.seedTemplates.add(e.getKey());
                }
            }
            this.hasTable = hasTable;
            this.hasFurnace = hasFurnace;
            this.hasSmithingTable = hasSmithingTable;
            this.cost = 0.0;
        }

        PlanContext copy() {
            PlanContext c = new PlanContext(catalog, hasSilkTouch, inv, base, hasTable, hasFurnace, hasSmithingTable);
            c.steps.addAll(this.steps);
            c.visiting.addAll(this.visiting);
            c.unobtainable.addAll(this.unobtainable);
            c.seedTemplates.addAll(this.seedTemplates);
            c.cost = this.cost;
            return c;
        }
    }

    private ResourcePlanner() {}

    public static CraftingPlan plan(
            String targetItemId,
            int targetCount,
            Map<String, Integer> inventory,
            Map<String, Integer> baseStorage,
            Capabilities caps
    ) {
        String normTarget = VanillaRecipeCatalog.normalizeId(targetItemId);
        int count = Math.max(1, targetCount);
        if (normTarget == null || normTarget.isEmpty()) {
            return new CraftingPlan("", count, List.of(), List.of("empty"));
        }
        return planBatch(List.of(new TargetItem(normTarget, count)), inventory, baseStorage, caps);
    }

    /**
     * Plans a batch of target items in a single shared context so raw mining (e.g. gold, ancient debris),
     * base fetches, smelting, template duplication, and leftover intermediates are combined upfront.
     */
    public static CraftingPlan planBatch(
            List<TargetItem> targets,
            Map<String, Integer> inventory,
            Map<String, Integer> baseStorage,
            Capabilities caps
    ) {
        if (targets == null || targets.isEmpty()) {
            return new CraftingPlan("", 0, List.of(), List.of("empty"));
        }
        Capabilities effCaps = caps != null ? caps : new Capabilities(false, false, false, false);
        PlanContext ctx = new PlanContext(
                VanillaRecipeCatalog.get(),
                effCaps.hasSilkTouch(),
                inventory != null ? inventory : Map.of(),
                baseStorage != null ? baseStorage : Map.of(),
                effCaps.hasCraftingTableAtBase(),
                effCaps.hasFurnaceAtBase(),
                effCaps.hasSmithingTableAtBase()
        );

        String primaryTarget = "";
        int totalCount = 0;
        for (TargetItem t : targets) {
            if (t == null) continue;
            String norm = VanillaRecipeCatalog.normalizeId(t.itemId());
            int qty = Math.max(1, t.count());
            if (norm == null || norm.isEmpty()) {
                ctx.unobtainable.add("empty");
                continue;
            }
            if (primaryTarget.isEmpty()) {
                primaryTarget = norm;
            }
            totalCount += qty;
            boolean ok = resolve(norm, qty, ctx, 0, true);
            if (!ok && ctx.unobtainable.isEmpty()) {
                ctx.unobtainable.add(norm);
            }
        }
        if (primaryTarget.isEmpty()) {
            return new CraftingPlan("", 0, List.of(), List.of("empty"));
        }
        List<PlanStep> ordered = coalesceSteps(ctx.steps);
        return new CraftingPlan(primaryTarget, totalCount, ordered, List.copyOf(new HashSet<>(ctx.unobtainable)));
    }

    private static boolean resolve(String itemId, int needed, PlanContext ctx, int depth, boolean allowConsumeExisting) {
        if (needed <= 0) return true;
        if (depth > MAX_DEPTH) {
            ctx.unobtainable.add(itemId);
            return false;
        }
        if (!ctx.visiting.add(itemId)) {
            return false;
        }

        try {
            if (itemId.endsWith("_smithing_template")) {
                return resolveSmithingTemplate(itemId, needed, ctx, depth, allowConsumeExisting);
            }

            int remaining = needed;
            if (allowConsumeExisting) {
                int inInv = ctx.inv.getOrDefault(itemId, 0);
                if (inInv > 0) {
                    int used = Math.min(inInv, remaining);
                    ctx.inv.put(itemId, inInv - used);
                    remaining -= used;
                }
                if (remaining > 0) {
                    int inBase = ctx.base.getOrDefault(itemId, 0);
                    if (inBase > 0) {
                        int taken = Math.min(inBase, remaining);
                        ctx.base.put(itemId, inBase - taken);
                        ctx.steps.add(new FetchFromBase(itemId, taken));
                        ctx.cost += taken * 0.5;
                        remaining -= taken;
                    }
                }
            }

            if (remaining <= 0) {
                return true;
            }

            // 1. Direct raw gathering (with Silk Touch check already applied inside rawSourceFor)
            VanillaRecipeCatalog.RawSource raw = ctx.catalog.rawSourceFor(itemId, ctx.hasSilkTouch);
            if (raw != null && (isPreferredDirectMining(itemId) || ctx.catalog.recipesFor(itemId).isEmpty())) {
                double perItemCost = rawCostPerItem(raw);
                ctx.steps.add(new MineResource(
                        raw.itemId(), remaining, raw.blockIds(), raw.dimension(), raw.requiresSilkTouch(), raw.isWoodLog()
                ));
                ctx.cost += remaining * perItemCost;
                return true;
            }

            // 2. Try crafting & smelting recipes and select lowest total cost branch
            List<VanillaRecipeCatalog.RecipeDef> recipes = new ArrayList<>(ctx.catalog.recipesFor(itemId));
            recipes.sort(Comparator.comparingInt(r -> recipeSortPriority(r, ctx)));

            PlanContext bestState = null;
            List<String> failedLeafReasons = new ArrayList<>();
            for (VanillaRecipeCatalog.RecipeDef recipe : recipes) {
                if (isDecompressionWithoutStock(recipe, ctx)) {
                    continue;
                }
                if (bestState != null && recipeSortPriority(recipe, ctx) > 50 && bestState.cost < 10_000) {
                    continue;
                }

                PlanContext trial = ctx.copy();
                trial.unobtainable.clear();
                if (applyRecipe(recipe, remaining, trial, depth + 1)) {
                    if (bestState == null || trial.cost < bestState.cost) {
                        bestState = trial;
                    }
                } else if (!trial.unobtainable.isEmpty()) {
                    failedLeafReasons.addAll(trial.unobtainable);
                }
            }

            if (bestState != null) {
                ctx.inv.clear();
                ctx.inv.putAll(bestState.inv);
                ctx.base.clear();
                ctx.base.putAll(bestState.base);
                ctx.steps.clear();
                ctx.steps.addAll(bestState.steps);
                ctx.unobtainable.clear();
                ctx.unobtainable.addAll(bestState.unobtainable);
                ctx.hasTable = bestState.hasTable;
                ctx.hasFurnace = bestState.hasFurnace;
                ctx.hasSmithingTable = bestState.hasSmithingTable;
                ctx.cost = bestState.cost;
                return true;
            }

            // 3. Fallback raw source if recipe search found nothing feasible
            if (raw != null) {
                ctx.steps.add(new MineResource(
                        raw.itemId(), remaining, raw.blockIds(), raw.dimension(), raw.requiresSilkTouch(), raw.isWoodLog()
                ));
                ctx.cost += remaining * rawCostPerItem(raw);
                return true;
            }

            if (!failedLeafReasons.isEmpty()) {
                ctx.unobtainable.addAll(failedLeafReasons);
            } else {
                ctx.unobtainable.add(itemId);
            }
            return false;
        } finally {
            ctx.visiting.remove(itemId);
        }
    }

    /**
     * Never consumes the last seed copy of any smithing template: always keeps >= 1 copy in reserve
     * and duplicates first whenever total available copies <= needed.
     */
    private static boolean resolveSmithingTemplate(
            String templateId,
            int needed,
            PlanContext ctx,
            int depth,
            boolean allowConsumeExisting
    ) {
        int inInv = ctx.inv.getOrDefault(templateId, 0);
        int inBase = ctx.base.getOrDefault(templateId, 0);
        int totalAvail = inInv + inBase;

        if (!ctx.seedTemplates.contains(templateId) && totalAvail <= 0) {
            ctx.unobtainable.add(templateId);
            return false;
        }

        int remaining = needed;
        if (allowConsumeExisting && totalAvail > 1) {
            int spendable = totalAvail - 1;
            int fromInv = Math.min(inInv, Math.min(spendable, remaining));
            if (fromInv > 0) {
                ctx.inv.put(templateId, inInv - fromInv);
                inInv -= fromInv;
                spendable -= fromInv;
                remaining -= fromInv;
            }
            if (remaining > 0 && spendable > 0 && inBase > 0) {
                int fromBase = Math.min(inBase, Math.min(spendable, remaining));
                if (fromBase > 0) {
                    ctx.base.put(templateId, inBase - fromBase);
                    inBase -= fromBase;
                    ctx.steps.add(new FetchFromBase(templateId, fromBase));
                    ctx.cost += fromBase * 0.5;
                    remaining -= fromBase;
                }
            }
        }

        if (remaining <= 0) {
            return true;
        }

        // Ensure at least 1 seed template is in inventory to perform duplication
        if (inInv <= 0 && inBase > 0) {
            ctx.base.put(templateId, inBase - 1);
            ctx.inv.put(templateId, 1);
            ctx.steps.add(new FetchFromBase(templateId, 1));
            ctx.cost += 0.5;
        }

        return duplicateSmithingTemplate(templateId, remaining, ctx, depth + 1);
    }

    private static boolean applyRecipe(
            VanillaRecipeCatalog.RecipeDef recipe,
            int needed,
            PlanContext ctx,
            int depth
    ) {
        if (recipe.type() == VanillaRecipeCatalog.RecipeType.SMELTING) {
            if (recipe.ingredients().isEmpty()) return false;
            String inputId = chooseBestCandidate(recipe.ingredients().get(0).itemIds(), ctx);
            if (inputId == null) return false;

            if (!ctx.hasFurnace) {
                if (!resolve("minecraft:furnace", 1, ctx, depth + 1, true)) {
                    return false;
                }
                ctx.steps.add(new PlaceWorkstation("minecraft:furnace"));
                ctx.hasFurnace = true;
                ctx.cost += 12.0;
            }

            if (!resolve(inputId, needed, ctx, depth + 1, true)) {
                return false;
            }

            int fuelNeeded = Math.max(1, (needed + 7) / 8);
            String fuelId = chooseBestCandidate(List.of("minecraft:coal", "minecraft:charcoal"), ctx);
            if (fuelId == null) fuelId = "minecraft:coal";
            if (!resolve(fuelId, fuelNeeded, ctx, depth + 1, true)) {
                return false;
            }

            ctx.steps.add(new SmeltItem(inputId, recipe.outputItemId(), needed, fuelId, fuelNeeded));
            ctx.cost += needed * 6.0;
            return true;
        }

        if (recipe.type() == VanillaRecipeCatalog.RecipeType.SMITHING) {
            if (recipe.ingredients().size() < 3) return false;
            String templateId = chooseBestCandidate(recipe.ingredients().get(0).itemIds(), ctx);
            String baseId = chooseBestCandidate(recipe.ingredients().get(1).itemIds(), ctx);
            String additionId = chooseBestCandidate(recipe.ingredients().get(2).itemIds(), ctx);
            if (templateId == null || baseId == null || additionId == null) return false;

            if (!ctx.hasSmithingTable) {
                if (!resolve("minecraft:smithing_table", 1, ctx, depth + 1, true)) {
                    return false;
                }
                ctx.steps.add(new PlaceWorkstation("minecraft:smithing_table"));
                ctx.hasSmithingTable = true;
                ctx.cost += 12.0;
            }

            if (!resolve(templateId, needed, ctx, depth + 1, true)) return false;
            if (!resolve(baseId, needed, ctx, depth + 1, true)) return false;
            if (!resolve(additionId, needed, ctx, depth + 1, true)) return false;

            ctx.steps.add(new SmithItem(templateId, baseId, additionId, recipe.outputItemId(), needed));
            ctx.cost += needed * 5.0;
            return true;
        }

        // CRAFTING_SHAPED or CRAFTING_SHAPELESS
        boolean needsTable = !recipe.fitsIn2x2();
        if (needsTable && !ctx.hasTable) {
            if (!resolve("minecraft:crafting_table", 1, ctx, depth + 1, true)) {
                return false;
            }
            ctx.steps.add(new PlaceWorkstation("minecraft:crafting_table"));
            ctx.hasTable = true;
            ctx.cost += 8.0;
        }

        int batches = (needed + recipe.outputCount() - 1) / recipe.outputCount();
        Map<Integer, String> slotItems = new LinkedHashMap<>();
        Map<String, Integer> aggregatedInputs = new LinkedHashMap<>();

        List<VanillaRecipeCatalog.IngredientChoice> slots = recipe.ingredients();
        for (int i = 0; i < slots.size(); i++) {
            VanillaRecipeCatalog.IngredientChoice choice = slots.get(i);
            if (choice == null || choice.itemIds().isEmpty()) continue;
            String picked = chooseBestCandidate(choice.itemIds(), ctx);
            if (picked == null) return false;
            slotItems.put(i, picked);
            aggregatedInputs.merge(picked, batches, Integer::sum);
        }

        for (Map.Entry<String, Integer> e : aggregatedInputs.entrySet()) {
            if (!resolve(e.getKey(), e.getValue(), ctx, depth + 1, true)) {
                return false;
            }
        }

        ctx.steps.add(new CraftItem(recipe, batches, needsTable, slotItems));
        ctx.cost += batches * 2.5;
        int surplus = batches * recipe.outputCount() - needed;
        if (surplus > 0) {
            ctx.inv.merge(recipe.outputItemId(), surplus, Integer::sum);
        }
        return true;
    }

    private static boolean duplicateSmithingTemplate(String templateId, int extraNeeded, PlanContext ctx, int depth) {
        if (!ctx.seedTemplates.contains(templateId)) {
            ctx.unobtainable.add(templateId);
            return false;
        }
        VanillaRecipeCatalog.RecipeDef dup = null;
        for (VanillaRecipeCatalog.RecipeDef r : ctx.catalog.recipesFor(templateId)) {
            if (r.type() == VanillaRecipeCatalog.RecipeType.CRAFTING_SHAPED && r.outputCount() >= 2) {
                dup = r;
                break;
            }
        }
        if (dup == null) {
            ctx.unobtainable.add(templateId);
            return false;
        }
        if (!ctx.hasTable) {
            if (!resolve("minecraft:crafting_table", 1, ctx, depth + 1, true)) {
                return false;
            }
            ctx.steps.add(new PlaceWorkstation("minecraft:crafting_table"));
            ctx.hasTable = true;
            ctx.cost += 8.0;
        }

        Map<Integer, String> slotItems = new LinkedHashMap<>();
        Map<String, Integer> externalInputs = new LinkedHashMap<>();
        List<VanillaRecipeCatalog.IngredientChoice> slots = dup.ingredients();
        for (int i = 0; i < slots.size(); i++) {
            VanillaRecipeCatalog.IngredientChoice choice = slots.get(i);
            if (choice == null || choice.itemIds().isEmpty()) continue;
            String picked = choice.itemIds().contains(templateId)
                    ? templateId
                    : chooseBestCandidate(choice.itemIds(), ctx);
            if (picked == null) return false;
            slotItems.put(i, picked);
            if (!picked.equals(templateId)) {
                externalInputs.merge(picked, extraNeeded, Integer::sum);
            }
        }
        for (Map.Entry<String, Integer> e : externalInputs.entrySet()) {
            if (!resolve(e.getKey(), e.getValue(), ctx, depth + 1, true)) {
                return false;
            }
        }
        ctx.steps.add(new CraftItem(dup, extraNeeded, true, slotItems));
        ctx.cost += extraNeeded * 6.0;
        return true;
    }

    private static String chooseBestCandidate(List<String> candidates, PlanContext ctx) {
        if (candidates == null || candidates.isEmpty()) return null;
        if (candidates.size() == 1) return candidates.get(0);

        String bestStock = null;
        int bestStockAmt = 0;
        for (String c : candidates) {
            if (ctx.visiting.contains(c)) continue;
            int amt = ctx.inv.getOrDefault(c, 0) + ctx.base.getOrDefault(c, 0);
            if (amt > bestStockAmt) {
                bestStockAmt = amt;
                bestStock = c;
            }
        }
        if (bestStock != null) return bestStock;

        for (String pref : CANONICAL_PREFERRED) {
            if (!ctx.visiting.contains(pref) && candidates.contains(pref)) {
                return pref;
            }
        }
        for (String c : candidates) {
            if (!ctx.visiting.contains(c) && ctx.catalog.isObtainable(c, ctx.hasSilkTouch)) {
                return c;
            }
        }
        for (String c : candidates) {
            if (!ctx.visiting.contains(c)) return c;
        }
        return null;
    }

    private static boolean isDecompressionWithoutStock(VanillaRecipeCatalog.RecipeDef recipe, PlanContext ctx) {
        if (recipe.type() == VanillaRecipeCatalog.RecipeType.CRAFTING_SHAPELESS
                && recipe.ingredients().size() == 1
                && recipe.outputCount() >= 4) {
            List<String> ids = recipe.ingredients().get(0).itemIds();
            if (ids.size() == 1 && !ids.get(0).endsWith("_log")) {
                String inId = ids.get(0);
                if (inId.endsWith("_block") || inId.endsWith("_ingot")) {
                    int stock = ctx.inv.getOrDefault(inId, 0) + ctx.base.getOrDefault(inId, 0);
                    return stock <= 0;
                }
            }
        }
        if (recipe.id().contains("_from_nuggets") && recipe.ingredients().size() == 9) {
            String first = recipe.ingredients().get(0).itemIds().isEmpty() ? "" : recipe.ingredients().get(0).itemIds().get(0);
            int stock = ctx.inv.getOrDefault(first, 0) + ctx.base.getOrDefault(first, 0);
            return stock < 9;
        }
        return false;
    }

    private static boolean isPreferredDirectMining(String itemId) {
        return itemId.endsWith("_log")
                || itemId.equals("minecraft:stone")
                || itemId.equals("minecraft:deepslate")
                || itemId.equals("minecraft:cobblestone")
                || itemId.equals("minecraft:cobbled_deepslate")
                || itemId.equals("minecraft:redstone")
                || itemId.equals("minecraft:coal")
                || itemId.equals("minecraft:quartz")
                || itemId.equals("minecraft:raw_iron")
                || itemId.equals("minecraft:raw_copper")
                || itemId.equals("minecraft:raw_gold")
                || itemId.equals("minecraft:diamond")
                || itemId.equals("minecraft:emerald")
                || itemId.equals("minecraft:lapis_lazuli")
                || itemId.equals("minecraft:netherrack")
                || itemId.equals("minecraft:sand")
                || itemId.equals("minecraft:gravel")
                || itemId.equals("minecraft:dirt")
                || itemId.equals("minecraft:obsidian")
                || itemId.equals("minecraft:clay_ball");
    }

    private static int recipeSortPriority(VanillaRecipeCatalog.RecipeDef r, PlanContext ctx) {
        if (r.type() == VanillaRecipeCatalog.RecipeType.SMELTING && !r.ingredients().isEmpty()) {
            String in = r.ingredients().get(0).itemIds().isEmpty() ? "" : r.ingredients().get(0).itemIds().get(0);
            if (in.contains("raw_") || in.equals("minecraft:cobblestone") || in.equals("minecraft:sand")
                    || in.equals("minecraft:clay_ball") || in.equals("minecraft:netherrack")) {
                return 0;
            }
            if (in.endsWith("_ore")) {
                return ctx.hasSilkTouch ? 5 : 80;
            }
            return 25;
        }
        if (r.id().contains("wood") || r.id().contains("bamboo")) return 15;
        return 10;
    }

    private static double rawCostPerItem(VanillaRecipeCatalog.RawSource raw) {
        if ("minecraft:the_end".equals(raw.dimension())) return 40.0;
        if ("minecraft:the_nether".equals(raw.dimension())) return 24.0;
        if (raw.isWoodLog()) return 8.0;
        if (raw.itemId().equals("minecraft:cobblestone") || raw.itemId().equals("minecraft:dirt")
                || raw.itemId().equals("minecraft:sand") || raw.itemId().equals("minecraft:stone")) {
            return 5.0;
        }
        if (raw.itemId().equals("minecraft:diamond") || raw.itemId().equals("minecraft:emerald")
                || raw.itemId().equals("minecraft:ancient_debris")) {
            return 35.0;
        }
        return 10.0;
    }

    /**
     * Groups all {@link FetchFromBase} first (merged by item), {@link MineResource} next (merged by item,
     * Overworld before Nether/End), merges identical {@link SmeltItem} steps and template duplications,
     * and preserves exact topological order for all workstation, craft, and smithing steps.
     */
    private static List<PlanStep> coalesceSteps(List<PlanStep> rawSteps) {
        Map<String, FetchFromBase> fetches = new LinkedHashMap<>();
        Map<String, MineResource> mines = new LinkedHashMap<>();
        List<PlanStep> execution = new ArrayList<>();

        for (PlanStep step : rawSteps) {
            if (step instanceof FetchFromBase f) {
                fetches.merge(f.itemId(), f, (a, b) -> new FetchFromBase(a.itemId(), a.count() + b.count()));
            } else if (step instanceof MineResource m) {
                mines.merge(m.itemId(), m, (a, b) -> new MineResource(
                        a.itemId(), a.count() + b.count(), a.blockIds(), a.dimension(), a.requiresSilkTouch(), a.isWoodLog()
                ));
            } else {
                execution.add(step);
            }
        }

        List<MineResource> sortedMines = new ArrayList<>(mines.values());
        sortedMines.sort(Comparator.comparingInt(m -> dimOrder(m.dimension())));

        // Merge identical SmeltItem steps at the position of their first occurrence
        Map<String, SmeltItem> mergedSmelts = new LinkedHashMap<>();
        for (PlanStep s : execution) {
            if (s instanceof SmeltItem sm) {
                String key = sm.inputItemId() + "|" + sm.outputItemId() + "|" + sm.fuelItemId();
                mergedSmelts.merge(key, sm, (a, b) -> {
                    int total = a.count() + b.count();
                    return new SmeltItem(a.inputItemId(), a.outputItemId(), total, a.fuelItemId(), Math.max(1, (total + 7) / 8));
                });
            }
        }
        Set<String> emittedSmelts = new HashSet<>();
        List<PlanStep> smeltMergedExec = new ArrayList<>(execution.size());
        for (PlanStep s : execution) {
            if (s instanceof SmeltItem sm) {
                String key = sm.inputItemId() + "|" + sm.outputItemId() + "|" + sm.fuelItemId();
                if (emittedSmelts.add(key)) {
                    smeltMergedExec.add(mergedSmelts.get(key));
                }
            } else {
                smeltMergedExec.add(s);
            }
        }

        // Merge template duplications and ensure they happen before any SmithItem consumes the seed template
        Map<String, CraftItem> mergedTemplateDups = new LinkedHashMap<>();
        List<PlanStep> normalExec = new ArrayList<>();
        for (PlanStep s : smeltMergedExec) {
            if (s instanceof CraftItem c && c.recipe().outputItemId().endsWith("_smithing_template")) {
                mergedTemplateDups.merge(c.recipe().id(), c, (a, b) -> new CraftItem(
                        a.recipe(), a.batches() + b.batches(), a.requiresTable(), a.slotItemIds()
                ));
            } else {
                normalExec.add(s);
            }
        }
        if (!mergedTemplateDups.isEmpty()) {
            int insertIdx = 0;
            for (int i = 0; i < normalExec.size(); i++) {
                if (normalExec.get(i) instanceof PlaceWorkstation p && "minecraft:crafting_table".equals(p.blockItemId())) {
                    insertIdx = i + 1;
                    break;
                }
            }
            normalExec.addAll(insertIdx, mergedTemplateDups.values());
        }

        List<PlanStep> out = new ArrayList<>(fetches.size() + sortedMines.size() + normalExec.size());
        out.addAll(fetches.values());
        out.addAll(sortedMines);
        out.addAll(normalExec);
        return Collections.unmodifiableList(out);
    }

    private static int dimOrder(String dim) {
        if ("minecraft:overworld".equals(dim)) return 0;
        if ("minecraft:the_nether".equals(dim)) return 1;
        return 2;
    }
}

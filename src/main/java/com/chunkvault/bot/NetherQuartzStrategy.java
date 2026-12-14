package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.BaritoneBridge;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link GatherStrategy} for harvesting {@code nether_quartz_ore}:
 * equips chestplate + 1 golden armor piece, fetches Fire Resistance potions & totems if in base,
 * transits via remembered Nether portals, mines quartz avoiding lava, and deposits back home.
 */
public final class NetherQuartzStrategy implements GatherStrategy {
    private enum Phase {
        IDLE,
        PREP_FETCH,
        WAIT_APPROVAL,
        TRANSIT_TO_NETHER,
        MINING_NETHER,
        CRAFT_PICKAXE,
        TRANSIT_TO_OVERWORLD,
        FLYING_TO_BASE_OVERWORLD,
        DEPOSITING_OVERWORLD,
        DONE,
        FAILED
    }

    private Phase phase = Phase.IDLE;
    private GatherRequest request;
    private BotStorageFetcher gearFetcher;
    private BotChestDepositor depositor;
    private BotSafety safety;
    private BotPickaxeCrafter pickaxeCrafter;

    private int initialQuartz;
    private int targetQuartz;
    private int junkDropCooldown;
    private int pickaxeCraftAttempts;
    private boolean checkedGold;
    private boolean checkedFireRes;
    private boolean checkedTotems;
    private boolean checkedPickaxe;
    private boolean portalApproved;
    private boolean combatPaused;
    private boolean drinkingFireRes;
    private int fireResTicks;
    private int fireResSavedSlot = -1;

    private BlockPos activeOre;
    private int approachTicks;
    private int miningTicks;
    private int exploreSteps;
    private boolean baritoneMineIssued;
    private int baritoneMineIdleTicks;
    private int overworldFlyTicks;
    private List<BlockPos> pendingOverworldDepositChests = List.of();
    private final Map<BlockPos, Long> unreachableOres = new HashMap<>();

    @Override
    public GatherRequest.ResourceKind kind() {
        return GatherRequest.ResourceKind.NETHER_QUARTZ;
    }

    @Override
    public boolean start(GatherRequest req, BotContext ctx) {
        Minecraft mc = ctx.mc();
        if (mc.player == null || mc.level == null) return false;
        if (!BaritoneBridge.isAvailable()) {
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.msg.no_baritone"));
            return false;
        }
        String dim = mc.level.dimension().identifier().toString();
        if ("minecraft:overworld".equals(dim)
                && ctx.travel().resolvePortalOrigin(mc, "minecraft:the_nether", null) == null) {
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.no_portal"));
            return false;
        }

        this.request = req;
        this.gearFetcher = new BotStorageFetcher(mc);
        this.depositor = new BotChestDepositor(mc);
        this.safety = new BotSafety(mc);
        this.pickaxeCrafter = new BotPickaxeCrafter(mc);
        this.initialQuartz = countQuartz(mc.player);
        this.targetQuartz = req != null && req.targetCount() > 0 ? req.targetCount() : 64;
        this.junkDropCooldown = 0;
        this.pickaxeCraftAttempts = 0;
        this.checkedGold = false;
        this.checkedFireRes = false;
        this.checkedTotems = false;
        this.checkedPickaxe = false;
        this.portalApproved = false;
        this.combatPaused = false;
        this.drinkingFireRes = false;
        this.fireResTicks = 0;
        this.fireResSavedSlot = -1;
        this.activeOre = null;
        this.approachTicks = 0;
        this.miningTicks = 0;
        this.exploreSteps = 0;
        this.baritoneMineIssued = false;
        this.baritoneMineIdleTicks = 0;
        this.overworldFlyTicks = 0;
        this.pendingOverworldDepositChests = List.of();
        this.unreachableOres.clear();

        if ("minecraft:the_nether".equals(dim)) {
            equipGroundArmorAndGold(mc, ctx.settings());
            phase = Phase.MINING_NETHER;
        } else {
            MaintenanceService.get().prepareForGroundWork(mc, ctx.settings());
            phase = Phase.PREP_FETCH;
        }
        chat(mc, "§a[ChunkVault] " + Lang.s("bot.quartz.started", targetQuartz));
        return true;
    }

    @Override
    public BotTask.Status tick(BotContext ctx) {
        Minecraft mc = ctx.mc();
        if (mc == null) {
            stop(ctx, "");
            return BotTask.Status.FAILED;
        }
        if (mc.player == null || mc.level == null || mc.gameMode == null) {
            if (mc.getConnection() != null) {
                return BotTask.Status.RUNNING;
            }
            stop(ctx, "");
            return BotTask.Status.FAILED;
        }
        ChunkVaultSettings cfg = ctx.settings();

        if (phase != Phase.WAIT_APPROVAL) {
            if (phase == Phase.MINING_NETHER && CombatGuard.isCombatPaused(mc, cfg)) {
                if (!combatPaused) {
                    combatPaused = true;
                    BotBlockBreaker.stop(mc);
                    BotDirectWalker.stop();
                    BaritoneBridge.stop();
                    baritoneMineIssued = false;
                    baritoneMineIdleTicks = 0;
                }
                return BotTask.Status.RUNNING;
            }
            combatPaused = false;
            MaintenanceService.get().tickOffhandTotem(mc, cfg);
            if (tickFireResDrink(mc)) {
                BaritoneBridge.stop();
                baritoneMineIssued = false;
                baritoneMineIdleTicks = 0;
                return BotTask.Status.RUNNING;
            }
            if (safety != null && safety.tickAutoEat(cfg.botAutoEat(), cfg.botMinHunger())) {
                BotBlockBreaker.stop(mc);
                BotDirectWalker.stop();
                BaritoneBridge.stop();
                baritoneMineIssued = false;
                baritoneMineIdleTicks = 0;
                return BotTask.Status.RUNNING;
            }
        }

        switch (phase) {
            case PREP_FETCH -> tickPrepFetch(mc, cfg, ctx);
            case WAIT_APPROVAL -> {
                if (!BotApprovalManager.get().hasPending() && phase == Phase.WAIT_APPROVAL) {
                    phase = Phase.PREP_FETCH;
                }
            }
            case TRANSIT_TO_NETHER -> {
                TravelService.PortalState ps = ctx.travel().tickPortalTransit(mc);
                if (ps == TravelService.PortalState.STAND_IN_PORTAL) {
                    equipGroundArmorAndGold(mc, cfg);
                } else if (ps == TravelService.PortalState.DONE) {
                    equipGroundArmorAndGold(mc, cfg);
                    phase = Phase.MINING_NETHER;
                } else if (ps == TravelService.PortalState.FAILED) {
                    if ("minecraft:the_nether".equals(mc.level.dimension().identifier().toString())) {
                        equipGroundArmorAndGold(mc, cfg);
                        phase = Phase.MINING_NETHER;
                    } else {
                        chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.portal_failed"));
                        phase = Phase.FAILED;
                        return BotTask.Status.FAILED;
                    }
                }
            }
            case MINING_NETHER -> tickMiningNether(mc, cfg, ctx);
            case CRAFT_PICKAXE -> tickCraftPickaxe(mc, cfg);
            case TRANSIT_TO_OVERWORLD -> {
                TravelService.PortalState ps = ctx.travel().tickPortalTransit(mc);
                if (ps == TravelService.PortalState.DONE) {
                    startDepositOverworld(mc, cfg, ctx);
                } else if (ps == TravelService.PortalState.FAILED) {
                    if ("minecraft:overworld".equals(mc.level.dimension().identifier().toString())) {
                        startDepositOverworld(mc, cfg, ctx);
                    } else {
                        chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.portal_failed"));
                        phase = Phase.FAILED;
                        return BotTask.Status.FAILED;
                    }
                }
            }
            case FLYING_TO_BASE_OVERWORLD -> {
                overworldFlyTicks++;
                if (overworldFlyTicks < 10) break;
                com.chunkvault.autopilot.ElytraAutopilot ap = com.chunkvault.autopilot.ElytraAutopilot.get();
                if (ap.state() == com.chunkvault.autopilot.ElytraAutopilot.State.PAUSED_ALERT) {
                    ap.stop();
                    equipGroundArmorAndGold(mc, cfg);
                    depositor.start(pendingOverworldDepositChests, s -> s.is(Items.QUARTZ), cfg.botChestClickDelay());
                    phase = Phase.DEPOSITING_OVERWORLD;
                } else if (!ap.isActive() && !mc.player.isFallFlying()) {
                    equipGroundArmorAndGold(mc, cfg);
                    depositor.start(pendingOverworldDepositChests, s -> s.is(Items.QUARTZ), cfg.botChestClickDelay());
                    phase = Phase.DEPOSITING_OVERWORLD;
                }
            }
            case DEPOSITING_OVERWORLD -> tickDepositingOverworld(mc, cfg);
            case DONE -> { return BotTask.Status.SUCCEEDED; }
            case FAILED -> { return BotTask.Status.FAILED; }
            default -> {}
        }
        return phase == Phase.DONE ? BotTask.Status.SUCCEEDED
                : (phase == Phase.FAILED ? BotTask.Status.FAILED : BotTask.Status.RUNNING);
    }

    private void tickPrepFetch(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        if (!gearFetcher.isFinished() && gearFetcher.tick() != BotStorageFetcher.State.IDLE) {
            return;
        }
        LocalPlayer player = mc.player;
        equipGroundArmorAndGold(mc, cfg);

        if (!checkedPickaxe) {
            checkedPickaxe = true;
            if (BotInventoryHelper.findAnyPickaxeSlot(player) < 0) {
                List<BlockPos> chests = ctx.storage().findBaseStorageChests(
                        mc, s -> !s.isEmpty() && s.is(net.minecraft.tags.ItemTags.PICKAXES), 128);
                if (!chests.isEmpty()) {
                    requestStorageTake(mc, chests,
                            s -> !s.isEmpty() && s.is(net.minecraft.tags.ItemTags.PICKAXES),
                            1, cfg, Lang.s("bot.quartz.take_pickaxe", chests.get(0).toShortString()));
                    return;
                }
                chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.no_pickaxe"));
                phase = Phase.FAILED;
                return;
            }
        }

        if (!checkedGold) {
            checkedGold = true;
            if (!hasAnyGoldArmor(player)) {
                List<BlockPos> chests = ctx.storage().findBaseStorageChests(
                        mc, BotInventoryHelper::isGoldArmorItem, 128);
                if (!chests.isEmpty()) {
                    requestStorageTake(mc, chests, BotInventoryHelper::isGoldArmorItem, 1, cfg,
                            Lang.s("bot.quartz.take_gold", chests.get(0).toShortString()));
                    return;
                }
            }
        }

        if (!checkedFireRes) {
            checkedFireRes = true;
            if (!hasFireResistancePotion(player)) {
                List<BlockPos> chests = ctx.storage().findBaseStorageChests(
                        mc, BotInventoryHelper::isFireResistancePotion, 128);
                if (!chests.isEmpty()) {
                    requestStorageTake(mc, chests, BotInventoryHelper::isFireResistancePotion, 1, cfg,
                            Lang.s("bot.quartz.take_fireres", chests.get(0).toShortString()));
                    return;
                }
            }
        }

        if (!checkedTotems && cfg.botFetchTotems() && cfg.botTotemTargetCount() > 0) {
            checkedTotems = true;
            int have = BotInventoryHelper.countTotems(player);
            if (have < cfg.botTotemTargetCount()) {
                int need = cfg.botTotemTargetCount() - have;
                List<BlockPos> chests = ctx.storage().findBaseStorageChests(
                        mc, s -> s.is(Items.TOTEM_OF_UNDYING), 128);
                if (!chests.isEmpty()) {
                    requestStorageTake(mc, chests, s -> s.is(Items.TOTEM_OF_UNDYING), need, cfg,
                            Lang.s("bot.approval.take_totems", need, chests.get(0).toShortString()));
                    return;
                } else if (have == 0 && cfg.botAskIfNoTotems()) {
                    phase = Phase.WAIT_APPROVAL;
                    BotApprovalManager.get().request(
                            BotApprovalManager.ActionType.PROCEED_WITHOUT_TOTEMS,
                            Lang.s("bot.approval.no_totems_proceed"),
                            Lang.s("bot.approval.no_totems_details"),
                            () -> phase = Phase.PREP_FETCH,
                            () -> stop(ctx, Lang.s("bot.msg.denied_stop", Lang.s("bot.approval.no_totems_proceed")))
                    );
                    return;
                }
            }
        }

        BlockPos portalPos = ctx.travel().resolvePortalOrigin(mc, "minecraft:the_nether", null);
        if (portalPos == null) {
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.no_portal"));
            phase = Phase.FAILED;
            return;
        }
        if (!portalApproved) {
            portalApproved = true;
            phase = Phase.WAIT_APPROVAL;
            BotApprovalManager.get().request(
                    BotApprovalManager.ActionType.PORTAL_ACTION,
                    Lang.s("bot.quartz.approve_portal", portalPos.toShortString()),
                    portalPos.toShortString(),
                    () -> {
                        if (ctx.travel().startPortalTransit(mc, "minecraft:the_nether", portalPos)) {
                            phase = Phase.TRANSIT_TO_NETHER;
                        } else {
                            phase = Phase.FAILED;
                        }
                    },
                    () -> stop(ctx, Lang.s("bot.msg.denied_stop", portalPos.toShortString()))
            );
            return;
        }
        if (ctx.travel().startPortalTransit(mc, "minecraft:the_nether", portalPos)) {
            phase = Phase.TRANSIT_TO_NETHER;
        } else {
            phase = Phase.FAILED;
        }
    }

    private void requestStorageTake(
            Minecraft mc,
            List<BlockPos> chests,
            java.util.function.Predicate<ItemStack> pred,
            int count,
            ChunkVaultSettings cfg,
            String title
    ) {
        phase = Phase.WAIT_APPROVAL;
        BotApprovalManager.get().request(
                BotApprovalManager.ActionType.TAKE_FROM_STORAGE,
                title,
                chests.get(0).toShortString(),
                () -> {
                    gearFetcher.start(chests, pred, count, cfg.botChestClickDelay());
                    phase = Phase.PREP_FETCH;
                },
                () -> phase = Phase.PREP_FETCH
        );
    }

    private void tickMiningNether(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        String dim = level.dimension().identifier().toString();
        if (!"minecraft:the_nether".equals(dim)) {
            if (ctx.travel().startPortalTransit(mc, "minecraft:the_nether", null)) {
                phase = Phase.TRANSIT_TO_NETHER;
            } else {
                phase = Phase.FAILED;
            }
            return;
        }

        int gained = collectedCount();
        if (junkDropCooldown > 0) {
            junkDropCooldown--;
        }
        int freeSlots = BotInventoryHelper.countFreeMainSlots(player.getInventory());
        if (freeSlots <= cfg.botMinFreeSlots() && junkDropCooldown == 0) {
            int junkSlot = BotInventoryHelper.findBestJunkSlotToDrop(
                    player.getInventory(),
                    java.util.Set.of(Items.QUARTZ, Items.NETHER_QUARTZ_ORE, Items.DIAMOND, Items.IRON_INGOT, Items.STICK));
            if (junkSlot >= 0) {
                ItemStack dropped = player.getInventory().getItem(junkSlot).copy();
                if (BotInventoryHelper.dropSlotStackAway(mc, junkSlot)) {
                    junkDropCooldown = 4;
                    if (freeSlots <= 1) {
                        chat(mc, "§7[ChunkVault] " + Lang.s("bot.univ.dropped_junk",
                                dropped.getHoverName().getString()));
                    }
                    return;
                }
            }
        }
        freeSlots = BotInventoryHelper.countFreeMainSlots(player.getInventory());
        if (gained >= targetQuartz || freeSlots <= cfg.botMinFreeSlots()) {
            BotBlockBreaker.stop(mc);
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            baritoneMineIssued = false;
            baritoneMineIdleTicks = 0;
            beginReturnThroughPortal(mc, ctx);
            return;
        }

        int pickSlot = BotInventoryHelper.findAnyPickaxeSlot(player);
        if (pickSlot < 0) {
            if (pickaxeCraftAttempts < 3 && pickaxeCrafter != null
                    && BotPickaxeCrafter.planFromInventory(
                            BotInventoryHelper.snapshotInventoryCounts(player), false).isPresent()) {
                BotBlockBreaker.stop(mc);
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllMiningSettings();
                baritoneMineIssued = false;
                baritoneMineIdleTicks = 0;
                pickaxeCraftAttempts++;
                if (pickaxeCrafter.start(null, cfg.botChestClickDelay())) {
                    phase = Phase.CRAFT_PICKAXE;
                    return;
                }
            }
            BotBlockBreaker.stop(mc);
            BaritoneBridge.stop();
            BaritoneBridge.restoreAllMiningSettings();
            baritoneMineIssued = false;
            baritoneMineIdleTicks = 0;
            chat(mc, "§e[ChunkVault] " + Lang.s("bot.quartz.no_pickaxe"));
            beginReturnThroughPortal(mc, ctx);
            return;
        }
        int pickHotbar = pickSlot < 9 ? pickSlot : BotInventoryHelper.findSpareHotbarSlot(player.getInventory());
        if (pickSlot >= 9) {
            BotInventoryHelper.moveSlotToHotbar(mc, pickSlot, pickHotbar);
        }

        if (!baritoneMineIssued) {
            if (pickHotbar >= 0 && pickHotbar < 9 && player.getInventory().getSelectedSlot() != pickHotbar) {
                player.getInventory().setSelectedSlot(pickHotbar);
            }
            BaritoneBridge.saveAndApplyAllowBreak(true);
            BaritoneBridge.saveAndApplyAllowPlace(true);
            BaritoneBridge.saveAndApplyMineScanDrops(true);
            if (BaritoneBridge.startMineBlocks(0, Blocks.NETHER_QUARTZ_ORE)) {
                baritoneMineIssued = true;
                baritoneMineIdleTicks = 0;
            } else {
                BaritoneBridge.restoreAllMiningSettings();
                beginReturnThroughPortal(mc, ctx);
            }
            return;
        }

        if (BaritoneBridge.isMineActive() || BaritoneBridge.isBusy()) {
            baritoneMineIdleTicks = 0;
        } else {
            baritoneMineIdleTicks++;
            if (baritoneMineIdleTicks >= 50) {
                BaritoneBridge.stop();
                BaritoneBridge.restoreAllMiningSettings();
                baritoneMineIssued = false;
                baritoneMineIdleTicks = 0;
                beginReturnThroughPortal(mc, ctx);
            }
        }
    }

    private void tickCraftPickaxe(Minecraft mc, ChunkVaultSettings cfg) {
        if (pickaxeCrafter == null) {
            phase = Phase.MINING_NETHER;
            return;
        }
        BotPickaxeCrafter.State st = pickaxeCrafter.tick();
        if (!pickaxeCrafter.isFinished()) {
            return;
        }
        if (st == BotPickaxeCrafter.State.DONE) {
            String pickName = VanillaRecipeCatalog.get().displayName(pickaxeCrafter.craftedPickaxeId());
            chat(mc, "§a[ChunkVault] " + Lang.s("bot.univ.crafted_pickaxe", pickName));
        }
        pickaxeCrafter.reset();
        baritoneMineIssued = false;
        baritoneMineIdleTicks = 0;
        phase = Phase.MINING_NETHER;
    }

    private void beginReturnThroughPortal(Minecraft mc, BotContext ctx) {
        BaritoneBridge.stop();
        BaritoneBridge.restoreAllMiningSettings();
        baritoneMineIssued = false;
        baritoneMineIdleTicks = 0;
        if (ctx.travel().startPortalTransit(mc, "minecraft:overworld", ctx.travel().lastNetherPortalPos())) {
            phase = Phase.TRANSIT_TO_OVERWORLD;
        } else {
            chat(mc, "§c[ChunkVault] " + Lang.s("bot.quartz.portal_failed"));
            phase = Phase.FAILED;
        }
    }

    private void startDepositOverworld(Minecraft mc, ChunkVaultSettings cfg, BotContext ctx) {
        BlockPos playerPos = mc.player != null ? mc.player.blockPosition() : null;
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        List<BlockPos> bufferChests = WoodcutterBot.rankChestsForBase(
                base.bufferChests,
                playerPos,
                java.util.Set.of(),
                base.beds,
                java.util.Set.of(),
                true,
                12
        );
        List<BlockPos> depositChests = WoodcutterBot.rankChestsForBase(
                base.depositChests,
                playerPos,
                java.util.Set.of(),
                base.beds,
                java.util.Set.of(),
                false,
                12
        );
        List<BlockPos> chests = WoodcutterBot.prioritizeBufferThenDeposit(bufferChests, depositChests);
        if (chests.isEmpty()) {
            chat(mc, "§a[ChunkVault] " + Lang.s("bot.quartz.done_overworld", collectedCount()));
            phase = Phase.DONE;
            return;
        }
        pendingOverworldDepositChests = chests;
        BlockPos firstChest = chests.get(0);
        if (TravelService.chooseTravelMode(mc, cfg, firstChest, false) == TravelService.TravelMode.ELYTRA_FLIGHT
                && ctx.travel().startElytraGoto(mc, cfg, firstChest, true)) {
            overworldFlyTicks = 0;
            phase = Phase.FLYING_TO_BASE_OVERWORLD;
            return;
        }
        depositor.start(chests, s -> s.is(Items.QUARTZ), cfg.botChestClickDelay());
        phase = Phase.DEPOSITING_OVERWORLD;
    }

    private void tickDepositingOverworld(Minecraft mc, ChunkVaultSettings cfg) {
        BotChestDepositor.State ds = depositor.tick();
        if (!depositor.isFinished()) return;
        chat(mc, "§a[ChunkVault] " + Lang.s("bot.quartz.done_overworld", collectedCount()));
        phase = (ds == BotChestDepositor.State.FAILED && countQuartz(mc.player) > initialQuartz)
                ? Phase.FAILED : Phase.DONE;
    }

    private BlockPos findNearestSafeQuartzOre(ClientLevel level, BlockPos origin, int radius) {
        long now = System.currentTimeMillis();
        unreachableOres.entrySet().removeIf(e -> e.getValue() <= now);
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        int minY = Math.max(level.getMinY() + 2, origin.getY() - 6);
        int maxY = Math.min(level.getMaxY() - 2, origin.getY() + 12);

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = origin.getX() + dx;
                int z = origin.getZ() + dz;
                if (!level.hasChunkAt(m.set(x, origin.getY(), z))) continue;
                for (int y = minY; y <= maxY; y++) {
                    m.set(x, y, z);
                    if (!level.getBlockState(m).is(Blocks.NETHER_QUARTZ_ORE)) continue;
                    BlockPos imm = m.immutable();
                    if (unreachableOres.containsKey(imm)) continue;
                    if (!isSafeFromLava(level, imm)) continue;
                    double d = imm.distSqr(origin);
                    if (d < bestDist) {
                        bestDist = d;
                        best = imm;
                    }
                }
            }
        }
        return best;
    }

    public static boolean isSafeFromLava(ClientLevel level, BlockPos pos) {
        if (level == null || pos == null) return false;
        for (Direction d : Direction.values()) {
            if (isLava(level, pos.relative(d))) return false;
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (isLava(level, pos.offset(dx, -2, dz))) return false;
            }
        }
        return true;
    }

    private static boolean isLava(ClientLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.is(Blocks.LAVA)) return true;
        FluidState fs = st.getFluidState();
        return !fs.isEmpty() && fs.is(FluidTags.LAVA);
    }

    private static void equipGroundArmorAndGold(Minecraft mc, ChunkVaultSettings cfg) {
        LocalPlayer player = mc.player;
        if (player == null) return;
        MaintenanceService.get().prepareForGroundWork(mc, cfg);
        if (hasAnyGoldArmor(player)) return;

        // Prefer non-chestplate gold pieces first so Chestplate armor stays equipped.
        Inventory inv = player.getInventory();
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < 36; i++) {
                ItemStack s = inv.getItem(i);
                if (!BotInventoryHelper.isGoldArmorItem(s)) continue;
                boolean isChest = s.is(Items.GOLDEN_CHESTPLATE);
                if ((pass == 0 && isChest) || (pass == 1 && !isChest)) continue;
                Equippable eq = s.get(net.minecraft.core.component.DataComponents.EQUIPPABLE);
                if (eq != null) {
                    BotInventoryHelper.equipArmorSlotFromInv(mc, i, eq.slot());
                    return;
                }
            }
        }
    }

    private static boolean hasAnyGoldArmor(LocalPlayer player) {
        if (player == null) return false;
        for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
            if (BotInventoryHelper.isGoldArmorItem(player.getItemBySlot(slot))) return true;
        }
        return false;
    }

    private static boolean hasFireResistancePotion(LocalPlayer player) {
        if (player == null) return false;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            if (BotInventoryHelper.isFireResistancePotion(inv.getItem(i))) return true;
        }
        return false;
    }

    private boolean tickFireResDrink(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null) return false;
        if (!drinkingFireRes) {
            if ((player.isOnFire() || player.isInLava()) && !player.hasEffect(MobEffects.FIRE_RESISTANCE)) {
                Inventory inv = player.getInventory();
                int potSlot = -1;
                for (int i = 0; i < 36; i++) {
                    if (BotInventoryHelper.isFireResistancePotion(inv.getItem(i))) {
                        potSlot = i;
                        break;
                    }
                }
                if (potSlot < 0) return false;
                int hb = potSlot < 9 ? potSlot : BotInventoryHelper.findSpareHotbarSlot(inv);
                if (potSlot >= 9 && !BotInventoryHelper.moveSlotToHotbar(mc, potSlot, hb)) return false;
                fireResSavedSlot = inv.getSelectedSlot();
                inv.setSelectedSlot(hb);
                mc.options.keyUse.setDown(true);
                drinkingFireRes = true;
                fireResTicks = 0;
                return true;
            }
            return false;
        }

        fireResTicks++;
        if (player.hasEffect(MobEffects.FIRE_RESISTANCE) || fireResTicks > 40) {
            drinkingFireRes = false;
            fireResTicks = 0;
            mc.options.keyUse.setDown(false);
            if (fireResSavedSlot >= 0 && fireResSavedSlot < 9) {
                player.getInventory().setSelectedSlot(fireResSavedSlot);
            }
            fireResSavedSlot = -1;
            return false;
        }
        mc.options.keyUse.setDown(true);
        return true;
    }

    private static int countQuartz(LocalPlayer player) {
        if (player == null) return 0;
        Inventory inv = player.getInventory();
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(Items.QUARTZ)) total += s.getCount();
        }
        return total;
    }

    @Override
    public void stop(BotContext ctx, String reason) {
        Minecraft mc = ctx != null ? ctx.mc() : Minecraft.getInstance();
        BotBlockBreaker.stop(mc);
        BotDirectWalker.stop();
        if (ctx != null) ctx.travel().stopAll();
        BaritoneBridge.restoreAllMiningSettings();
        baritoneMineIssued = false;
        baritoneMineIdleTicks = 0;
        if (gearFetcher != null) gearFetcher.reset();
        if (depositor != null) depositor.reset();
        if (safety != null) safety.reset();
        if (pickaxeCrafter != null) pickaxeCrafter.reset();
        if (drinkingFireRes && mc.options != null) mc.options.keyUse.setDown(false);
        drinkingFireRes = false;
        phase = Phase.IDLE;
        if (reason != null && !reason.isEmpty()) chat(mc, "§e[ChunkVault] " + reason);
    }

    @Override
    public String statusText() {
        return switch (phase) {
            case PREP_FETCH -> Lang.s("bot.state.fetching_gear");
            case WAIT_APPROVAL -> Lang.s("bot.state.waiting_approval");
            case TRANSIT_TO_NETHER -> Lang.s("bot.quartz.transit_nether");
            case MINING_NETHER -> Lang.s("bot.quartz.mining", collectedCount(), targetQuartz);
            case CRAFT_PICKAXE -> Lang.s("bot.univ.status_craft_pickaxe");
            case TRANSIT_TO_OVERWORLD -> Lang.s("bot.quartz.transit_overworld");
            case DEPOSITING_OVERWORLD -> Lang.s("bot.state.depositing");
            default -> Lang.s("bot.state.idle");
        };
    }

    @Override
    public int collectedCount() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return 0;
        return Math.max(0, countQuartz(mc.player) - initialQuartz);
    }

    @Override
    public HudProgress hudProgress(int queueRemaining) {
        int got = collectedCount();
        int tgt = Math.max(1, targetQuartz);
        String title = VanillaRecipeCatalog.get().displayName("minecraft:quartz");
        String countText = got + "/" + tgt;
        String detail = queueRemaining > 0 ? Lang.s("bot.hud.queue", queueRemaining) : "";
        double ratio = Math.max(0.0, Math.min(1.0, (double) got / tgt));
        return new HudProgress(title, countText, statusText(), detail, ratio);
    }

    private static void chat(Minecraft mc, String msg) {
        if (mc != null && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }
}

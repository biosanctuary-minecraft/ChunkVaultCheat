package com.chunkvault;

import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.ElytraLandingMode;
import com.chunkvault.autopilot.FireworkCrafter;
import com.chunkvault.autopilot.NetherElytraController;
import com.chunkvault.autopilot.NetherElytraPathfinder;
import com.chunkvault.autopilot.NetherSeedTerrain;
import com.chunkvault.autopilot.SafetyMonitor;
import com.chunkvault.bot.BotApprovalManager;
import com.chunkvault.bot.BotBlockBreaker;
import com.chunkvault.bot.BotContext;
import com.chunkvault.bot.BotInventoryHelper;
import com.chunkvault.bot.BotPickaxeCrafter;
import com.chunkvault.bot.BotSeedOracle;
import com.chunkvault.bot.BotTask;
import com.chunkvault.bot.BotTaskRunner;
import com.chunkvault.bot.CombatGuard;
import com.chunkvault.bot.GatherRequest;
import com.chunkvault.bot.LitematicMaterialReader;
import com.chunkvault.bot.LocalPathfinder;
import com.chunkvault.bot.ResourcePlanner;
import com.chunkvault.bot.TravelService;
import com.chunkvault.bot.VanillaRecipeCatalog;
import com.chunkvault.bot.WoodType;
import com.chunkvault.bot.WoodcutterBot;
import com.chunkvault.bot.WorldMemory;
import com.chunkvault.save.ChunkBlockDiffTracker;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.save.SeedStructureClassifier;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.MapPinFilter;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BotCoreTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(VanillaRegistries.createWorldLookup())
                .forEach(DataComponentInitializers.PendingComponents::apply);
    }

    @Test
    void baseStateZonesAndPropertiesRoundTrip() {
        AtomicInteger mutations = new AtomicInteger();
        BaseAreaStore.BaseState state = new BaseAreaStore.BaseState(mutations::incrementAndGet);

        state.addZone(new BaseAreaStore.BaseZone(
                "z1", "MainBase", "minecraft:overworld",
                100, -64, 200, -50, 319, 50, true, true
        ));
        state.addZone(new BaseAreaStore.BaseZone(
                "z2", "NetherHub", "minecraft:the_nether",
                -20, 0, -20, 20, 128, 20, true, true
        ));

        assertTrue(state.isProtected(new BlockPos(0, 64, 100), "minecraft:overworld"));
        assertFalse(state.isProtected(new BlockPos(0, 64, 100), "minecraft:the_nether"));
        assertTrue(state.isProtectedWithMargin(new BlockPos(105, 64, 100), "minecraft:overworld", 6));
        assertFalse(state.isProtectedWithMargin(new BlockPos(110, 64, 100), "minecraft:overworld", 6));

        state.addBed(new BlockPos(12, 70, 80), "minecraft:overworld");
        state.addDepositChest(new BlockPos(15, 70, 82), "minecraft:overworld");
        state.addBufferChest(new BlockPos(16, 70, 83), "minecraft:overworld");
        state.addGearChest(new BlockPos(18, 70, 82), "minecraft:overworld");
        state.addCraftingTable(new BlockPos(14, 70, 82), "minecraft:overworld");
        state.addOrUpdatePortal(new BaseAreaStore.PortalEntry(
                "ow_portal_1", "minecraft:overworld",
                new BlockPos(40, 65, 90), new BlockPos(5, 65, 11), true, 123456L
        ));
        state.setForbidPortalNearPlayer(true);
        state.setNoPortalPlayerRadius(150);
        state.setPinnedNoPortalAnchor(new BlockPos(500, 64, 500), "minecraft:overworld", 64);

        Properties saved = state.toProperties();
        BaseAreaStore.BaseState reloaded = new BaseAreaStore.BaseState(null);
        reloaded.fromProperties(saved);

        assertEquals(2, reloaded.zones.size());
        assertTrue(reloaded.isProtected(new BlockPos(12, 70, 80), "minecraft:overworld"));
        assertEquals(new BlockPos(12, 70, 80), reloaded.effectiveBedPos());
        assertEquals(1, reloaded.depositChests.size());
        assertEquals(1, reloaded.bufferChests.size());
        assertEquals(new BlockPos(16, 70, 83), reloaded.bufferChests.get(0));
        assertEquals(1, reloaded.gearChests.size());
        assertEquals(1, reloaded.portals.size());
        assertEquals(new BlockPos(5, 65, 11), reloaded.portals.get(0).linkedPos());
        assertTrue(reloaded.forbidPortalNearPlayer);
        assertEquals(150, reloaded.noPortalPlayerRadius);
        assertTrue(reloaded.pinnedNoPortalEnabled);
        assertTrue(mutations.get() > 0);
    }

    @Test
    void portalNoBuildPolicyRespectsBasePinnedAnchorAndOtherPlayers() {
        BaseAreaStore.BaseState state = new BaseAreaStore.BaseState(null);
        state.addZone(new BaseAreaStore.BaseZone(
                "b1", "Base", "minecraft:overworld", -32, -64, -32, 32, 319, 32, true, true
        ));
        state.setPinnedNoPortalAnchor(new BlockPos(500, 64, 500), "minecraft:overworld", 64);
        state.setForbidPortalNearPlayer(true);
        state.setNoPortalPlayerRadius(128);
        state.setNoPortalMode(BaseAreaStore.PortalNoBuildMode.BOTH);

        assertFalse(state.canBuildPortalAt(new BlockPos(0, 64, 0), "minecraft:overworld",
                new BlockPos(2000, 64, 2000), List.of()).allowed());

        assertFalse(state.canBuildPortalAt(new BlockPos(520, 64, 520), "minecraft:overworld",
                new BlockPos(2000, 64, 2000), List.of()).allowed());

        assertFalse(state.canBuildPortalAt(new BlockPos(2050, 64, 2000), "minecraft:overworld",
                new BlockPos(2000, 64, 2000), List.of()).allowed());

        assertFalse(state.canBuildPortalAt(new BlockPos(3000, 64, 3000), "minecraft:overworld",
                new BlockPos(1000, 64, 1000), List.of(new BlockPos(3050, 64, 3000))).allowed());

        assertTrue(state.canBuildPortalAt(new BlockPos(3000, 64, 3000), "minecraft:overworld",
                new BlockPos(1000, 64, 1000), List.of(new BlockPos(3500, 64, 3500))).allowed());
    }

    @Test
    void approvalManagerApproveAlwaysAndDenyWorkflows() {
        AtomicBoolean ask = new AtomicBoolean(true);
        Set<BotApprovalManager.ActionType> autoSet = EnumSet.noneOf(BotApprovalManager.ActionType.class);
        AtomicInteger prompts = new AtomicInteger();

        BotApprovalManager mgr = new BotApprovalManager(
                ask::get,
                autoSet::contains,
                (type, val) -> {
                    if (val) autoSet.add(type);
                    else autoSet.remove(type);
                },
                p -> prompts.incrementAndGet()
        );

        AtomicInteger runs = new AtomicInteger();
        AtomicInteger denies = new AtomicInteger();

        mgr.request(BotApprovalManager.ActionType.CHOP_WOOD, "Chop oak", "10,64,20",
                runs::incrementAndGet, denies::incrementAndGet);
        assertTrue(mgr.hasPending());
        assertEquals(0, runs.get());
        assertTrue(mgr.approveOnce());
        assertFalse(mgr.hasPending());
        assertEquals(1, runs.get());
        assertFalse(autoSet.contains(BotApprovalManager.ActionType.CHOP_WOOD));

        mgr.request(BotApprovalManager.ActionType.CHOP_WOOD, "Chop oak 2", "",
                runs::incrementAndGet, denies::incrementAndGet);
        assertTrue(mgr.hasPending());
        assertTrue(mgr.deny());
        assertEquals(1, denies.get());
        assertEquals(1, runs.get());

        mgr.request(BotApprovalManager.ActionType.ELYTRA_FLIGHT, "Fly forest", "",
                runs::incrementAndGet, denies::incrementAndGet);
        assertTrue(mgr.approveAlways());
        assertTrue(autoSet.contains(BotApprovalManager.ActionType.ELYTRA_FLIGHT));
        assertEquals(2, runs.get());

        int beforePrompt = prompts.get();
        mgr.request(BotApprovalManager.ActionType.ELYTRA_FLIGHT, "Fly home", "",
                runs::incrementAndGet, denies::incrementAndGet);
        assertFalse(mgr.hasPending());
        assertEquals(3, runs.get());
        assertEquals(beforePrompt, prompts.get());
    }

    @Test
    void seedOracleFindsBiomeOutsideProtectedBase() {
        assertEquals(Optional.of(12345L).get(), BotSeedOracle.parseSeedString("12345").orElseThrow());
        assertTrue(BotSeedOracle.parseSeedString("9b9t").isPresent());

        BaseAreaStore.BaseZone baseZone = new BaseAreaStore.BaseZone(
                "z", "Home", "minecraft:overworld", -256, -64, -256, 256, 319, 256, true, true
        );
        Optional<BotSeedOracle.BiomeSearchResult> res = BotSeedOracle.get().findNearestOverworldBiome(
                123456789L,
                new BlockPos(0, 64, 0),
                WoodType.ANY.biomes(),
                6000,
                64,
                List.of(baseZone),
                32,
                List.of(),
                0
        );
        assertTrue(res.isPresent(), "Expected forest biome within 6000 blocks for test seed");
        BlockPos found = res.get().pos();
        assertFalse(baseZone.containsXZWithMargin(found.getX(), found.getZ(), "minecraft:overworld", 32));
        // Deterministic slime check smoke call
        BotSeedOracle.isSlimeChunk(123456789L, found.getX() >> 4, found.getZ() >> 4);
    }

    @Test
    void fireworkCrafterComputesCraftableRockets() {
        assertEquals(0, FireworkCrafter.computeCraftableRockets(0, 10));
        assertEquals(0, FireworkCrafter.computeCraftableRockets(10, 0));
        assertEquals(0, FireworkCrafter.computeCraftableRockets(-1, 5));
        assertEquals(3, FireworkCrafter.computeCraftableRockets(1, 5));
        assertEquals(12, FireworkCrafter.computeCraftableRockets(10, 4));
    }

    @Test
    void essentialBotItemClassifierProtectsGearAndAllowsClutter() {
        assertTrue(BotInventoryHelper.isEssentialBotItem(ItemStack.EMPTY));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.NETHERITE_PICKAXE)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.DIAMOND_AXE)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.NETHERITE_SWORD)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.ELYTRA)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.FIREWORK_ROCKET)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.PAPER)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.GUNPOWDER)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.TOTEM_OF_UNDYING)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.COOKED_BEEF)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.SHULKER_BOX)));
        assertTrue(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.OAK_SAPLING)));

        assertFalse(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.SANDSTONE)));
        assertFalse(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.COBBLESTONE)));
        assertFalse(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.DIRT)));
        assertFalse(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.IRON_INGOT)));
        assertFalse(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.HOPPER)));
        assertFalse(BotInventoryHelper.isEssentialBotItem(new ItemStack(Items.STICK)));
    }

    @Test
    void rankChestsPrefersOpenedBaseCoreOverDistantUndergroundChests() {
        BlockPos playerPos = new BlockPos(7496, 80, -11178);
        BlockPos buriedNearChest = new BlockPos(7492, 68, -11178);
        BlockPos deepMineChest = new BlockPos(7631, -32, -11256);
        BlockPos baseChest1 = new BlockPos(8323, 72, -12045);
        BlockPos baseChest2 = new BlockPos(8325, 72, -12029);
        BlockPos bedAnchor = new BlockPos(8322, 77, -12052);

        List<BlockPos> all = List.of(buriedNearChest, deepMineChest, baseChest1, baseChest2);
        Set<BlockPos> opened = Set.of(baseChest1, baseChest2);
        List<BlockPos> ranked = WoodcutterBot.rankChestsForBase(
                all, playerPos, opened, List.of(bedAnchor), Set.of(), false, 12
        );

        assertEquals(2, ranked.size());
        assertTrue(ranked.contains(baseChest1));
        assertTrue(ranked.contains(baseChest2));
        assertFalse(ranked.contains(buriedNearChest));
        assertFalse(ranked.contains(deepMineChest));

        List<BlockPos> filtered = WoodcutterBot.rankChestsForBase(
                all, playerPos, opened, List.of(bedAnchor), Set.of(baseChest1), false, 1
        );
        assertEquals(List.of(baseChest2), filtered);
    }

    @Test
    void blockBreakerSuppressionAndReachClamping() {
        var eye = new net.minecraft.world.phys.Vec3(10.5, 65.62, -5.5);
        var highLog = new BlockPos(10, 68, -5);
        var clamped = BotBlockBreaker.closestPointOnBlock(eye, highLog);
        assertEquals(68.05, clamped.y, 1e-6);
        assertTrue(eye.distanceTo(clamped) < 2.5);

        BotBlockBreaker.setActiveForTest(null);
        assertFalse(BotBlockBreaker.shouldSuppressVanillaStop());

        BotBlockBreaker.setActiveForTest(highLog);
        assertTrue(BotBlockBreaker.shouldSuppressVanillaStop());

        BotBlockBreaker.onClientTick();
        assertTrue(BotBlockBreaker.shouldSuppressVanillaStop());
        for (int i = 0; i < 6; i++) {
            BotBlockBreaker.onClientTick();
        }
        assertFalse(BotBlockBreaker.shouldSuppressVanillaStop());
        BotBlockBreaker.setActiveForTest(null);
    }

    @Test
    void taskRunnerHandlesTimeoutAndRetriesAndLitematicReaderParsesMaterials() throws Exception {
        BotTaskRunner runner = new BotTaskRunner();
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger cancels = new AtomicInteger();
        runner.push(new BotTask() {
            @Override public String id() { return "t1"; }
            @Override public String label() { return "RetryTask"; }
            @Override public int timeoutTicks() { return 2; }
            @Override public int maxRetries() { return 1; }
            @Override public void onCancel(BotContext ctx) { cancels.incrementAndGet(); }
            @Override public Status tick(BotContext ctx) {
                int a = attempts.incrementAndGet();
                return a >= 4 ? Status.SUCCEEDED : Status.RUNNING;
            }
        });
        assertFalse(runner.isEmpty());
        assertEquals(BotTask.Status.RUNNING, runner.tick(null)); // tick 1 -> attempt 1
        assertEquals(BotTask.Status.RUNNING, runner.tick(null)); // tick 2 -> attempt 2
        assertEquals(BotTask.Status.RUNNING, runner.tick(null)); // tick 3 > timeout(2) -> retry 1 (cancels=1)
        assertEquals(1, cancels.get());
        assertEquals(BotTask.Status.RUNNING, runner.tick(null)); // attempt 3
        assertEquals(BotTask.Status.SUCCEEDED, runner.tick(null)); // attempt 4 -> succeeded
        assertTrue(runner.isEmpty());

        // Synthetic compressed .litematic test (2x1x2 = 4 blocks: 2 oak_planks, 1 quartz_block, 1 air)
        net.minecraft.nbt.CompoundTag root = new net.minecraft.nbt.CompoundTag();
        net.minecraft.nbt.CompoundTag regions = new net.minecraft.nbt.CompoundTag();
        net.minecraft.nbt.CompoundTag reg = new net.minecraft.nbt.CompoundTag();
        net.minecraft.nbt.CompoundTag size = new net.minecraft.nbt.CompoundTag();
        size.putInt("x", 2);
        size.putInt("y", 1);
        size.putInt("z", 2);
        reg.put("Size", size);

        net.minecraft.nbt.ListTag palette = new net.minecraft.nbt.ListTag();
        net.minecraft.nbt.CompoundTag p0 = new net.minecraft.nbt.CompoundTag();
        p0.putString("Name", "minecraft:air");
        net.minecraft.nbt.CompoundTag p1 = new net.minecraft.nbt.CompoundTag();
        p1.putString("Name", "minecraft:oak_planks");
        net.minecraft.nbt.CompoundTag p2 = new net.minecraft.nbt.CompoundTag();
        p2.putString("Name", "minecraft:quartz_block");
        palette.add(p0);
        palette.add(p1);
        palette.add(p2);
        reg.put("BlockStatePalette", palette);
        // 4 entries * 2 bits/entry = 8 bits: idx 1, idx 1, idx 2, idx 0 => 0b00_10_01_01 = 0x25
        reg.putLongArray("BlockStates", new long[]{0x25L});
        regions.put("Main", reg);
        root.put("Regions", regions);

        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        net.minecraft.nbt.NbtIo.writeCompressed(root, baos);
        Map<String, Integer> mats = LitematicMaterialReader.parse(new java.io.ByteArrayInputStream(baos.toByteArray()));
        assertEquals(2, mats.get("minecraft:oak_planks"));
        assertEquals(1, mats.get("minecraft:quartz_block"));
        assertFalse(mats.containsKey("minecraft:air"));

        GatherRequest qReq = LitematicMaterialReader.toGatherRequest("minecraft:quartz_block", 2);
        assertNotNull(qReq);
        assertEquals(GatherRequest.ResourceKind.NETHER_QUARTZ, qReq.kind());
        assertEquals(8, qReq.targetCount());
    }

    @Test
    void elytraAndChestplateNeverDepositedAsLoot() {
        ItemStack elytra = new ItemStack(Items.ELYTRA);
        ItemStack chestplate = new ItemStack(Items.NETHERITE_CHESTPLATE);
        assertFalse(WoodcutterBot.isLootDepositable(elytra, WoodType.ANY, true));
        assertFalse(WoodcutterBot.isLootDepositable(chestplate, WoodType.ANY, true));
        assertTrue(BotInventoryHelper.isEssentialBotItem(elytra));
        assertTrue(BotInventoryHelper.isEssentialBotItem(chestplate));
    }

    @Test
    void proceedWithoutTotemsApprovalAndClamping() {
        BotApprovalManager mgr = new BotApprovalManager(() -> true, t -> false, (t, v) -> {}, p -> {});
        AtomicInteger runs = new AtomicInteger();
        AtomicInteger denies = new AtomicInteger();

        mgr.request(BotApprovalManager.ActionType.PROCEED_WITHOUT_TOTEMS,
                "Proceed without totems?", "", runs::incrementAndGet, denies::incrementAndGet);
        assertTrue(mgr.hasPending());
        assertEquals(BotApprovalManager.ActionType.PROCEED_WITHOUT_TOTEMS, mgr.pending().type());
        assertTrue(mgr.approveOnce());
        assertEquals(1, runs.get());
        assertEquals(0, denies.get());
        assertFalse(mgr.hasPending());
    }

    @Test
    void combatGuardHysteresisPausesAndResumesCleanly() {
        CombatGuard.PauseTracker tracker = new CombatGuard.PauseTracker(3);
        assertFalse(tracker.tick(false));
        assertTrue(tracker.tick(true));
        // Still paused during 3 hold ticks after threat ends
        assertTrue(tracker.tick(false));
        assertTrue(tracker.tick(false));
        assertTrue(tracker.tick(false));
        // Resumes on the next tick once clear
        assertFalse(tracker.tick(false));

        tracker.tick(true);
        tracker.reset();
        assertFalse(tracker.tick(false));
    }

    @Test
    void netherQuartzHelpersAndPortalLookup() {
        assertTrue(BotInventoryHelper.isGoldArmorItem(new ItemStack(Items.GOLDEN_BOOTS)));
        assertTrue(BotInventoryHelper.isGoldArmorItem(new ItemStack(Items.GOLDEN_HELMET)));
        assertFalse(BotInventoryHelper.isGoldArmorItem(new ItemStack(Items.NETHERITE_CHESTPLATE)));

        ItemStack firePotion = net.minecraft.world.item.alchemy.PotionContents.createItemStack(
                Items.POTION, net.minecraft.world.item.alchemy.Potions.FIRE_RESISTANCE);
        ItemStack waterBottle = new ItemStack(Items.POTION);
        assertTrue(BotInventoryHelper.isFireResistancePotion(firePotion));
        assertFalse(BotInventoryHelper.isFireResistancePotion(waterBottle));

        List<BaseAreaStore.PortalEntry> portals = List.of(
                new BaseAreaStore.PortalEntry("Far", "minecraft:overworld", new BlockPos(500, 64, 500), null, false, 1L),
                new BaseAreaStore.PortalEntry("Near", "minecraft:overworld", new BlockPos(10, 64, 10), null, false, 1L),
                new BaseAreaStore.PortalEntry("Nether1", "minecraft:the_nether", new BlockPos(2, 64, 2), null, false, 1L)
        );
        BaseAreaStore.PortalEntry foundOw = WorldMemory.findNearestPortal(portals, "minecraft:overworld", BlockPos.ZERO);
        assertNotNull(foundOw);
        assertEquals("Near", foundOw.name());
        assertEquals(new BlockPos(1, 64, 1), foundOw.expectedOppositePos());
    }

    @Test
    void seedStructureClassifierAndBaseProtectionOriginRules() {
        assertTrue(SeedStructureClassifier.loadedRuleCount() >= 10, "Expected vanilla BuiltinStructureSets loaded");
        boolean a = SeedStructureClassifier.isLikelyNaturalStructureAt(748021276132123502L, "minecraft:overworld", 0, 64, 0);
        boolean b = SeedStructureClassifier.isLikelyNaturalStructureAt(748021276132123502L, "minecraft:overworld", 0, 64, 0);
        assertEquals(a, b);

        // Chest inside BaseZone or player-placed is NEVER ORIGIN_NATURAL
        assertEquals(ContainerDatabase.ORIGIN_UNKNOWN,
                ContainerDatabase.resolveOriginWithBaseAndSeed(
                        ContainerDatabase.ORIGIN_NATURAL, false, true, false,
                        java.util.OptionalLong.of(748021276132123502L), "minecraft:overworld", 0, 64, 0));
        assertEquals(ContainerDatabase.ORIGIN_PLAYER,
                ContainerDatabase.resolveOriginWithBaseAndSeed(
                        ContainerDatabase.ORIGIN_NATURAL, true, false, false,
                        java.util.OptionalLong.of(748021276132123502L), "minecraft:overworld", 0, 64, 0));
        assertTrue(MapPinFilter.hideNatural());
    }

    @Test
    void fastDiveLandingTransitionsDiveFlareAndTouchdownSafely() {
        assertEquals(ElytraLandingMode.FAST_DIVE, ElytraLandingMode.byId(null));
        assertEquals(ElytraLandingMode.SPIRAL, ElytraLandingMode.FAST_DIVE.next());
        assertEquals(ElytraLandingMode.SPIRAL, ElytraLandingMode.byId("spiral"));

        double lowFlare = ElytraAutopilot.computeFlareAltitude(-0.4);
        double fastFlare = ElytraAutopilot.computeFlareAltitude(-2.0);
        assertTrue(lowFlare >= 20.0 && lowFlare <= 25.0);
        assertTrue(fastFlare >= 20.0 && fastFlare <= 25.0);

        ElytraAutopilot.FastLandingControl dive = ElytraAutopilot.computeFastLandingControl(
                ElytraAutopilot.FastLandingPhase.APPROACH, 4.0, 180.0, -0.8, 18.0);
        assertEquals(ElytraAutopilot.FastLandingPhase.DIVE, dive.nextPhase());
        assertTrue(dive.targetPitch() >= 55.0f && dive.targetPitch() <= 70.0f);
        assertFalse(dive.brakingTurn());

        ElytraAutopilot.FastLandingControl flareStart = ElytraAutopilot.computeFastLandingControl(
                ElytraAutopilot.FastLandingPhase.DIVE, 6.0, 22.0, -1.8, 28.0);
        assertEquals(ElytraAutopilot.FastLandingPhase.FLARE, flareStart.nextPhase());
        assertTrue(flareStart.targetPitch() <= -35.0f && flareStart.targetPitch() >= -45.0f);
        assertTrue(flareStart.pitchStep() >= 20.0f);

        ElytraAutopilot.FastLandingControl flareHold = ElytraAutopilot.computeFastLandingControl(
                ElytraAutopilot.FastLandingPhase.FLARE, 5.0, 12.0, -0.1, 26.0);
        assertEquals(ElytraAutopilot.FastLandingPhase.FLARE, flareHold.nextPhase());
        assertTrue(flareHold.targetPitch() <= -35.0f && flareHold.targetPitch() >= -45.0f);
        assertTrue(flareHold.brakingTurn());

        ElytraAutopilot.FastLandingControl finalGlide = ElytraAutopilot.computeFastLandingControl(
                ElytraAutopilot.FastLandingPhase.FLARE, 6.0, 12.0, -0.15, 8.0);
        assertEquals(ElytraAutopilot.FastLandingPhase.FINAL_GLIDE, finalGlide.nextPhase());
        assertTrue(finalGlide.targetPitch() >= 8.0f && finalGlide.targetPitch() <= 24.0f);

        ElytraAutopilot.FastLandingControl touchdown = ElytraAutopilot.computeFastLandingControl(
                ElytraAutopilot.FastLandingPhase.FINAL_GLIDE, 3.0, 4.0, -0.22, 7.5);
        assertEquals(ElytraAutopilot.FastLandingPhase.TOUCHDOWN, touchdown.nextPhase());
        assertTrue(touchdown.targetPitch() >= -10.0f && touchdown.targetPitch() <= 2.0f);

        ElytraAutopilot.FastLandingControl reFlare = ElytraAutopilot.computeFastLandingControl(
                ElytraAutopilot.FastLandingPhase.TOUCHDOWN, 2.0, 4.5, -0.65, 10.0);
        assertEquals(ElytraAutopilot.FastLandingPhase.FLARE, reFlare.nextPhase());
        assertTrue(reFlare.targetPitch() <= -35.0f);
    }

    @Test
    void woodcutterWholeTreeAndNoPingPongInventoryLogic() {
        for (int h = 1; h <= 6; h++) {
            assertTrue(WoodcutterBot.isColumnHeightValid(h, 6));
        }
        assertFalse(WoodcutterBot.isColumnHeightValid(7, 6));

        // Picked up 5 logs when minFreeSlots=4 and 59 stack room remains -> MUST NOT trigger home trip
        assertFalse(WoodcutterBot.shouldStopChoppingForInventory(4, 4, 59, 5, 64));
        // Infinite mode with partial stack room -> MUST NOT fly home after 1 log
        assertFalse(WoodcutterBot.shouldStopChoppingForInventory(4, 4, 63, 1, 0));
        // Full inventory with 0 room -> MUST return home
        assertTrue(WoodcutterBot.shouldStopChoppingForInventory(0, 4, 0, 64, 0));
        // Low free slots AND partial stack nearly full (< 12 room) -> MUST return home
        assertTrue(WoodcutterBot.shouldStopChoppingForInventory(2, 4, 4, 60, 0));

        GatherRequest r1 = new GatherRequest(GatherRequest.ResourceKind.WOOD, "OAK", 64);
        GatherRequest r2 = new GatherRequest(GatherRequest.ResourceKind.WOOD, "oak", 128);
        assertTrue(r1.sameTarget(r2));
        assertEquals(64, r1.targetCount());
        assertEquals(128, r2.targetCount());
    }

    @Test
    void travelModeSelectionAndOakBranchReachFiltering() {
        assertEquals(TravelService.TravelMode.DIRECT_WALK,
                TravelService.chooseTravelMode(6.0, "minecraft:overworld", true, true, 32, 4, false, false));
        assertEquals(TravelService.TravelMode.BARITONE_WALK,
                TravelService.chooseTravelMode(6.0, "minecraft:overworld", true, true, 32, 4, false, true));
        assertEquals(TravelService.TravelMode.BARITONE_WALK,
                TravelService.chooseTravelMode(35.0, "minecraft:overworld", true, true, 32, 4, false, false));
        assertEquals(TravelService.TravelMode.ELYTRA_FLIGHT,
                TravelService.chooseTravelMode(1000.0, "minecraft:overworld", true, true, 32, 4, false, false));
        assertEquals(TravelService.TravelMode.BARITONE_WALK,
                TravelService.chooseTravelMode(1000.0, "minecraft:the_nether", true, true, 32, 4, false, false));
        assertEquals(TravelService.TravelMode.BARITONE_WALK,
                TravelService.chooseTravelMode(1000.0, "minecraft:overworld", true, true, 32, 4, true, false));
        assertEquals(TravelService.TravelMode.BARITONE_WALK,
                TravelService.chooseTravelMode(1000.0, "minecraft:overworld", true, false, 32, 4, false, false));

        assertTrue(BotBlockBreaker.canReachFromStandPos(new BlockPos(0, 64, 0), new BlockPos(0, 68, 0), 4.4));
        assertFalse(BotBlockBreaker.canReachFromStandPos(new BlockPos(0, 64, 0), new BlockPos(0, 71, 0), 4.4));
    }

    @Test
    void localPathfinderRoutesAroundWallsAndRespectsHeadroomAndDrops() {
        // 1. Routes around a 3-wide trunk/wall at z=3 (x=-1..1) from (0,64,0) to (0,64,6)
        Set<BlockPos> blocked = new java.util.HashSet<>();
        for (int wx = -1; wx <= 1; wx++) {
            blocked.add(new BlockPos(wx, 64, 3));
            blocked.add(new BlockPos(wx, 65, 3));
        }
        LocalPathfinder.WalkGrid wallGrid = new LocalPathfinder.WalkGrid() {
            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return y == 63 && !blocked.contains(new BlockPos(x, 64, z));
            }

            @Override
            public boolean isPassable(int x, int y, int z) {
                return y >= 64 && !blocked.contains(new BlockPos(x, y, z));
            }
        };
        List<BlockPos> wallPath = LocalPathfinder.findPath(
                wallGrid, new BlockPos(0, 64, 0), new BlockPos(0, 64, 6), 12, 0);
        assertNotNull(wallPath);
        assertEquals(new BlockPos(0, 64, 6), wallPath.get(wallPath.size() - 1));
        for (BlockPos wp : wallPath) {
            assertFalse(blocked.contains(wp), "Path entered blocked wall at " + wp);
        }

        // 2. Headroom check on 1-block step-up at (0,64,2)->(0,65,3): blocked at (0,66,2) vs clear
        LocalPathfinder.WalkGrid stepLowLeafGrid = new LocalPathfinder.WalkGrid() {
            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return (z < 3 && y == 63) || (z >= 3 && y == 64);
            }

            @Override
            public boolean isPassable(int x, int y, int z) {
                if (x == 0 && z == 2 && y == 66) return false; // low leaves block jump headroom
                return (z < 3 && y >= 64) || (z >= 3 && y >= 65);
            }
        };
        // Detours laterally at x != 0 to climb step where headroom is clear
        List<BlockPos> stepPath = LocalPathfinder.findPath(
                stepLowLeafGrid, new BlockPos(0, 64, 0), new BlockPos(0, 65, 4), 10, 0);
        assertNotNull(stepPath);
        assertFalse(stepPath.contains(new BlockPos(0, 65, 3)), "Must not jump straight under low headroom");

        // 3. Enclosed wall returns null immediately (zero bumping into wall)
        LocalPathfinder.WalkGrid closedBoxGrid = new LocalPathfinder.WalkGrid() {
            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return y == 63;
            }

            @Override
            public boolean isPassable(int x, int y, int z) {
                return z != 3 && y >= 64;
            }
        };
        assertNull(LocalPathfinder.findPath(closedBoxGrid, new BlockPos(0, 64, 0), new BlockPos(0, 64, 6), 8, 0));

        // 4. Safe 2-block drop works, 3-block drop is refused
        LocalPathfinder.WalkGrid twoDropGrid = new LocalPathfinder.WalkGrid() {
            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return (z < 2 && y == 63) || (z >= 2 && y == 61);
            }

            @Override
            public boolean isPassable(int x, int y, int z) {
                return (z < 2 && y >= 64) || (z >= 2 && y >= 62);
            }
        };
        assertNotNull(LocalPathfinder.findPath(twoDropGrid, new BlockPos(0, 64, 0), new BlockPos(0, 62, 3), 8, 0));

        LocalPathfinder.WalkGrid threeDropGrid = new LocalPathfinder.WalkGrid() {
            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return (z < 2 && y == 63) || (z >= 2 && y == 60);
            }

            @Override
            public boolean isPassable(int x, int y, int z) {
                return (z < 2 && y >= 64) || (z >= 2 && y >= 61);
            }
        };
        assertNull(LocalPathfinder.findPath(threeDropGrid, new BlockPos(0, 64, 0), new BlockPos(0, 61, 3), 8, 0));
    }

    @Test
    void portalEntrySelectsBottomSillAndLocalPathfinderStepsOntoRaisedPortal() {
        List<BlockPos> candidates = List.of(
                new BlockPos(10, 66, 10),
                new BlockPos(10, 64, 11),
                new BlockPos(10, 64, 10),
                new BlockPos(10, 65, 10)
        );
        BlockPos chosen = TravelService.selectLowestStandablePortalBlock(candidates, new BlockPos(8, 63, 10));
        assertEquals(new BlockPos(10, 64, 10), chosen);

        // Raised Nether portal: obsidian sill at y=63 (portal interior at x=4, y=64..66, z=0..1),
        // obsidian side pillars at x=4, z=-1 and z=2 (y=63..67). Player starts on ground y=63 at (0,63,0).
        Set<BlockPos> pillars = Set.of(
                new BlockPos(4, 64, -1), new BlockPos(4, 65, -1), new BlockPos(4, 66, -1),
                new BlockPos(4, 64, 2), new BlockPos(4, 65, 2), new BlockPos(4, 66, 2)
        );
        LocalPathfinder.WalkGrid portalGrid = new LocalPathfinder.WalkGrid() {
            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                if (x == 4 && z >= -1 && z <= 2) {
                    return y == 63; // raised obsidian sill
                }
                return y == 62;
            }

            @Override
            public boolean isPassable(int x, int y, int z) {
                if (pillars.contains(new BlockPos(x, y, z))) return false;
                if (x == 4 && z >= 0 && z <= 1) return y >= 64;
                return y >= 63;
            }
        };
        List<BlockPos> entryPath = LocalPathfinder.findPath(
                portalGrid, new BlockPos(0, 63, 0), new BlockPos(4, 64, 0), 10, 0);
        assertNotNull(entryPath, "Pathfinder must climb 1-block sill directly into portal");
        assertEquals(new BlockPos(4, 64, 0), entryPath.get(entryPath.size() - 1));
        for (BlockPos wp : entryPath) {
            assertFalse(pillars.contains(wp));
        }
    }

    @Test
    void baritoneMineWoodTargetsAndCollectedLogAccounting() {
        assertEquals(Set.of(net.minecraft.world.level.block.Blocks.OAK_LOG), WoodType.OAK.logs());
        assertTrue(WoodType.ANY.logs().size() >= 9);

        assertEquals(64, WoodcutterBot.computeTotalCollectedLogs(0, 10, 74));
        assertEquals(64, WoodcutterBot.computeTotalCollectedLogs(32, 0, 32));
        assertEquals(10, WoodcutterBot.computeTotalCollectedLogs(10, 20, 15));
    }

    @Test
    void chestBufferToggleHandlesDoubleChestAndGathererDepositPriority() {
        BaseAreaStore.BaseState state = new BaseAreaStore.BaseState(() -> {});
        BlockPos halfA = new BlockPos(100, 64, 200);
        BlockPos halfB = new BlockPos(101, 64, 200);
        BlockPos otherDeposit = new BlockPos(102, 64, 200);

        assertFalse(state.isBufferChest(halfA, halfB));
        assertTrue(state.toggleBufferChest(halfA, halfB, "minecraft:overworld"));
        assertTrue(state.isBufferChest(halfA, halfB));
        assertTrue(state.isBufferChest(halfB, halfA));
        assertFalse(state.toggleBufferChest(halfB, halfA, "minecraft:overworld"));
        assertFalse(state.isBufferChest(halfA, halfB));
        assertTrue(state.bufferChests.isEmpty());

        List<BlockPos> prioritized = WoodcutterBot.prioritizeBufferThenDeposit(
                List.of(halfA),
                List.of(otherDeposit, halfA)
        );
        assertEquals(List.of(halfA, otherDeposit), prioritized);
    }

    @Test
    void vanillaRecipeCatalogLoadsRecipesAndTags() {
        VanillaRecipeCatalog cat = VanillaRecipeCatalog.get();
        assertTrue(cat.recipeCount() >= 1000, "Expected 1000+ vanilla recipes, got " + cat.recipeCount());
        assertTrue(cat.tagCount() >= 200, "Expected 200+ vanilla item tags, got " + cat.tagCount());

        assertFalse(cat.recipesFor("minecraft:repeater").isEmpty());
        assertFalse(cat.recipesFor("minecraft:stone").isEmpty());
        assertFalse(cat.recipesFor("minecraft:furnace").isEmpty());
        assertFalse(cat.recipesFor("minecraft:crafting_table").isEmpty());
        assertFalse(cat.recipesFor("minecraft:redstone_torch").isEmpty());
        assertFalse(cat.recipesFor("minecraft:stick").isEmpty());
        assertFalse(cat.recipesFor("minecraft:piston").isEmpty());
        assertFalse(cat.recipesFor("minecraft:observer").isEmpty());
        assertTrue(cat.tagMembers("minecraft:planks").contains("minecraft:oak_planks"));
    }

    @Test
    void resourcePlannerRepeaterNoSilkNoWorkstationsBuildsFullSupplyChain() {
        ResourcePlanner.CraftingPlan plan = ResourcePlanner.plan(
                "minecraft:repeater",
                4,
                Map.of(),
                Map.of(),
                new ResourcePlanner.Capabilities(false, false, false)
        );
        assertTrue(plan.isFeasible(), "Unobtainable: " + plan.unobtainable());

        boolean minesRedstone = false;
        int minedCobble = 0;
        int minedCoal = 0;
        int minedOakLogs = 0;
        boolean placesTable = false;
        boolean placesFurnace = false;
        boolean craftsTable = false;
        boolean craftsFurnace = false;
        boolean smeltsStone = false;
        boolean craftsSticks = false;
        boolean craftsTorches = false;
        boolean craftsRepeater = false;

        for (ResourcePlanner.PlanStep step : plan.steps()) {
            if (step instanceof ResourcePlanner.MineResource m) {
                if ("minecraft:redstone".equals(m.itemId())) {
                    assertEquals(12, m.count());
                    minesRedstone = true;
                } else if ("minecraft:cobblestone".equals(m.itemId())) {
                    minedCobble += m.count();
                } else if ("minecraft:coal".equals(m.itemId())) {
                    minedCoal += m.count();
                } else if (m.isWoodLog()) {
                    minedOakLogs += m.count();
                }
            } else if (step instanceof ResourcePlanner.PlaceWorkstation p) {
                if ("minecraft:crafting_table".equals(p.blockItemId())) placesTable = true;
                if ("minecraft:furnace".equals(p.blockItemId())) placesFurnace = true;
            } else if (step instanceof ResourcePlanner.SmeltItem sm) {
                if ("minecraft:stone".equals(sm.outputItemId())) {
                    assertEquals("minecraft:cobblestone", sm.inputItemId());
                    assertEquals(12, sm.count());
                    smeltsStone = true;
                }
            } else if (step instanceof ResourcePlanner.CraftItem c) {
                String out = c.recipe().outputItemId();
                if ("minecraft:crafting_table".equals(out)) craftsTable = true;
                if ("minecraft:furnace".equals(out)) craftsFurnace = true;
                if ("minecraft:stick".equals(out)) craftsSticks = true;
                if ("minecraft:redstone_torch".equals(out)) craftsTorches = true;
                if ("minecraft:repeater".equals(out)) craftsRepeater = true;
            }
        }

        assertTrue(minesRedstone, "Should mine 12 redstone");
        assertTrue(minedCobble >= 20, "Should mine >= 20 cobble (8 furnace + 12 stone), got " + minedCobble);
        assertTrue(minedCoal >= 2, "Should mine >= 2 coal for smelting 12 cobble, got " + minedCoal);
        assertTrue(minedOakLogs >= 2, "Should chop oak logs for table + sticks, got " + minedOakLogs);
        assertTrue(craftsTable && placesTable, "Should craft and place crafting table");
        assertTrue(craftsFurnace && placesFurnace, "Should craft and place furnace");
        assertTrue(smeltsStone, "Should smelt 12 cobblestone into stone");
        assertTrue(craftsSticks && craftsTorches && craftsRepeater, "Should craft sticks, redstone torches, and repeaters");
    }

    @Test
    void resourcePlannerRepeaterWithSilkTouchSkipsSmeltingAndWorkstations() {
        ResourcePlanner.CraftingPlan plan = ResourcePlanner.plan(
                "minecraft:repeater",
                4,
                Map.of(),
                Map.of(),
                new ResourcePlanner.Capabilities(true, true, false)
        );
        assertTrue(plan.isFeasible());

        boolean minesSilkStone = false;
        for (ResourcePlanner.PlanStep step : plan.steps()) {
            assertFalse(step instanceof ResourcePlanner.SmeltItem, "Silk touch plan should NOT smelt stone");
            if (step instanceof ResourcePlanner.PlaceWorkstation p) {
                assertNotEquals("minecraft:furnace", p.blockItemId());
                assertNotEquals("minecraft:crafting_table", p.blockItemId());
            }
            if (step instanceof ResourcePlanner.MineResource m) {
                assertNotEquals("minecraft:coal", m.itemId());
                if ("minecraft:stone".equals(m.itemId())) {
                    assertTrue(m.requiresSilkTouch());
                    assertEquals(12, m.count());
                    minesSilkStone = true;
                }
            }
        }
        assertTrue(minesSilkStone, "Should mine 12 stone directly with Silk Touch");
    }

    @Test
    void resourcePlannerUsesBaseStorageAndLitematicMapsAnyItem() {
        ResourcePlanner.CraftingPlan plan = ResourcePlanner.plan(
                "minecraft:repeater",
                4,
                Map.of("minecraft:stone", 12),
                Map.of("minecraft:redstone", 12, "minecraft:stick", 8),
                new ResourcePlanner.Capabilities(false, true, true)
        );
        assertTrue(plan.isFeasible());
        for (ResourcePlanner.PlanStep step : plan.steps()) {
            assertFalse(step instanceof ResourcePlanner.MineResource, "All resources covered by inv/base -> no mining needed");
            assertFalse(step instanceof ResourcePlanner.SmeltItem);
        }

        GatherRequest repReq = LitematicMaterialReader.toGatherRequest("minecraft:repeater", 8);
        assertNotNull(repReq);
        assertEquals(GatherRequest.ResourceKind.ITEM, repReq.kind());
        assertEquals("minecraft:repeater", repReq.variant());
        assertEquals(8, repReq.targetCount());

        GatherRequest pisReq = LitematicMaterialReader.toGatherRequest("minecraft:piston", 16);
        assertNotNull(pisReq);
        assertEquals(GatherRequest.ResourceKind.ITEM, pisReq.kind());
        assertEquals("minecraft:piston", pisReq.variant());
    }

    @Test
    void catalogCategoriesAndGatherRequestMappingWork() {
        VanillaRecipeCatalog cat = VanillaRecipeCatalog.get();
        List<String> redstone = cat.itemsInCategory(VanillaRecipeCatalog.CatalogCategory.REDSTONE, "");
        assertTrue(redstone.contains("minecraft:repeater"));
        assertTrue(redstone.contains("minecraft:piston"));

        List<String> wood = cat.itemsInCategory(VanillaRecipeCatalog.CatalogCategory.WOOD, "oak");
        assertTrue(wood.contains("minecraft:oak_log"));

        List<String> ores = cat.itemsInCategory(VanillaRecipeCatalog.CatalogCategory.ORES, "");
        assertTrue(ores.contains("minecraft:diamond"));
        assertTrue(ores.contains("minecraft:quartz"));

        List<String> queryFiltered = cat.itemsInCategory(VanillaRecipeCatalog.CatalogCategory.ALL, "repeater");
        assertEquals("minecraft:repeater", queryFiltered.get(0));

        GatherRequest logReq = GatherRequest.fromItemId("minecraft:oak_log", 64);
        assertEquals(GatherRequest.ResourceKind.WOOD, logReq.kind());
        assertEquals("OAK", logReq.variant());
        assertEquals(64, logReq.targetCount());

        GatherRequest qReq = GatherRequest.fromItemId("minecraft:quartz", 32);
        assertEquals(GatherRequest.ResourceKind.NETHER_QUARTZ, qReq.kind());
        assertEquals(32, qReq.targetCount());

        GatherRequest repReq = GatherRequest.fromItemId("minecraft:repeater", 12);
        assertEquals(GatherRequest.ResourceKind.ITEM, repReq.kind());
        assertEquals("minecraft:repeater", repReq.variant());
        assertEquals(12, repReq.targetCount());

        com.chunkvault.bot.GathererBot bot = com.chunkvault.bot.GathererBot.get();
        bot.replaceQueue(List.of(logReq, repReq));
        assertEquals(2, bot.queue().size());
        bot.removeAt(0);
        assertEquals(1, bot.queue().size());
        assertEquals("minecraft:repeater", bot.queue().get(0).variant());
        bot.clearQueue();
    }

    @Test
    void netheriteSmithingCatalogAndTemplateDuplicationWork() {
        VanillaRecipeCatalog cat = VanillaRecipeCatalog.get();
        assertTrue(cat.recipesFor("minecraft:netherite_pickaxe").stream()
                .anyMatch(r -> r.type() == VanillaRecipeCatalog.RecipeType.SMITHING));
        List<String> miscNeth = cat.itemsInCategory(VanillaRecipeCatalog.CatalogCategory.MISC, "netherite");
        assertTrue(miscNeth.contains("minecraft:netherite_pickaxe"));
        assertTrue(miscNeth.contains("minecraft:netherite_chestplate"));

        // 1 Netherite Pickaxe with 1 seed template on base -> feasible, mines debris/gold/diamond/iron, smiths!
        ResourcePlanner.CraftingPlan single = ResourcePlanner.plan(
                "minecraft:netherite_pickaxe",
                1,
                Map.of(),
                Map.of("minecraft:netherite_upgrade_smithing_template", 1),
                new ResourcePlanner.Capabilities(false, false, false, false)
        );
        assertTrue(single.isFeasible(), "Unobtainable: " + single.unobtainable());
        boolean fetchedTemplate = false, minedDebris = false, placesSmithing = false, smithed = false;
        for (ResourcePlanner.PlanStep s : single.steps()) {
            if (s instanceof ResourcePlanner.FetchFromBase f
                    && "minecraft:netherite_upgrade_smithing_template".equals(f.itemId())) {
                assertEquals(1, f.count());
                fetchedTemplate = true;
            } else if (s instanceof ResourcePlanner.MineResource m && "minecraft:ancient_debris".equals(m.itemId())) {
                assertEquals(4, m.count());
                minedDebris = true;
            } else if (s instanceof ResourcePlanner.PlaceWorkstation p && "minecraft:smithing_table".equals(p.blockItemId())) {
                placesSmithing = true;
            } else if (s instanceof ResourcePlanner.SmithItem sm && "minecraft:netherite_pickaxe".equals(sm.outputItemId())) {
                assertEquals("minecraft:diamond_pickaxe", sm.baseItemId());
                assertEquals("minecraft:netherite_ingot", sm.additionItemId());
                smithed = true;
            }
        }
        assertTrue(fetchedTemplate && minedDebris && placesSmithing && smithed);

        // 2 Netherite Pickaxes with ONLY 1 template on base -> duplicates template BEFORE SmithItem!
        ResourcePlanner.CraftingPlan two = ResourcePlanner.plan(
                "minecraft:netherite_pickaxe",
                2,
                Map.of(),
                Map.of("minecraft:netherite_upgrade_smithing_template", 1),
                new ResourcePlanner.Capabilities(false, false, false, false)
        );
        assertTrue(two.isFeasible(), "Unobtainable: " + two.unobtainable());
        int dupIdx = -1;
        int smithIdx = -1;
        for (int i = 0; i < two.steps().size(); i++) {
            ResourcePlanner.PlanStep s = two.steps().get(i);
            if (s instanceof ResourcePlanner.CraftItem c
                    && "minecraft:netherite_upgrade_smithing_template".equals(c.recipe().outputItemId())) {
                dupIdx = i;
            }
            if (s instanceof ResourcePlanner.SmithItem) {
                smithIdx = i;
            }
        }
        assertTrue(dupIdx >= 0 && smithIdx > dupIdx, "Template must be duplicated before smithing");

        // 0 templates anywhere -> reports missing template clearly
        ResourcePlanner.CraftingPlan missing = ResourcePlanner.plan(
                "minecraft:netherite_pickaxe",
                1,
                Map.of(),
                Map.of(),
                new ResourcePlanner.Capabilities(false, true, true, true)
        );
        assertFalse(missing.isFeasible());
        assertTrue(missing.unobtainable().contains("minecraft:netherite_upgrade_smithing_template"));
    }

    @Test
    void portalTransitTimersHandleLongApproachAndDimensionSwitch() {
        // Walking up to the portal for 260 ticks + standing inside for 120 ticks must NOT fail prematurely.
        assertFalse(TravelService.shouldFailStandInPortal(true, 120, 260, 0));
        assertTrue(TravelService.shouldFailStandInPortal(true, TravelService.MAX_INSIDE_PORTAL_TICKS + 1, 0, 0));

        // Brief chunk unload / portal block disappearance while approaching gets grace, prolonged absence fails.
        assertFalse(TravelService.shouldFailStandInPortal(false, 40, 100, 40));
        assertTrue(TravelService.shouldFailStandInPortal(false, 40, 100, TravelService.MAX_MISSING_PORTAL_TICKS + 1));

        // Exceeding overall approach budget fails cleanly.
        assertTrue(TravelService.shouldFailStandInPortal(false, 0, TravelService.MAX_APPROACH_PORTAL_TICKS + 1, 0));

        // Null player/level during active server connection is treated as dimension switch within grace window.
        assertTrue(TravelService.isTransientDimensionSwitch(true, true, 15));
        assertFalse(TravelService.isTransientDimensionSwitch(false, true, 0));
        assertFalse(TravelService.isTransientDimensionSwitch(true, true, TravelService.MAX_NULL_LEVEL_GRACE_TICKS));
    }

    @Test
    void pickaxeCrafterPlansAllTiersFromInventoryResources() {
        // Logs + cobblestone with no table nearby -> crafts planks, sticks, crafting table, stone pickaxe
        var stonePlan = BotPickaxeCrafter.planFromInventory(
                Map.of("minecraft:oak_log", 3, "minecraft:cobblestone", 5), false);
        assertTrue(stonePlan.isPresent());
        assertEquals("minecraft:stone_pickaxe", stonePlan.get().pickaxeId());
        assertTrue(stonePlan.get().craftTable());
        assertTrue(stonePlan.get().placeTable());
        assertTrue(stonePlan.get().logBatches() > 0);
        assertEquals(1, stonePlan.get().stickBatches());

        // Iron ingots + planks with table already nearby -> no crafting table needed
        var ironPlan = BotPickaxeCrafter.planFromInventory(
                Map.of("minecraft:spruce_planks", 4, "minecraft:iron_ingot", 3), true);
        assertTrue(ironPlan.isPresent());
        assertEquals("minecraft:iron_pickaxe", ironPlan.get().pickaxeId());
        assertFalse(ironPlan.get().craftTable());
        assertFalse(ironPlan.get().placeTable());

        // Diamonds + existing sticks + table in inv -> needs placeTable=true, craftTable=false
        var diamondPlan = BotPickaxeCrafter.planFromInventory(
                Map.of("minecraft:diamond", 3, "minecraft:stick", 2, "minecraft:crafting_table", 1), false);
        assertTrue(diamondPlan.isPresent());
        assertEquals("minecraft:diamond_pickaxe", diamondPlan.get().pickaxeId());
        assertFalse(diamondPlan.get().craftTable());
        assertTrue(diamondPlan.get().placeTable());

        // Wooden fallback from logs alone
        var woodPlan = BotPickaxeCrafter.planFromInventory(Map.of("minecraft:birch_log", 4), false);
        assertTrue(woodPlan.isPresent());
        assertEquals("minecraft:wooden_pickaxe", woodPlan.get().pickaxeId());

        // Insufficient materials -> empty
        assertTrue(BotPickaxeCrafter.planFromInventory(Map.of("minecraft:cobblestone", 64), false).isEmpty());
    }

    @Test
    void miningJunkFilterDropsJunkAndProtectsTargetsAndTools() {
        assertTrue(BotInventoryHelper.isMiningJunk(new ItemStack(Items.COBBLESTONE, 64), Set.of()));
        assertTrue(BotInventoryHelper.isMiningJunk(new ItemStack(Items.NETHERRACK, 32), Set.of()));
        assertTrue(BotInventoryHelper.isMiningJunk(new ItemStack(Items.TUFF, 16), Set.of()));

        // Protected gather target items must never be dropped
        assertFalse(BotInventoryHelper.isMiningJunk(new ItemStack(Items.COBBLESTONE, 64), Set.of(Items.COBBLESTONE)));
        assertFalse(BotInventoryHelper.isMiningJunk(new ItemStack(Items.NETHERRACK, 64), Set.of(Items.NETHERRACK)));

        // Essential tools/food/rockets must never be dropped
        assertFalse(BotInventoryHelper.isMiningJunk(new ItemStack(Items.DIAMOND_PICKAXE, 1), Set.of()));
        assertFalse(BotInventoryHelper.isMiningJunk(new ItemStack(Items.TORCH, 32), Set.of()));
        assertFalse(BotInventoryHelper.isMiningJunk(new ItemStack(Items.COOKED_BEEF, 16), Set.of()));
        assertFalse(BotInventoryHelper.isMiningJunk(new ItemStack(Items.FIREWORK_ROCKET, 32), Set.of()));
    }

    @Test
    void fastDiveLandingPreventsZoomClimbAndReentersDiveWhenHigh() {
        // When flaring at high horizontal speed results in positive climb velY > 0.08,
        // pitch must stop pitching sharply up (-40) and bleed speed via brakingTurn instead.
        var zoomGuard = ElytraAutopilot.computeFastLandingControl(
                ElytraAutopilot.FastLandingPhase.FLARE, 14.0, 14.0, 0.25, 22.0);
        assertEquals(ElytraAutopilot.FastLandingPhase.FLARE, zoomGuard.nextPhase());
        assertTrue(zoomGuard.targetPitch() >= -4.0f, "Must not keep steep negative pitch while climbing");
        assertTrue(zoomGuard.brakingTurn());

        // If heightAbove climbs back far above flareAlt without descending, exit FLARE into DIVE.
        var reDive = ElytraAutopilot.computeFastLandingControl(
                ElytraAutopilot.FastLandingPhase.FLARE, 12.0, 42.0, 0.05, 18.0);
        assertEquals(ElytraAutopilot.FastLandingPhase.DIVE, reDive.nextPhase());
    }

    @Test
    void netherSeedTerrainAndPathfinderNavigateAroundWall() {
        long seed = 424242L;
        NetherSeedTerrain.invalidate();
        // Bedrock bounds and lava sea must never be treated as passable air
        assertEquals(NetherSeedTerrain.CELL_SOLID, NetherSeedTerrain.classifyCell(seed, 100, 2, 100));
        assertEquals(NetherSeedTerrain.CELL_SOLID, NetherSeedTerrain.classifyCell(seed, 100, 125, 100));
        byte low = NetherSeedTerrain.classifyCell(seed, 100, 20, 100);
        assertTrue(low == NetherSeedTerrain.CELL_LAVA || low == NetherSeedTerrain.CELL_SOLID);
        // Mid-cavern query must succeed cleanly using RandomState(NETHER)
        byte mid = NetherSeedTerrain.classifyCell(seed, 64, 70, -64);
        assertTrue(mid == NetherSeedTerrain.CELL_OPEN || mid == NetherSeedTerrain.CELL_SOLID);

        // Synthetic 3D cave wall at X=20..24 open ONLY through upper gap Y=78..94 & |Z|<=10
        NetherElytraPathfinder.VoxelSource wallWorld = new NetherElytraPathfinder.VoxelSource() {
            @Override
            public boolean isLoaded(int wx, int wy, int wz) {
                return true;
            }

            @Override
            public boolean isBlocked(int wx, int wy, int wz) {
                if (wy < 32 || wy > 122) return true;
                if (wx >= 18 && wx <= 26) {
                    boolean inGap = wy >= 76 && wy <= 96 && wz >= -12 && wz <= 12;
                    return !inGap;
                }
                return false;
            }

            @Override
            public boolean isLavaBelow(int wx, int wy, int wz) {
                return wy <= 36;
            }

            @Override
            public int biomePenalty(int wx, int wy, int wz) {
                return 0;
            }
        };

        List<Vec3> path = NetherElytraPathfinder.findPath(
                wallWorld, new Vec3(2.0, 56.0, 2.0), new Vec3(46.0, 56.0, 2.0), 8000);
        assertTrue(path.size() >= 2, "Expected 3D A* path around cave barrier");
        assertTrue(path.get(path.size() - 1).x >= 38.0, "Path should cross barrier X=26 toward goal");
        boolean wentThroughUpperGap = false;
        for (int i = 0; i < path.size() - 1; i++) {
            assertTrue(NetherElytraPathfinder.hasClearTube(wallWorld, path.get(i), path.get(i + 1), 1.0),
                    "Smoothed segment " + i + " clipped solid wall");
            if (path.get(i).y >= 72.0) {
                wentThroughUpperGap = true;
            }
        }
        assertTrue(wentThroughUpperGap || path.stream().anyMatch(p -> p.y >= 72.0),
                "Path must climb through elevated tunnel Y=76..96");
    }

    @Test
    void chunkBlockDiffTrackerDecodesChunkNbtAndClassifiesDiffs() throws Exception {
        // Build a minimal chunk NBT matching ChunkNbtWriter format
        CompoundTag root = new CompoundTag();
        ListTag sections = new ListTag();
        CompoundTag sec4 = new CompoundTag();
        sec4.putByte("Y", (byte) 4);

        CompoundTag bs = new CompoundTag();
        ListTag palette = new ListTag();
        CompoundTag p0 = new CompoundTag();
        p0.putString("Name", "minecraft:air");
        CompoundTag p1 = new CompoundTag();
        p1.putString("Name", "minecraft:stone");
        CompoundTag p2 = new CompoundTag();
        p2.putString("Name", "minecraft:deepslate_diamond_ore");
        palette.add(p0);
        palette.add(p1);
        palette.add(p2);
        bs.put("palette", palette);

        // Index = ly * 256 + lz * 16 + lx, 4 bits per entry => 16 entries per long
        long[] data = new long[256];
        int stoneIdx = 1 * 256 + 2 * 16 + 3;   // lx=3, ly=1 (Y=65), lz=2 -> 1 (stone)
        int oreIdx = 4 * 256 + 5 * 16 + 6;     // lx=6, ly=4 (Y=68), lz=5 -> 2 (diamond ore)
        data[stoneIdx / 16] |= (1L << ((stoneIdx % 16) * 4));
        data[oreIdx / 16] |= (2L << ((oreIdx % 16) * 4));
        bs.put("data", new LongArrayTag(data));
        sec4.put("block_states", bs);
        sections.add(sec4);
        root.put("sections", sections);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        NbtIo.write(root, new DataOutputStream(baos));

        ChunkBlockDiffTracker.ChunkSnapshot snap = ChunkBlockDiffTracker.decodeChunkBlocks(baos.toByteArray());
        assertEquals("minecraft:air", snap.blockAt(0, 64, 0));
        assertEquals("minecraft:stone", snap.blockAt(3, 65, 2));
        assertEquals("minecraft:deepslate_diamond_ore", snap.blockAt(6, 68, 5));

        assertEquals(ChunkBlockDiffTracker.DiffKind.REMOVED,
                ChunkBlockDiffTracker.classifyChange("minecraft:stone", "minecraft:air"));
        assertEquals(ChunkBlockDiffTracker.DiffKind.REMOVED,
                ChunkBlockDiffTracker.classifyChange("minecraft:stone", "minecraft:cave_air"));
        assertEquals(ChunkBlockDiffTracker.DiffKind.ADDED,
                ChunkBlockDiffTracker.classifyChange("minecraft:air", "minecraft:cobblestone"));
        assertEquals(ChunkBlockDiffTracker.DiffKind.CHANGED,
                ChunkBlockDiffTracker.classifyChange("minecraft:stone", "minecraft:oak_planks"));
        assertNull(ChunkBlockDiffTracker.classifyChange("minecraft:air", "minecraft:cave_air"));
        assertNull(ChunkBlockDiffTracker.classifyChange("minecraft:air", "minecraft:snow"));
    }

    @Test
    void landingAirAllowsNonCollidingFoliageAndRejectsHazardsOrSolids() {
        assertTrue(SafetyMonitor.isPassableLandingAir(Blocks.AIR.defaultBlockState(), true));
        assertTrue(SafetyMonitor.isPassableLandingAir(Blocks.SHORT_GRASS.defaultBlockState(), true));
        assertTrue(SafetyMonitor.isPassableLandingAir(Blocks.DANDELION.defaultBlockState(), true));

        assertFalse(SafetyMonitor.isPassableLandingAir(Blocks.STONE.defaultBlockState(), false));
        assertFalse(SafetyMonitor.isPassableLandingAir(Blocks.OAK_LOG.defaultBlockState(), false));
        assertFalse(SafetyMonitor.isPassableLandingAir(Blocks.WATER.defaultBlockState(), true));
        assertFalse(SafetyMonitor.isPassableLandingAir(Blocks.LAVA.defaultBlockState(), true));
        assertFalse(SafetyMonitor.isPassableLandingAir(Blocks.CACTUS.defaultBlockState(), false));
        assertFalse(SafetyMonitor.isPassableLandingAir(Blocks.SWEET_BERRY_BUSH.defaultBlockState(), true));
        assertFalse(SafetyMonitor.isPassableLandingAir(Blocks.POWDER_SNOW.defaultBlockState(), true));
    }

    @Test
    void netherControllerPhysicsAndSurpriseWallAvoidance() {
        // Verify vanilla elytra rocket impulse accelerates forward
        Vec3 v0 = new Vec3(0.0, 0.0, 0.5);
        Vec3 vRocket = NetherElytraController.stepElytraPhysics(v0, 0.0f, 0.0f, true);
        assertTrue(vRocket.z > 0.9, "Rocket impulse should boost forward speed cleanly");

        // Surprise solid wall at X >= 18 while flying +X at 24 bps (1.2 b/tick)
        NetherElytraController.BlockHazardProbe wallProbe = (bx, by, bz) -> by <= 32 || by >= 123 || bx >= 18;
        Vec3 pos = new Vec3(0.0, 72.0, 0.0);
        Vec3 vel = new Vec3(1.2, -0.02, 0.0);
        float yaw = -90.0f; // +X
        float pitch = 0.0f;
        NetherElytraController.EvadeMemory mem = new NetherElytraController.EvadeMemory();
        List<Vec3> straightLinePath = List.of(new Vec3(0.0, 72.0, 0.0), new Vec3(100.0, 72.0, 0.0));
        BlockPos goal = new BlockPos(100, 72, 0);

        for (int t = 0; t < 60; t++) {
            var out = NetherElytraController.computeControl(
                    wallProbe, straightLinePath, goal, pos, vel, yaw, pitch, false, 22.0, mem);
            if (out.avoiding()) {
                assertFalse(out.fireRocket() && out.nextYaw() == -90.0f, "Must never fire rocket straight into close wall");
            }
            yaw = out.nextYaw();
            pitch = out.nextPitch();
            vel = NetherElytraController.stepElytraPhysics(vel, yaw, pitch, out.fireRocket());
            pos = pos.add(vel);
            assertFalse(NetherElytraController.isBodyBlocked(wallProbe, pos.x, pos.y, pos.z, 0.3),
                    "Crashed into surprise wall at tick " + t + " pos=" + pos);
        }
        assertTrue(pos.x < 17.7, "Must stay safely short of the solid wall");
    }

    @Test
    void netherAutopilotFliesRealSeedWithoutCrashing() {
        long seed = 866579671613218588L;
        NetherSeedTerrain.invalidate();

        NetherElytraController.BlockHazardProbe seedProbe =
                (bx, by, bz) -> NetherSeedTerrain.isSolidExact(seed, bx, by, bz);

        NetherElytraPathfinder.VoxelSource seedSource = new NetherElytraPathfinder.VoxelSource() {
            @Override
            public boolean isLoaded(int wx, int wy, int wz) {
                return true;
            }

            @Override
            public boolean isBlocked(int wx, int wy, int wz) {
                return wy < 32 || wy > 122 || !NetherSeedTerrain.isPassable(seed, wx, wy, wz);
            }

            @Override
            public boolean isLavaBelow(int wx, int wy, int wz) {
                return NetherSeedTerrain.isLavaHazard(seed, wx, wy, wz);
            }

            @Override
            public int biomePenalty(int wx, int wy, int wz) {
                return NetherSeedTerrain.isBasaltDelta(seed, wx, wy, wz) ? 65 : 0;
            }
        };

        // Find open cavern start near user's logged coordinates (1996, 80, 1443)
        Vec3 startPos = null;
        outer:
        for (int r = 0; r <= 64; r += 4) {
            for (int ox = -r; ox <= r; ox += 4) {
                for (int oz = -r; oz <= r; oz += 4) {
                    for (int y = 92; y >= 50; y -= 4) {
                        int x = 1996 + ox;
                        int z = 1443 + oz;
                        if (!NetherElytraController.isBodyBlocked(seedProbe, x + 0.5, y, z + 0.5, 1.5)) {
                            startPos = new Vec3(x + 0.5, y, z + 0.5);
                            break outer;
                        }
                    }
                }
            }
        }
        assertNotNull(startPos, "Expected open Nether cavern near (1996, 80, 1443) on seed");

        BlockPos goal = new BlockPos(1313, 72, 5535);
        Vec3 goalVec = new Vec3(goal.getX() + 0.5, goal.getY() + 0.5, goal.getZ() + 0.5);
        double initialGoalDist = startPos.distanceTo(goalVec);

        List<Vec3> path = NetherElytraPathfinder.findPath(seedSource, startPos, goalVec, false, 24_000);
        assertTrue(path.size() >= 2, "Pathfinder must produce valid route on real Nether seed");

        Vec3 pos = startPos;
        Vec3 launchTarget = path.get(1);
        double dx0 = launchTarget.x - pos.x;
        double dz0 = launchTarget.z - pos.z;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx0, dz0));
        float pitch = -4.0f;
        Vec3 vel = NetherElytraController.dirFromYawPitch(yaw, pitch).scale(0.65);

        NetherElytraController.EvadeMemory mem = new NetherElytraController.EvadeMemory();
        int rocketActiveTicks = 0;
        int rocketCooldown = 0;

        for (int t = 0; t < 500; t++) {
            if ((t % 15 == 0) || !NetherElytraPathfinder.isActivePathValid(seedSource, path, pos)) {
                List<Vec3> replanned = NetherElytraPathfinder.findPath(seedSource, pos, goalVec, false, 24_000);
                if (!replanned.isEmpty()) {
                    path = replanned;
                }
            }

            var out = NetherElytraController.computeControl(
                    seedProbe, path, goal, pos, vel, yaw, pitch,
                    rocketActiveTicks > 0, 24.0, mem);

            yaw = out.nextYaw();
            pitch = out.nextPitch();
            if (out.fireRocket() && rocketCooldown == 0 && rocketActiveTicks == 0) {
                rocketActiveTicks = 22;
                rocketCooldown = 20;
            }

            vel = NetherElytraController.stepElytraPhysics(vel, yaw, pitch, rocketActiveTicks > 0);
            if (rocketActiveTicks > 0) rocketActiveTicks--;
            if (rocketCooldown > 0) rocketCooldown--;

            pos = pos.add(vel);
            assertFalse(NetherElytraController.isBodyBlocked(seedProbe, pos.x, pos.y, pos.z, 0.3),
                    "Simulated collision at tick " + t + " pos=" + pos + " vel=" + vel);
            assertTrue(pos.y > 33.0 && pos.y < 121.0, "Out of safe Nether Y bounds at tick " + t + " y=" + pos.y);
        }

        double progressTowardGoal = initialGoalDist - pos.distanceTo(goalVec);
        assertTrue(progressTowardGoal > 120.0,
                "Expected significant flight progress toward goal over 500 ticks, got " + progressTowardGoal);
    }

    @Test
    void netherAutoAdjustsAltitudeWhenTargetHeightOrCeilingBlocked() {
        // Case A: fixedGoalY = true aimed at blocked ceiling altitude Y=112 when Y>=92 is solid
        NetherElytraPathfinder.VoxelSource ceilingWorld = new NetherElytraPathfinder.VoxelSource() {
            @Override
            public boolean isLoaded(int wx, int wy, int wz) {
                return true;
            }

            @Override
            public boolean isBlocked(int wx, int wy, int wz) {
                return wy < 36 || wy >= 92;
            }

            @Override
            public boolean isLavaBelow(int wx, int wy, int wz) {
                return wy <= 38;
            }

            @Override
            public int biomePenalty(int wx, int wy, int wz) {
                return 0;
            }
        };

        List<Vec3> ceilingPath = NetherElytraPathfinder.findPath(
                ceilingWorld, new Vec3(2.0, 68.0, 2.0), new Vec3(80.0, 112.0, 2.0), true, 8000);
        assertTrue(ceilingPath.size() >= 2, "Should find path when custom target Y is inside solid ceiling");
        assertTrue(ceilingPath.get(ceilingPath.size() - 1).x >= 72.0, "Ceiling fallback path must reach target X");
        for (int i = 0; i < ceilingPath.size(); i++) {
            assertTrue(ceilingPath.get(i).y < 92.0, "Waypoint must stay below solid ceiling Y=92");
            if (i < ceilingPath.size() - 1) {
                assertTrue(NetherElytraPathfinder.hasClearTube(
                        ceilingWorld, ceilingPath.get(i), ceilingPath.get(i + 1), 1.0));
            }
        }

        // Case B: Unbroken solid slab Y=84..92 separating lower cavern (Y=36..83) from upper cavern (Y=93..118)
        NetherElytraPathfinder.VoxelSource slabWorld = new NetherElytraPathfinder.VoxelSource() {
            @Override
            public boolean isLoaded(int wx, int wy, int wz) {
                return true;
            }

            @Override
            public boolean isBlocked(int wx, int wy, int wz) {
                return wy < 36 || wy > 118 || (wy >= 84 && wy <= 92);
            }

            @Override
            public boolean isLavaBelow(int wx, int wy, int wz) {
                return wy <= 38;
            }

            @Override
            public int biomePenalty(int wx, int wy, int wz) {
                return 0;
            }
        };

        List<Vec3> slabPath = NetherElytraPathfinder.findPath(
                slabWorld, new Vec3(2.0, 60.0, 2.0), new Vec3(80.0, 108.0, 2.0), true, 8000);
        assertTrue(slabPath.size() >= 2, "Should fall back to open lower cavern when slab blocks target Y");
        assertTrue(slabPath.get(slabPath.size() - 1).x >= 72.0, "Slab fallback path must reach target X");
        for (int i = 0; i < slabPath.size(); i++) {
            assertTrue(slabPath.get(i).y < 84.0, "Must stay safely below unbroken slab Y=84");
            if (i < slabPath.size() - 1) {
                assertTrue(NetherElytraPathfinder.hasClearTube(
                        slabWorld, slabPath.get(i), slabPath.get(i + 1), 1.0));
            }
        }

        // Case C1: Pure MPC controller ducking under an achievable overhang (bx >= 22 && by >= 86)
        NetherElytraController.BlockHazardProbe overhangProbe =
                (bx, by, bz) -> by <= 32 || by >= 123 || (bx >= 22 && by >= 86);
        Vec3 pos = new Vec3(0.0, 90.0, 0.0);
        Vec3 vel = new Vec3(0.9, 0.0, 0.0);
        float yaw = -90.0f;
        float pitch = 0.0f;
        NetherElytraController.EvadeMemory mem = new NetherElytraController.EvadeMemory();
        List<Vec3> linePath = List.of(new Vec3(0.0, 90.0, 0.0), new Vec3(100.0, 90.0, 0.0));
        BlockPos goal = new BlockPos(100, 90, 0);

        for (int t = 0; t < 40; t++) {
            var out = NetherElytraController.computeControl(
                    overhangProbe, linePath, goal, pos, vel, yaw, pitch, false, 20.0, mem);
            yaw = out.nextYaw();
            pitch = out.nextPitch();
            vel = NetherElytraController.stepElytraPhysics(vel, yaw, pitch, out.fireRocket());
            pos = pos.add(vel);
            assertFalse(NetherElytraController.isBodyBlocked(overhangProbe, pos.x, pos.y, pos.z, 0.3),
                    "Crashed into ceiling overhang in C1 at tick " + t + " pos=" + pos);
        }
        assertTrue(pos.y < 85.0, "Controller should duck below Y=86 overhang in C1, final y=" + pos.y);
        assertTrue(pos.x > 25.0, "Controller should keep making forward progress under overhang in C1, final x=" + pos.x);

        // Case C2: Closed-loop pathfinder + controller descending under a 10-block overhang even with fixedGoalY=true at Y=96
        NetherElytraPathfinder.VoxelSource overhangSource = new NetherElytraPathfinder.VoxelSource() {
            @Override
            public boolean isLoaded(int wx, int wy, int wz) {
                return true;
            }

            @Override
            public boolean isBlocked(int wx, int wy, int wz) {
                return wy <= 32 || wy >= 123 || (wx >= 20 && wy >= 86);
            }

            @Override
            public boolean isLavaBelow(int wx, int wy, int wz) {
                return wy <= 36;
            }

            @Override
            public int biomePenalty(int wx, int wy, int wz) {
                return 0;
            }
        };
        NetherElytraController.BlockHazardProbe deepProbe =
                (bx, by, bz) -> by <= 32 || by >= 123 || (bx >= 20 && by >= 86);
        Vec3 pos2 = new Vec3(0.0, 96.0, 0.0);
        Vec3 vel2 = new Vec3(1.0, 0.0, 0.0);
        float yaw2 = -90.0f;
        float pitch2 = 0.0f;
        NetherElytraController.EvadeMemory mem2 = new NetherElytraController.EvadeMemory();
        List<Vec3> path2 = List.of(new Vec3(0.0, 96.0, 0.0), new Vec3(120.0, 96.0, 0.0));
        BlockPos goal2 = new BlockPos(120, 96, 0);
        Vec3 goalVec2 = new Vec3(120.5, 96.5, 0.5);
        int rocketActiveTicks = 0;
        int rocketCooldown = 0;
        int replanCooldown = 0;

        for (int t = 0; t < 90; t++) {
            var out = NetherElytraController.computeControl(
                    deepProbe, path2, goal2, pos2, vel2, yaw2, pitch2, rocketActiveTicks > 0, 20.0, mem2);
            if (replanCooldown == 0 && (out.requestReplan() || !NetherElytraPathfinder.isActivePathValid(overhangSource, path2, pos2))) {
                List<Vec3> replanned = NetherElytraPathfinder.findPath(overhangSource, pos2, goalVec2, true, 12_000);
                if (!replanned.isEmpty()) {
                    path2 = replanned;
                }
                replanCooldown = 6;
            }
            yaw2 = out.nextYaw();
            pitch2 = out.nextPitch();
            if (out.fireRocket() && rocketCooldown == 0 && rocketActiveTicks == 0) {
                rocketActiveTicks = 20;
                rocketCooldown = 18;
            }
            vel2 = NetherElytraController.stepElytraPhysics(vel2, yaw2, pitch2, rocketActiveTicks > 0);
            if (rocketActiveTicks > 0) rocketActiveTicks--;
            if (rocketCooldown > 0) rocketCooldown--;
            if (replanCooldown > 0) replanCooldown--;
            pos2 = pos2.add(vel2);
            assertFalse(NetherElytraController.isBodyBlocked(deepProbe, pos2.x, pos2.y, pos2.z, 0.3),
                    "Crashed into overhang in C2 at tick " + t + " pos=" + pos2);
        }
        assertTrue(pos2.y < 85.0, "Closed-loop pathfinder+MPC should descend below Y=86 overhang in C2, final y=" + pos2.y);
        assertTrue(pos2.x > 40.0, "Closed-loop flight should advance under overhang in C2, final x=" + pos2.x);
    }

    @Test
    void netherControllerMaintainsFloorClearanceOverRisingTerrain() {
        NetherElytraController.BlockHazardProbe floorProbe =
                (bx, by, bz) -> by <= 64 || by >= 123 || (bx >= 14 && by <= 66);
        Vec3 pos = new Vec3(0.0, 67.0, 0.0);
        Vec3 vel = new Vec3(0.95, -0.05, 0.0);
        float yaw = -90.0f;
        float pitch = 2.0f;
        NetherElytraController.EvadeMemory mem = new NetherElytraController.EvadeMemory();
        List<Vec3> lowPath = List.of(new Vec3(0.0, 67.0, 0.0), new Vec3(100.0, 67.0, 0.0));
        BlockPos goal = new BlockPos(100, 67, 0);

        for (int t = 0; t < 50; t++) {
            var out = NetherElytraController.computeControl(
                    floorProbe, lowPath, goal, pos, vel, yaw, pitch, false, 20.0, mem);
            yaw = out.nextYaw();
            pitch = out.nextPitch();
            vel = NetherElytraController.stepElytraPhysics(vel, yaw, pitch, out.fireRocket());
            pos = pos.add(vel);
            double minSafeFloor = pos.x >= 14.0 ? 67.1 : 65.1;
            assertTrue(pos.y > minSafeFloor,
                    "Scraped floor at tick " + t + " pos=" + pos);
            assertFalse(NetherElytraController.isBodyBlocked(floorProbe, pos.x, pos.y, pos.z, 0.3),
                    "Body blocked by rising floor at tick " + t + " pos=" + pos);
        }
        assertTrue(pos.x > 25.0, "Expected forward progress over rising terrain, final x=" + pos.x);
        assertTrue(pos.y >= 67.8, "Expected climb clearance over rising floor, final y=" + pos.y);
    }

    @Test
    void netherCaveTunnelAndDeadEndEscapeAreSmoothAndUnstuck() {
        // Part 1: Tight 7x7 winding 3D cave tunnel: +X (0..36, Y=71..77) -> +Z descending (0..36, Y=74->66) -> +X (36..76, Y=63..69)
        NetherElytraController.BlockHazardProbe caveProbe = (bx, by, bz) -> {
            if (by <= 32 || by >= 123) return true;
            if (bx >= -4 && bx <= 39 && bz >= -3 && bz <= 3 && by >= 71 && by <= 77) return false;
            if (bx >= 33 && bx <= 39 && bz >= -3 && bz <= 39) {
                double yc = 74.0 - ((bz + 3.0) / 42.0) * 8.0;
                if (by >= Math.floor(yc - 3.2) && by <= Math.ceil(yc + 3.2)) return false;
            }
            if (bx >= 33 && bx <= 78 && bz >= 33 && bz <= 39 && by >= 63 && by <= 69) return false;
            return true;
        };
        NetherElytraPathfinder.VoxelSource caveSource = new NetherElytraPathfinder.VoxelSource() {
            @Override
            public boolean isLoaded(int wx, int wy, int wz) {
                return true;
            }

            @Override
            public boolean isSolidBlock(int wx, int wy, int wz) {
                return caveProbe.isHazardous(wx, wy, wz);
            }

            @Override
            public boolean isBlocked(int wx, int wy, int wz) {
                return !isCellPassable(wx, wy, wz);
            }

            @Override
            public boolean isCellPassable(int wx, int wy, int wz) {
                if (wy < 34 || wy > 121 || isSolidBlock(wx, wy - 1, wz)) return false;
                for (int oy = 0; oy <= 1; oy++) {
                    for (int ox = -1; ox <= 1; ox++) {
                        for (int oz = -1; oz <= 1; oz++) {
                            if (isSolidBlock(wx + ox, wy + oy, wz + oz)) return false;
                        }
                    }
                }
                return true;
            }

            @Override
            public int wallClearance(int wx, int wy, int wz) {
                for (int r = 1; r <= 4; r++) {
                    if (isSolidBlock(wx + r, wy, wz) || isSolidBlock(wx - r, wy, wz)
                            || isSolidBlock(wx, wy, wz + r) || isSolidBlock(wx, wy, wz - r)
                            || isSolidBlock(wx, wy + r, wz) || isSolidBlock(wx, wy - r, wz)) {
                        return r - 1;
                    }
                }
                return 4;
            }

            @Override
            public boolean isLavaBelow(int wx, int wy, int wz) {
                return wy <= 36;
            }

            @Override
            public int biomePenalty(int wx, int wy, int wz) {
                return 0;
            }
        };

        Vec3 pos = new Vec3(2.0, 74.0, 0.5);
        BlockPos goal = new BlockPos(74, 66, 36);
        Vec3 goalVec = new Vec3(74.5, 66.5, 36.5);
        List<Vec3> path = NetherElytraPathfinder.findPath(caveSource, pos, goalVec, false, 16_000);
        assertTrue(path.size() >= 2, "Pathfinder must thread 5x5 winding cave tunnel");

        float yaw = -90.0f;
        float pitch = 0.0f;
        Vec3 vel = new Vec3(0.65, 0.0, 0.0);
        NetherElytraController.EvadeMemory mem = new NetherElytraController.EvadeMemory();
        int rocketActiveTicks = 0;
        int rocketCooldown = 0;
        double sumYawStep = 0.0;
        double maxYawStep = 0.0;

        for (int t = 0; t < 260; t++) {
            if ((t % 12 == 0) || !NetherElytraPathfinder.isActivePathValid(caveSource, path, pos)) {
                List<Vec3> replanned = NetherElytraPathfinder.findPath(caveSource, pos, goalVec, false, 16_000);
                if (!replanned.isEmpty()) path = replanned;
            }
            var out = NetherElytraController.computeControl(
                    caveProbe, path, goal, pos, vel, yaw, pitch, rocketActiveTicks > 0, 18.0, mem);
            double step = Math.abs(net.minecraft.util.Mth.wrapDegrees(out.nextYaw() - yaw));
            sumYawStep += step;
            if (step > maxYawStep) maxYawStep = step;

            yaw = out.nextYaw();
            pitch = out.nextPitch();
            if (out.fireRocket() && rocketCooldown == 0 && rocketActiveTicks == 0) {
                rocketActiveTicks = 20;
                rocketCooldown = 18;
            }
            vel = NetherElytraController.stepElytraPhysics(vel, yaw, pitch, rocketActiveTicks > 0);
            if (rocketActiveTicks > 0) rocketActiveTicks--;
            if (rocketCooldown > 0) rocketCooldown--;
            pos = pos.add(vel);
            assertFalse(NetherElytraController.isBodyBlocked(caveProbe, pos.x, pos.y, pos.z, 0.3),
                    "Cave collision at tick " + t + " pos=" + pos);
            if (pos.x > 64.0 && pos.z > 32.0) {
                break;
            }
        }
        assertTrue(pos.x > 58.0, "Must exit winding 5x5 cave tunnel cleanly, final pos=" + pos);
        assertTrue(maxYawStep <= 16.0, "Max yaw step too jerky in cave: " + maxYawStep);
        assertTrue((sumYawStep / 260.0) < 5.0, "Avg yaw step too jerky in cave: " + (sumYawStep / 260.0));

        // Part 2: Deep dead-end cavern pocket: closed ahead at X=40..56 (|Z|<=80) & sidewalls |Z|>=20 for X=-30..40
        NetherElytraPathfinder.VoxelSource deadEndSource = new NetherElytraPathfinder.VoxelSource() {
            @Override
            public boolean isLoaded(int wx, int wy, int wz) {
                return false;
            }

            @Override
            public boolean isBlocked(int wx, int wy, int wz) {
                if (wy < 56 || wy > 88) return true;
                if (wx >= 40 && wx <= 56 && Math.abs(wz) <= 80) return true;
                if (wx >= -30 && wx <= 40 && Math.abs(wz) >= 20 && Math.abs(wz) <= 80) return true;
                return false;
            }

            @Override
            public boolean isLavaBelow(int wx, int wy, int wz) {
                return false;
            }

            @Override
            public int biomePenalty(int wx, int wy, int wz) {
                return 0;
            }
        };
        List<Vec3> escapePath = NetherElytraPathfinder.findPath(
                deadEndSource, new Vec3(20.0, 72.0, 0.0), new Vec3(120.0, 72.0, 0.0), false, 24_000);
        assertTrue(escapePath.size() >= 2, "Expected dead-end escape path");
        double minX = escapePath.stream().mapToDouble(p -> p.x).min().orElse(20.0);
        double maxAbsZ = escapePath.stream().mapToDouble(p -> Math.abs(p.z)).max().orElse(0.0);
        assertTrue(minX < -15.0 || maxAbsZ >= 78.0,
                "Pathfinder must escape backward out of dead-end pocket (minX=" + minX + ", maxAbsZ=" + maxAbsZ + ")");
    }

    @Test
    void netherAutopilotFliesRealSeedRegionWhereUserStuck() {
        long seed = 866579671613218588L;
        NetherSeedTerrain.invalidate();

        NetherElytraController.BlockHazardProbe seedProbe =
                (bx, by, bz) -> NetherSeedTerrain.isSolidExact(seed, bx, by, bz);

        NetherElytraPathfinder.VoxelSource seedSource = new NetherElytraPathfinder.VoxelSource() {
            @Override
            public boolean isLoaded(int wx, int wy, int wz) {
                return false;
            }

            @Override
            public boolean isBlocked(int wx, int wy, int wz) {
                return wy < 32 || wy > 122 || !NetherSeedTerrain.isPassable(seed, wx, wy, wz);
            }

            @Override
            public boolean isLavaBelow(int wx, int wy, int wz) {
                return NetherSeedTerrain.isLavaHazard(seed, wx, wy, wz);
            }

            @Override
            public int biomePenalty(int wx, int wy, int wz) {
                return NetherSeedTerrain.isBasaltDelta(seed, wx, wy, wz) ? 65 : 0;
            }
        };

        // Find open cavern start near Baritone region 4,8 / 4,9 (~2300, 75, 4800) heading to (13134, 72, 31413)
        Vec3 startPos = null;
        outer:
        for (int r = 0; r <= 96; r += 4) {
            for (int ox = -r; ox <= r; ox += 4) {
                for (int oz = -r; oz <= r; oz += 4) {
                    for (int y = 92; y >= 48; y -= 4) {
                        int x = 2300 + ox;
                        int z = 4800 + oz;
                        if (!NetherElytraController.isBodyBlocked(seedProbe, x + 0.5, y, z + 0.5, 1.4)) {
                            startPos = new Vec3(x + 0.5, y, z + 0.5);
                            break outer;
                        }
                    }
                }
            }
        }
        assertNotNull(startPos, "Expected open cavern near region 4,8 / 4,9 on real seed");

        BlockPos goal = new BlockPos(13134, 72, 31413);
        Vec3 goalVec = new Vec3(goal.getX() + 0.5, goal.getY() + 0.5, goal.getZ() + 0.5);
        double initialGoalDist = startPos.distanceTo(goalVec);

        List<NetherElytraPathfinder.DeadEndZone> zones = new ArrayList<>();
        List<Vec3> path = NetherElytraPathfinder.findPath(seedSource, startPos, goalVec, false, 36_000, zones);
        assertTrue(path.size() >= 2, "Pathfinder must find initial path in region 4,8/4,9");

        Vec3 pos = startPos;
        Vec3 launchTarget = path.get(1);
        float yaw = (float) Math.toDegrees(Math.atan2(-(launchTarget.x - pos.x), launchTarget.z - pos.z));
        float pitch = -4.0f;
        Vec3 vel = NetherElytraController.dirFromYawPitch(yaw, pitch).scale(0.65);

        NetherElytraController.EvadeMemory mem = new NetherElytraController.EvadeMemory();
        int rocketActiveTicks = 0;
        int rocketCooldown = 0;
        double sumYawStep = 0.0;
        double maxYawStep = 0.0;
        Vec3 anchorPos = pos;
        int anchorTick = 0;

        for (int t = 0; t < 700; t++) {
            boolean needReplan = false;
            if (t - anchorTick >= 100) {
                double oldDist = Math.hypot(goalVec.x - anchorPos.x, goalVec.z - anchorPos.z);
                double curDist = Math.hypot(goalVec.x - pos.x, goalVec.z - pos.z);
                if (oldDist - curDist < 24.0) {
                    Vec3 tip = path.get(path.size() - 1);
                    zones.add(new NetherElytraPathfinder.DeadEndZone(tip.x, tip.z, Long.MAX_VALUE));
                    needReplan = true;
                }
                anchorPos = pos;
                anchorTick = t;
            }
            if (needReplan || (t % 35 == 0) || !NetherElytraPathfinder.isActivePathValid(seedSource, path, pos)) {
                List<Vec3> replanned = NetherElytraPathfinder.findPath(seedSource, pos, goalVec, false, 36_000, zones);
                if (!replanned.isEmpty()) {
                    path = replanned;
                }
            }

            var out = NetherElytraController.computeControl(
                    seedProbe, path, goal, pos, vel, yaw, pitch,
                    rocketActiveTicks > 0, 24.0, mem);
            double yawStep = Math.abs(net.minecraft.util.Mth.wrapDegrees(out.nextYaw() - yaw));
            sumYawStep += yawStep;
            if (yawStep > maxYawStep) maxYawStep = yawStep;

            yaw = out.nextYaw();
            pitch = out.nextPitch();
            if (out.fireRocket() && rocketCooldown == 0 && rocketActiveTicks == 0) {
                rocketActiveTicks = 22;
                rocketCooldown = 20;
            }

            vel = NetherElytraController.stepElytraPhysics(vel, yaw, pitch, rocketActiveTicks > 0);
            if (rocketActiveTicks > 0) rocketActiveTicks--;
            if (rocketCooldown > 0) rocketCooldown--;

            pos = pos.add(vel);
            assertFalse(NetherElytraController.isBodyBlocked(seedProbe, pos.x, pos.y, pos.z, 0.3),
                    "Simulated collision at tick " + t + " pos=" + pos + " vel=" + vel);
            assertTrue(pos.y > 33.0 && pos.y < 121.0, "Out of safe Nether Y bounds at tick " + t + " y=" + pos.y);
        }

        double progressTowardGoal = initialGoalDist - pos.distanceTo(goalVec);
        double avgYawStep = sumYawStep / 700.0;
        assertTrue(progressTowardGoal > 250.0,
                "Expected >250m progress through region 4,8/4,9 caves over 700 ticks, got " + progressTowardGoal);
        assertTrue(avgYawStep < 5.5, "Expected smooth average yaw steering (<5.5 deg/tick), got " + avgYawStep);
        assertTrue(maxYawStep <= 16.0, "Expected bounded max yaw step (<=16 deg/tick), got " + maxYawStep);
    }
}

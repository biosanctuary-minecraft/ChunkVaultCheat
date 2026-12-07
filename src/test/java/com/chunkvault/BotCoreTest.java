package com.chunkvault;

import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.ElytraLandingMode;
import com.chunkvault.autopilot.FireworkCrafter;
import com.chunkvault.bot.BotApprovalManager;
import com.chunkvault.bot.BotBlockBreaker;
import com.chunkvault.bot.BotContext;
import com.chunkvault.bot.BotInventoryHelper;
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
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.save.SeedStructureClassifier;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.MapPinFilter;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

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
                .build(VanillaRegistries.createLookup())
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
}

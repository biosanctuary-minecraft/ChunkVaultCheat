package com.chunkvault.gui;

import com.chunkvault.Lang;
import com.chunkvault.bot.BaseScanner;
import com.chunkvault.bot.BotApprovalManager;
import com.chunkvault.bot.BotSeedOracle;
import com.chunkvault.bot.BuilderModule;
import com.chunkvault.bot.GatherRequest;
import com.chunkvault.bot.GathererBot;
import com.chunkvault.bot.IndexBaseChestsTask;
import com.chunkvault.bot.StorageService;
import com.chunkvault.bot.WoodType;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Native ChunkVault Bot & Base Management screen with 3 tabs:
 * Modules (Gatherer + Seeds + Travel + Safety), Base Zones & Portals, and Antigravity Approvals.
 */
public class BotScreen extends Screen {
    private static final int TAB_MODULES = 0;
    private static final int TAB_BASE = 1;
    private static final int TAB_APPROVALS = 2;
    private static final int[] TAB_ACCENTS = {0xFF50E088, 0xFF38BDF8, 0xFFB084FF};

    private static final int PANEL_MAX_W = 480;
    private static final int ROW_H = 30;
    private static final int HEADER_H = 24;
    private static final int SCROLLBAR_W = 8;
    private static final int SEED_W = 128;

    private enum SeedTarget {
        OVERWORLD,
        NETHER,
        END
    }

    private static final Set<String> COLLAPSED_SECTIONS = new HashSet<>(Set.of(
            "mod.gatherer",
            "mod.builder"
    ));
    private static boolean showGatherWoodSub;
    private static boolean showGatherTravelSub;
    private static boolean showGatherSafetySub;
    private static boolean showGatherTargetsSub;

    private static boolean isExpanded(String sectionKey) {
        return !COLLAPSED_SECTIONS.contains(sectionKey);
    }

    private void toggleSection(String sectionKey) {
        applyBotSeeds();
        if (!COLLAPSED_SECTIONS.add(sectionKey)) {
            COLLAPSED_SECTIONS.remove(sectionKey);
        }
        rebuildRows();
    }

    private final Screen parent;
    private int activeTab = TAB_MODULES;
    private int scroll;
    private boolean draggingScrollbar;
    private double scrollDragOffset;

    private int listX0, listX1, listY0, listY1;
    private int tabY0, tabY1;
    private int[] tabX0 = new int[3], tabX1 = new int[3];
    private int doneX0, doneX1, doneY0, doneY1;

    private int bannerY0, bannerY1;
    private int allowX0, allowX1, alwaysX0, alwaysX1, denyX0, denyX1, bannerBtnY0, bannerBtnY1;

    private EditBox botSeedBox;
    private EditBox botNetherSeedBox;
    private EditBox botEndSeedBox;
    private String botSeedText = "";
    private String botNetherSeedText = "";
    private String botEndSeedText = "";

    private final List<Row> rows = new ArrayList<>();

    public BotScreen(Screen parent) {
        this(parent, TAB_MODULES);
    }

    public BotScreen(Screen parent, int initialTab) {
        super(Lang.c("bot.screen.title"));
        this.parent = parent;
        this.activeTab = Math.max(0, Math.min(2, initialTab));
        ChunkVaultSettings cfg = ChunkVaultSettings.get();
        OptionalLong effOw = cfg.effectiveBotSeed();
        this.botSeedText = effOw.isPresent() ? Long.toString(effOw.getAsLong()) : "";
        this.botNetherSeedText = cfg.botNetherSeedOverrideSet()
                ? Long.toString(cfg.botNetherSeedOverride()) : "";
        this.botEndSeedText = cfg.botEndSeedOverrideSet()
                ? Long.toString(cfg.botEndSeedOverride()) : "";
    }

    @Override
    protected void init() {
        super.init();
        int panelW = Math.min(PANEL_MAX_W, this.width - 24);
        listX0 = (this.width - panelW) / 2;
        listX1 = listX0 + panelW;

        tabY0 = 36;
        tabY1 = tabY0 + 20;
        int gap = 4;
        int tabW = (panelW - 2 * gap) / 3;
        for (int i = 0; i < 3; i++) {
            tabX0[i] = listX0 + i * (tabW + gap);
            tabX1[i] = (i == 2) ? listX1 : tabX0[i] + tabW;
        }

        doneY0 = this.height - 30;
        doneY1 = doneY0 + 20;
        doneX0 = this.width / 2 - 64;
        doneX1 = this.width / 2 + 64;

        botSeedBox = createSeedBox("bot_seed_ow", botSeedText, val -> botSeedText = val);
        botNetherSeedBox = createSeedBox("bot_seed_nether", botNetherSeedText, val -> botNetherSeedText = val);
        botEndSeedBox = createSeedBox("bot_seed_end", botEndSeedText, val -> botEndSeedText = val);

        updateLayoutBounds();
        BuilderModule.get().refresh(this.minecraft);
        rebuildRows();
    }

    private EditBox createSeedBox(String name, String initialValue, Consumer<String> responder) {
        EditBox box = addRenderableWidget(new EditBox(this.font, listX0, 0, SEED_W, 18, Component.literal(name)));
        box.setMaxLength(32);
        box.setHint(Lang.c("autopilot.set.struct_seed_box"));
        box.setValue(initialValue);
        box.setResponder(responder);
        box.setVisible(false);
        box.active = false;
        return box;
    }

    private void updateLayoutBounds() {
        boolean hasPending = BotApprovalManager.get().hasPending();
        if (hasPending) {
            bannerY0 = tabY1 + 5;
            bannerY1 = bannerY0 + 44;
            listY0 = bannerY1 + 6;
        } else {
            bannerY0 = 0;
            bannerY1 = 0;
            listY0 = tabY1 + 6;
        }
        listY1 = this.height - 38;
    }

    private void rebuildRows() {
        rows.clear();
        ChunkVaultSettings s = ChunkVaultSettings.get();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        Minecraft mc = Minecraft.getInstance();
        String curDim = mc.level != null ? mc.level.dimension().identifier().toString() : "minecraft:overworld";

        switch (activeTab) {
            case TAB_MODULES -> {
                rows.add(new HeaderRow(
                        "mod.gatherer",
                        Lang.s("bot.sec.gatherer"),
                        0xFF50E088,
                        GathererBot.get().statusText(),
                        GathererBot.get().isActive() ? Lang.s("bot.btn.stop") : Lang.s("bot.btn.start"),
                        GathererBot.get().isActive() ? 0xFF9E3333 : 0xFF1F7A4D,
                        () -> {
                            GathererBot.get().toggle();
                            rebuildRows();
                        }
                ));
                if (isExpanded("mod.gatherer")) {
                    rows.add(new DoubleActionRow(
                            Lang.s("bot.gather.status", GathererBot.get().statusText()),
                            Lang.s("bot.mod.woodcutter_desc"),
                            GathererBot.get().isActive() ? Lang.s("bot.btn.stop") : Lang.s("bot.btn.start"),
                            GathererBot.get().isActive() ? 0xFF9E3333 : 0xFF1F7A4D,
                            () -> {
                                GathererBot.get().toggle();
                                rebuildRows();
                            },
                            Lang.s("bot.btn.scan_base"),
                            0xFF28557A,
                            () -> BaseScanner.scanNow(mc, true)
                    ));
                    rows.add(new ActionRow(
                            Lang.s("bot.gather.open_catalog"),
                            Lang.s("bot.gather.open_catalog.desc"),
                            Lang.s("bot.gather.open_catalog.btn"),
                            0xFF1F9D53,
                            () -> Minecraft.getInstance().setScreenAndShow(new GatherCatalogScreen(this))
                    ));
                    rows.add(new CycleRow(
                            "Склад базы",
                            "AUTO — брать со склада | ASK — спрашивать | OFF — добывать с нуля",
                            s::botBaseStorageMode,
                            () -> {
                                String cur = s.botBaseStorageMode();
                                s.setBotBaseStorageMode("AUTO".equals(cur) ? "ASK" : ("ASK".equals(cur) ? "OFF" : "AUTO"));
                            },
                            0xFF28557A
                    ));
                    List<GatherRequest> q = GathererBot.get().queue();
                    rows.add(new DoubleActionRow(
                            Lang.s("bot.gather.queue", q.size()),
                            q.isEmpty() ? Lang.s("bot.gather.queue.empty") : q.get(0).displayLabel(),
                            GathererBot.get().isActive() ? Lang.s("bot.btn.stop") : Lang.s("bot.btn.start"),
                            GathererBot.get().isActive() ? 0xFF9E3333 : 0xFF1F7A4D,
                            () -> {
                                GathererBot.get().toggle();
                                rebuildRows();
                            },
                            Lang.s("bot.btn.clear"), 0xFF5A3338,
                            () -> {
                                GathererBot.get().clearQueue();
                                rebuildRows();
                            }
                    ));
                    for (int qi = 0; qi < q.size(); qi++) {
                        rows.add(new QueueItemRow(qi, q.get(qi)));
                    }

                    rows.add(new ToggleRow(
                            Lang.s("bot.sec.wood_sub"), Lang.s("bot.gather.show_sub"),
                            () -> showGatherWoodSub,
                            v -> { showGatherWoodSub = v; rebuildRows(); }
                    ));
                    if (showGatherWoodSub) {
                        rows.add(new CycleRow(
                                Lang.s("bot.set.wood_type"), Lang.s("bot.set.wood_type.desc"),
                                () -> Lang.s(WoodType.byName(s.botWoodType()).langKey()),
                                () -> s.setBotWoodType(WoodType.byName(s.botWoodType()).next().name()),
                                0xFF2A7A58
                        ));
                        rows.add(new StepRow(
                                Lang.s("bot.set.target_logs"), Lang.s("bot.set.target_logs.desc"),
                                () -> {
                                    int n = s.botTargetLogs();
                                    if (n <= 0) return "∞";
                                    if (n >= 64 && n % 64 == 0) return Lang.s("bot.gather.stacks_fmt", n, n / 64);
                                    return Integer.toString(n);
                                },
                                () -> s.setBotTargetLogs(Math.max(0, s.botTargetLogs() - 16)),
                                () -> s.setBotTargetLogs(s.botTargetLogs() + 16)
                        ));
                        rows.add(new StepRow(
                                Lang.s("bot.set.scan_radius"), Lang.s("bot.set.scan_radius.desc"),
                                () -> s.botScanRadius() + "m",
                                () -> s.setBotScanRadius(s.botScanRadius() - 8),
                                () -> s.setBotScanRadius(s.botScanRadius() + 8)
                        ));
                        rows.add(new StepRow(
                                Lang.s("bot.set.chop_height"), Lang.s("bot.set.chop_height.desc"),
                                () -> Integer.toString(s.botMaxChopHeight()),
                                () -> s.setBotMaxChopHeight(s.botMaxChopHeight() - 1),
                                () -> s.setBotMaxChopHeight(s.botMaxChopHeight() + 1)
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.replant"), Lang.s("bot.set.replant.desc"),
                                s::botReplantSaplings, s::setBotReplantSaplings
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.collect_drops"), Lang.s("bot.set.collect_drops.desc"),
                                s::botCollectDrops, s::setBotCollectDrops
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.deposit_saplings"), Lang.s("bot.set.deposit_saplings.desc"),
                                s::botDepositSaplings, s::setBotDepositSaplings
                        ));
                    }

                    rows.add(new ToggleRow(
                            "Сиды измерений и /cv полёт", Lang.s("bot.gather.show_sub"),
                            () -> showGatherTravelSub,
                            v -> {
                                applyBotSeeds();
                                showGatherTravelSub = v;
                                rebuildRows();
                            }
                    ));
                    if (showGatherTravelSub) {
                        rows.add(new ToggleRow(
                                "Поиск по сиду мира",
                                "Офлайн-расчёт биомов, структур и точек по сиду вне зон базы",
                                s::botUseSeedSearch, s::setBotUseSeedSearch
                        ));
                        rows.add(new SeedRow(
                                SeedTarget.OVERWORLD,
                                "Сид Верхнего мира",
                                "Overworld: биомы, структуры и логика бота/базы"
                        ));
                        rows.add(new SeedRow(
                                SeedTarget.NETHER,
                                "Сид Незера",
                                "The Nether (пусто = использовать сид Верхнего мира)"
                        ));
                        rows.add(new SeedRow(
                                SeedTarget.END,
                                "Сид Энда",
                                "The End: города и корабли (пусто = общий сид)"
                        ));
                        rows.add(new StepRow(
                                "Радиус поиска по сиду",
                                "Максимальная дальность поиска биомов и точек по сиду",
                                () -> s.botSeedSearchRadius() + "m",
                                () -> s.setBotSeedSearchRadius(s.botSeedSearchRadius() - 500),
                                () -> s.setBotSeedSearchRadius(s.botSeedSearchRadius() + 500)
                        ));
                        rows.add(new StepRow(
                                Lang.s("bot.set.base_margin"), Lang.s("bot.set.base_margin.desc"),
                                () -> s.botBaseExcludeMargin() + "m",
                                () -> s.setBotBaseExcludeMargin(s.botBaseExcludeMargin() - 8),
                                () -> s.setBotBaseExcludeMargin(s.botBaseExcludeMargin() + 8)
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.use_elytra"),
                                "Летать на дальние цели и обратно на базу через /cv",
                                s::botUseElytra, s::setBotUseElytra
                        ));
                        rows.add(new StepRow(
                                Lang.s("bot.set.elytra_min_dist"), Lang.s("bot.set.elytra_min_dist.desc"),
                                () -> s.botElytraMinDist() + "m",
                                () -> s.setBotElytraMinDist(s.botElytraMinDist() - 32),
                                () -> s.setBotElytraMinDist(s.botElytraMinDist() + 32)
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.fetch_gear"), Lang.s("bot.set.fetch_gear.desc"),
                                s::botFetchGearFromBase, s::setBotFetchGearFromBase
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.swap_chestplate"), Lang.s("bot.set.swap_chestplate.desc"),
                                s::botSwapChestplateOnLand, s::setBotSwapChestplateOnLand
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.baritone_break"), Lang.s("bot.set.baritone_break.desc"),
                                s::botAllowBaritoneBreakOutside, s::setBotAllowBaritoneBreakOutside
                        ));
                    }

                    rows.add(new ToggleRow(
                            Lang.s("bot.sec.safety_tools"), Lang.s("bot.gather.show_sub"),
                            () -> showGatherSafetySub,
                            v -> { showGatherSafetySub = v; rebuildRows(); }
                    ));
                    if (showGatherSafetySub) {
                        rows.add(new StepRow(
                                Lang.s("bot.set.min_axe_dur"), Lang.s("bot.set.min_axe_dur.desc"),
                                () -> Integer.toString(s.botMinAxeDurability()),
                                () -> s.setBotMinAxeDurability(s.botMinAxeDurability() - 5),
                                () -> s.setBotMinAxeDurability(s.botMinAxeDurability() + 5)
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.auto_swap_axe"), Lang.s("bot.set.auto_swap_axe.desc"),
                                s::botAutoSwapAxe, s::setBotAutoSwapAxe
                        ));
                        rows.add(new StepRow(
                                Lang.s("bot.set.min_free_slots"), Lang.s("bot.set.min_free_slots.desc"),
                                () -> Integer.toString(s.botMinFreeSlots()),
                                () -> s.setBotMinFreeSlots(s.botMinFreeSlots() - 1),
                                () -> s.setBotMinFreeSlots(s.botMinFreeSlots() + 1)
                        ));
                        rows.add(new CycleRow(
                                Lang.s("bot.set.smart_cleanup"), Lang.s("bot.set.smart_cleanup.desc"),
                                () -> Lang.s("bot.cleanup." + s.botSmartCleanupMode().toLowerCase()),
                                () -> {
                                    String cur = s.botSmartCleanupMode();
                                    s.setBotSmartCleanupMode(switch (cur) {
                                        case "AUTO" -> "BASE_CHEST";
                                        case "BASE_CHEST" -> "SHULKER";
                                        case "SHULKER" -> "OFF";
                                        default -> "AUTO";
                                    });
                                },
                                0xFF1F7A8C
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.auto_eat"), Lang.s("bot.set.auto_eat.desc"),
                                s::botAutoEat, s::setBotAutoEat
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.sleep_night"), Lang.s("bot.set.sleep_night.desc"),
                                s::botSleepAtNight, s::setBotSleepAtNight
                        ));
                        rows.add(new CycleRow(
                                Lang.s("bot.set.enemy_action"), Lang.s("bot.set.enemy_action.desc"),
                                s::botEnemyAction,
                                () -> {
                                    String cur = s.botEnemyAction();
                                    s.setBotEnemyAction("PAUSE".equals(cur) ? "DISCONNECT" : ("DISCONNECT".equals(cur) ? "OFF" : "PAUSE"));
                                },
                                0xFF7B4FD6
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.low_hp_dc"), Lang.s("bot.set.low_hp_dc.desc"),
                                s::botLowHpDisconnect, s::setBotLowHpDisconnect
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.fetch_totems"), Lang.s("bot.set.fetch_totems.desc"),
                                s::botFetchTotems, s::setBotFetchTotems
                        ));
                        rows.add(new StepRow(
                                Lang.s("bot.set.totem_count"), Lang.s("bot.set.totem_count.desc"),
                                () -> Integer.toString(s.botTotemTargetCount()),
                                () -> s.setBotTotemTargetCount(s.botTotemTargetCount() - 1),
                                () -> s.setBotTotemTargetCount(s.botTotemTargetCount() + 1)
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.ask_no_totems"), Lang.s("bot.set.ask_no_totems.desc"),
                                s::botAskIfNoTotems, s::setBotAskIfNoTotems
                        ));
                        rows.add(new ToggleRow(
                                Lang.s("bot.set.pause_combat"), Lang.s("bot.set.pause_combat.desc"),
                                s::botPauseForCombat, s::setBotPauseForCombat
                        ));
                        rows.add(new StepRow(
                                Lang.s("bot.set.combat_range"), Lang.s("bot.set.combat_range.desc"),
                                () -> String.format("%.1fm", s.botCombatPauseRange()),
                                () -> s.setBotCombatPauseRange(s.botCombatPauseRange() - 0.5),
                                () -> s.setBotCombatPauseRange(s.botCombatPauseRange() + 0.5)
                        ));
                    }

                    rows.add(new ToggleRow(
                            Lang.s("bot.sec.manual_targets"), Lang.s("bot.gather.show_sub"),
                            () -> showGatherTargetsSub,
                            v -> { showGatherTargetsSub = v; rebuildRows(); }
                    ));
                    if (showGatherTargetsSub) {
                        BlockPos bed = base.effectiveBedPos();
                        rows.add(new DoubleActionRow(
                                Lang.s("bot.target.bed", bed != null ? bed.toShortString() : Lang.s("bot.target.none")),
                                Lang.s("bot.target.bed.desc"),
                                Lang.s("bot.btn.set_here"), 0xFF28557A,
                                () -> {
                                    if (mc.player != null) {
                                        base.setManualBedPos(mc.player.blockPosition(), curDim);
                                        rebuildRows();
                                    }
                                },
                                Lang.s("bot.btn.clear"), 0xFF5A3338,
                                () -> {
                                    base.clearBeds();
                                    rebuildRows();
                                }
                        ));
                        rows.add(new DoubleActionRow(
                                Lang.s("bot.target.deposit", base.depositChests.size()),
                                Lang.s("bot.target.deposit.desc"),
                                Lang.s("bot.btn.add_look"), 0xFF28557A,
                                () -> {
                                    BlockPos target = BaseScanner.lookTargetOrPlayer(mc);
                                    if (target != null) {
                                        base.addDepositChest(target, curDim);
                                        rebuildRows();
                                    }
                                },
                                Lang.s("bot.btn.clear"), 0xFF5A3338,
                                () -> {
                                    base.clearDepositChests();
                                    rebuildRows();
                                }
                        ));
                        rows.add(new DoubleActionRow(
                                Lang.s("bot.target.buffer", base.bufferChests.size()),
                                Lang.s("bot.target.buffer.desc"),
                                Lang.s("bot.btn.add_look"), 0xFF28557A,
                                () -> {
                                    BlockPos target = BaseScanner.lookTargetOrPlayer(mc);
                                    if (target != null) {
                                        base.addBufferChest(target, curDim);
                                        rebuildRows();
                                    }
                                },
                                Lang.s("bot.btn.clear"), 0xFF5A3338,
                                () -> {
                                    base.clearBufferChests();
                                    rebuildRows();
                                }
                        ));
                        rows.add(new DoubleActionRow(
                                Lang.s("bot.target.gear", base.gearChests.size()),
                                Lang.s("bot.target.gear.desc"),
                                Lang.s("bot.btn.add_look"), 0xFF28557A,
                                () -> {
                                    BlockPos target = BaseScanner.lookTargetOrPlayer(mc);
                                    if (target != null) {
                                        base.addGearChest(target, curDim);
                                        rebuildRows();
                                    }
                                },
                                Lang.s("bot.btn.clear"), 0xFF5A3338,
                                () -> {
                                    base.clearGearChests();
                                    rebuildRows();
                                }
                        ));
                        rows.add(new DoubleActionRow(
                                Lang.s("bot.target.forest",
                                        BaseAreaStore.activeForestTarget != null ? BaseAreaStore.activeForestTarget.toShortString()
                                                : (base.manualForestPos != null ? base.manualForestPos.toShortString() : Lang.s("bot.target.none"))),
                                Lang.s("bot.target.forest.desc"),
                                Lang.s("bot.btn.set_here"), 0xFF28557A,
                                () -> {
                                    if (mc.player != null) {
                                        BlockPos pos = mc.player.blockPosition();
                                        base.setManualForestPos(pos);
                                        BaseAreaStore.activeForestTarget = pos;
                                        rebuildRows();
                                    }
                                },
                                Lang.s("bot.btn.clear"), 0xFF5A3338,
                                () -> {
                                    base.setManualForestPos(null);
                                    BaseAreaStore.activeForestTarget = null;
                                    rebuildRows();
                                }
                        ));
                    }
                }

                BuilderModule bld = BuilderModule.get();
                rows.add(new HeaderRow(
                        "mod.builder",
                        Lang.s("bot.sec.builder"),
                        0xFF38BDF8,
                        bld.schematics().size() + " .litematic",
                        Lang.s("bot.builder.refresh"),
                        0xFF28557A,
                        () -> {
                            bld.refresh(mc);
                            rebuildRows();
                        }
                ));
                if (isExpanded("mod.builder")) {
                    rows.add(new DoubleActionRow(
                            Lang.s("bot.builder.schematic", bld.selectedName()),
                            Lang.s("bot.builder.summary_counts", bld.totalNeeded(), bld.totalMissing()),
                            Lang.s("bot.builder.prev"), 0xFF333C4D,
                            () -> {
                                bld.cycleSelected(mc, -1);
                                rebuildRows();
                            },
                            Lang.s("bot.builder.next"), 0xFF333C4D,
                            () -> {
                                bld.cycleSelected(mc, 1);
                                rebuildRows();
                            }
                    ));
                    rows.add(new DoubleActionRow(
                            Lang.s("bot.builder.actions"),
                            bld.lastError().isEmpty()
                                    ? (bld.totalMissing() == 0 && bld.totalNeeded() > 0
                                    ? Lang.s("bot.builder.all_ok")
                                    : Lang.s("bot.builder.actions.desc"))
                                    : bld.lastError(),
                            Lang.s("bot.builder.gather_missing"), 0xFF1F7A4D,
                            () -> {
                                int added = bld.enqueueMissingToGatherer();
                                if (mc.player != null) {
                                    mc.player.sendSystemMessage(Component.literal("§b[ChunkVault] "
                                            + Lang.s(added > 0 ? "bot.builder.queued_missing" : "bot.builder.no_gatherable", added)));
                                }
                                rebuildRows();
                            },
                            Lang.s("bot.builder.build"), 0xFF28557A,
                            () -> {
                                bld.requestBuild(mc);
                                updateLayoutBounds();
                                rebuildRows();
                            }
                    ));
                    List<BuilderModule.MaterialEntry> mats = bld.materials();
                    if (bld.schematics().isEmpty()) {
                        rows.add(new InfoRow(Lang.s("bot.builder.no_files")));
                    } else if (mats.isEmpty()) {
                        rows.add(new InfoRow(Lang.s("bot.builder.empty_mat")));
                    } else {
                        int limit = Math.min(10, mats.size());
                        for (int i = 0; i < limit; i++) {
                            BuilderModule.MaterialEntry me = mats.get(i);
                            String shortId = me.itemId().replace("minecraft:", "");
                            rows.add(new InfoRow(Lang.s("bot.builder.mat_line",
                                    shortId, me.needed(), me.inBase(), me.missing())));
                        }
                    }
                }
            }
            case TAB_BASE -> {
                rows.add(new HeaderRow("base.zones", Lang.s("base.sec.zones"), 0xFF50E088));
                if (isExpanded("base.zones")) {
                    rows.add(new DoubleActionRow(
                            Lang.s("base.actions.select"),
                            Lang.s("base.actions.select.desc"),
                            Lang.s("base.btn.pick_map"), 0xFF1F7A4D,
                            () -> Minecraft.getInstance().setScreenAndShow(new MapScreen().startBaseSelection()),
                            Lang.s("base.btn.coords"), 0xFF28557A,
                            () -> Minecraft.getInstance().setScreenAndShow(new BaseAreaInputScreen(this))
                    ));
                    rows.add(new DoubleActionRow(
                            Lang.s("base.actions.quick"),
                            Lang.s("base.actions.quick.desc"),
                            Lang.s("base.btn.r50"), 0xFF28557A,
                            () -> {
                                if (mc.player != null) {
                                    BaseAreaStore.addZoneRadius(curDim, null,
                                            (int) Math.floor(mc.player.getX()),
                                            (int) Math.floor(mc.player.getZ()), 50);
                                    if (s.botAutoScanBase()) BaseScanner.scanNow(mc, false);
                                    rebuildRows();
                                }
                            },
                            Lang.s("bot.btn.scan_base"), 0xFF5A3D82,
                            () -> {
                                BaseScanner.scanNow(mc, true);
                                updateLayoutBounds();
                                rebuildRows();
                            }
                    ));
                    rows.add(new ToggleRow(
                            Lang.s("base.set.protect"), Lang.s("base.set.protect.desc"),
                            () -> base.baseProtectBreak,
                            v -> base.setBaseProtectBreak(v)
                    ));
                    rows.add(new ToggleRow(
                            Lang.s("base.set.show_map"), Lang.s("base.set.show_map.desc"),
                            () -> base.showBaseOnMap,
                            v -> base.setShowBaseOnMap(v)
                    ));
                    rows.add(new ToggleRow(
                            Lang.s("base.set.auto_scan"), Lang.s("base.set.auto_scan.desc"),
                            s::botAutoScanBase, s::setBotAutoScanBase
                    ));

                    rows.add(new ActionRow(
                            Lang.s("base.objects.summary"),
                            Lang.s("base.objects.counts",
                                    base.beds.size(), base.depositChests.size(), base.gearChests.size(),
                                    base.craftingTables.size() + base.furnaces.size() + base.enderChests.size(),
                                    base.portals.size()),
                            Lang.s("bot.btn.scan_base"), 0xFF28557A,
                            () -> {
                                BaseScanner.scanNow(mc, true);
                                updateLayoutBounds();
                                rebuildRows();
                            }
                    ));
                    int unopenedInBase = StorageService.get().findUnopenedBaseChests(
                            curDim, mc.player != null ? mc.player.blockPosition() : null).size();
                    rows.add(new ActionRow(
                            Lang.s("base.index.title", unopenedInBase),
                            Lang.s("base.index.desc"),
                            Lang.s("base.index.btn"), 0xFF1F7A8C,
                            () -> {
                                if (GathererBot.get().runUtilityTask(new IndexBaseChestsTask())) {
                                    rebuildRows();
                                }
                            }
                    ));

                    List<BaseAreaStore.BaseZone> zones = base.getZones();
                    if (zones.isEmpty()) {
                        rows.add(new InfoRow(Lang.s("base.zones.empty")));
                    } else {
                        for (BaseAreaStore.BaseZone z : zones) {
                            rows.add(new ZoneRow(z));
                        }
                    }
                }

                rows.add(new HeaderRow("portal.protection", Lang.s("portal.sec.protection"), 0xFFB084FF));
                if (isExpanded("portal.protection")) {
                    rows.add(new ToggleRow(
                            Lang.s("portal.set.forbid_near"), Lang.s("portal.set.forbid_near.desc"),
                            () -> base.forbidPortalNearPlayer,
                            base::setForbidPortalNearPlayer
                    ));
                    rows.add(new StepRow(
                            Lang.s("portal.set.radius"), Lang.s("portal.set.radius.desc"),
                            () -> base.noPortalPlayerRadius + "m",
                            () -> base.setNoPortalPlayerRadius(base.noPortalPlayerRadius - 32),
                            () -> base.setNoPortalPlayerRadius(base.noPortalPlayerRadius + 32)
                    ));
                    rows.add(new CycleRow(
                            Lang.s("portal.set.mode"), Lang.s("portal.set.mode.desc"),
                            () -> Lang.s("portal.mode." + base.noPortalMode.name().toLowerCase()),
                            () -> base.setNoPortalMode(base.noPortalMode.next()),
                            0xFF6B4CA8
                    ));
                    rows.add(new ToggleRow(
                            Lang.s("portal.set.block_ignite"), Lang.s("portal.set.block_ignite.desc"),
                            () -> base.blockPortalIgnite,
                            base::setBlockPortalIgnite
                    ));
                    rows.add(new DoubleActionRow(
                            Lang.s("portal.set.pinned",
                                    base.pinnedNoPortalEnabled && base.pinnedNoPortalCenter != null
                                            ? base.pinnedNoPortalCenter.toShortString() + " (" + base.pinnedNoPortalRadius + "m)"
                                            : Lang.s("bot.target.none")),
                            Lang.s("portal.set.pinned.desc"),
                            base.pinnedNoPortalEnabled ? Lang.s("portal.btn.unpin") : Lang.s("portal.btn.pin_here"),
                            base.pinnedNoPortalEnabled ? 0xFF7A3844 : 0xFF28557A,
                            () -> {
                                if (base.pinnedNoPortalEnabled) {
                                    base.clearPinnedNoPortalAnchor();
                                } else if (mc.player != null) {
                                    base.setPinnedNoPortalAnchor(mc.player.blockPosition(), curDim, base.noPortalPlayerRadius);
                                }
                                rebuildRows();
                            },
                            Lang.s("portal.btn.add_here"), 0xFF5A3D82,
                            () -> {
                                if (mc.player != null) {
                                    BlockPos p = mc.player.blockPosition();
                                    base.addOrUpdatePortal(new BaseAreaStore.PortalEntry(
                                            base.nextAutoPortalName(curDim), curDim, p, null, false, System.currentTimeMillis()
                                    ));
                                    rebuildRows();
                                }
                            }
                    ));
                }

                rows.add(new HeaderRow("portal.memory", Lang.s("portal.sec.memory", base.portals.size()), 0xFF9DB0C4));
                if (isExpanded("portal.memory")) {
                    List<BaseAreaStore.PortalEntry> portals = new ArrayList<>(base.portals);
                    if (portals.isEmpty()) {
                        rows.add(new InfoRow(Lang.s("portal.list.empty")));
                    } else {
                        for (BaseAreaStore.PortalEntry pe : portals) {
                            rows.add(new PortalRow(pe));
                        }
                    }
                }
            }
            case TAB_APPROVALS -> {
                rows.add(new HeaderRow("appr.gate", Lang.s("bot.sec.approvals"), 0xFFB084FF));
                if (isExpanded("appr.gate")) {
                    rows.add(new ToggleRow(
                            Lang.s("bot.set.ask_before"), Lang.s("bot.set.ask_before.desc"),
                            s::botAskBeforeActions, s::setBotAskBeforeActions
                    ));
                    rows.add(new ActionRow(
                            Lang.s("bot.approvals.reset_all"), Lang.s("bot.approvals.reset_all.desc"),
                            Lang.s("bot.btn.reset"), 0xFF7A3844,
                            () -> {
                                s.resetAllBotAutoAllows();
                                rebuildRows();
                            }
                    ));
                }

                rows.add(new HeaderRow("appr.types", Lang.s("bot.sec.action_types"), 0xFF38BDF8));
                if (isExpanded("appr.types")) {
                    for (BotApprovalManager.ActionType type : BotApprovalManager.ActionType.values()) {
                        rows.add(new CycleRow(
                                Lang.s(type.langKey()),
                                Lang.s("bot.approvals.rule_desc"),
                                () -> s.isBotActionAutoAllowed(type.name())
                                        ? Lang.s("bot.approvals.mode_auto")
                                        : Lang.s("bot.approvals.mode_ask"),
                                () -> s.setBotActionAutoAllowed(type.name(), !s.isBotActionAutoAllowed(type.name())),
                                s.isBotActionAutoAllowed(type.name()) ? 0xFF1F7A4D : 0xFF6B4CA8
                        ));
                    }
                }

                rows.add(new HeaderRow("appr.history", Lang.s("bot.sec.history"), 0xFF9DB0C4));
                if (isExpanded("appr.history")) {
                    List<BotApprovalManager.HistoryEntry> hist = BotApprovalManager.get().history();
                    if (hist.isEmpty()) {
                        rows.add(new InfoRow(Lang.s("bot.history.empty")));
                    } else {
                        for (BotApprovalManager.HistoryEntry entry : hist) {
                            rows.add(new HistoryRow(entry));
                        }
                    }
                }
            }
        }
        clampScroll();
    }

    private int totalRowsHeight() {
        int h = 0;
        for (Row r : rows) h += r.height();
        return h;
    }

    private int maxScroll() {
        return Math.max(0, totalRowsHeight() - (listY1 - listY0));
    }

    private void clampScroll() {
        scroll = Math.max(0, Math.min(maxScroll(), scroll));
    }

    private void applyBotSeeds() {
        ChunkVaultSettings cfg = ChunkVaultSettings.get();

        if (botSeedBox != null) botSeedText = botSeedBox.getValue();
        String trimmedOw = botSeedText != null ? botSeedText.trim() : "";
        if (trimmedOw.isEmpty()) {
            cfg.clearBotSeedOverride();
        } else {
            BotSeedOracle.parseSeedString(trimmedOw).ifPresent(cfg::setBotSeedOverride);
        }

        if (botNetherSeedBox != null) botNetherSeedText = botNetherSeedBox.getValue();
        String trimmedNether = botNetherSeedText != null ? botNetherSeedText.trim() : "";
        if (trimmedNether.isEmpty()) {
            cfg.clearBotNetherSeedOverride();
        } else {
            BotSeedOracle.parseSeedString(trimmedNether).ifPresent(cfg::setBotNetherSeedOverride);
        }

        if (botEndSeedBox != null) botEndSeedText = botEndSeedBox.getValue();
        String trimmedEnd = botEndSeedText != null ? botEndSeedText.trim() : "";
        if (trimmedEnd.isEmpty()) {
            cfg.clearBotEndSeedOverride();
        } else {
            BotSeedOracle.parseSeedString(trimmedEnd).ifPresent(cfg::setBotEndSeedOverride);
        }

        com.chunkvault.save.ContainerDatabase.reclassifyWithSeedAndBase();
    }

    private EditBox boxForTarget(SeedTarget target) {
        return switch (target) {
            case OVERWORLD -> botSeedBox;
            case NETHER -> botNetherSeedBox;
            case END -> botEndSeedBox;
        };
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        updateLayoutBounds();
        g.fill(0, 0, this.width, this.height, 0xF0101218);

        g.centeredText(this.font, Lang.s("bot.screen.title"), this.width / 2, 10, 0xFFFFFFFF);
        g.centeredText(this.font, Lang.s("bot.screen.subtitle"), this.width / 2, 22, 0xFF98A4B8);

        String[] tabLabels = {Lang.s("bot.tab.modules"), Lang.s("bot.tab.base"), Lang.s("bot.tab.approvals")};
        for (int i = 0; i < 3; i++) {
            boolean active = i == activeTab;
            boolean hov = mouseX >= tabX0[i] && mouseX < tabX1[i] && mouseY >= tabY0 && mouseY < tabY1;
            int bg = active ? 0xFF1F2736 : (hov ? 0xFF222836 : 0xFF161A23);
            g.fill(tabX0[i], tabY0, tabX1[i], tabY1, bg);
            if (active) g.fill(tabX0[i], tabY1 - 2, tabX1[i], tabY1, TAB_ACCENTS[i]);
            g.centeredText(this.font, tabLabels[i], (tabX0[i] + tabX1[i]) / 2, tabY0 + 6,
                    active ? 0xFFFFFFFF : 0xFF99A5B8);
        }

        BotApprovalManager.PendingAction pending = BotApprovalManager.get().pending();
        if (pending != null && bannerY1 > bannerY0) {
            renderPendingBanner(g, pending, mouseX, mouseY);
        }

        g.fill(listX0 - 1, listY0 - 1, listX1 + 1, listY1 + 1, 0xFF2C3545);
        g.fill(listX0, listY0, listX1, listY1, 0xFF141820);

        int maxS = maxScroll();
        int contentRight = maxS > 0 ? listX1 - SCROLLBAR_W - 2 : listX1;

        boolean owVisible = false;
        boolean netherVisible = false;
        boolean endVisible = false;
        g.enableScissor(listX0, listY0, contentRight, listY1);
        int y = listY0 - scroll;
        for (Row r : rows) {
            int rh = r.height();
            if (y + rh >= listY0 && y <= listY1) {
                if (r instanceof SeedRow sr) {
                    EditBox box = boxForTarget(sr.target);
                    if (box != null) {
                        int copyX0 = contentRight - 52;
                        box.setX(copyX0 - 4 - SEED_W);
                        box.setY(y + 6);
                        boolean vis = y + 6 >= listY0 && y + 24 <= listY1;
                        box.setVisible(vis);
                        box.active = vis;
                        if (vis) {
                            if (sr.target == SeedTarget.OVERWORLD) owVisible = true;
                            else if (sr.target == SeedTarget.NETHER) netherVisible = true;
                            else if (sr.target == SeedTarget.END) endVisible = true;
                        }
                    }
                }
                r.render(g, listX0, y, contentRight, y + rh, mouseX, mouseY);
                g.fill(listX0 + 6, y + rh - 1, contentRight - 6, y + rh, 0x22FFFFFF);
            }
            y += rh;
        }
        g.disableScissor();

        if (!owVisible && botSeedBox != null) {
            botSeedBox.setVisible(false);
            botSeedBox.active = false;
        }
        if (!netherVisible && botNetherSeedBox != null) {
            botNetherSeedBox.setVisible(false);
            botNetherSeedBox.active = false;
        }
        if (!endVisible && botEndSeedBox != null) {
            botEndSeedBox.setVisible(false);
            botEndSeedBox.active = false;
        }

        if (maxS > 0) {
            int trackX0 = listX1 - SCROLLBAR_W;
            g.fill(trackX0, listY0, listX1, listY1, 0xFF101319);
            int viewH = listY1 - listY0;
            int thumbH = Math.max(20, (int) ((double) viewH * viewH / totalRowsHeight()));
            int thumbY = listY0 + (int) ((double) scroll / maxS * (viewH - thumbH));
            g.fill(trackX0 + 1, thumbY, listX1 - 1, thumbY + thumbH, 0xFF4B5D78);
        }

        boolean doneHov = mouseX >= doneX0 && mouseX < doneX1 && mouseY >= doneY0 && mouseY < doneY1;
        g.fill(doneX0, doneY0, doneX1, doneY1, doneHov ? 0xFF395070 : 0xFF28374E);
        g.centeredText(this.font, Lang.s("common.done"), (doneX0 + doneX1) / 2, doneY0 + 6, 0xFFFFFFFF);

        super.extractRenderState(g, mouseX, mouseY, partialTick);
    }

    private void renderPendingBanner(GuiGraphicsExtractor g, BotApprovalManager.PendingAction pending, int mx, int my) {
        g.fill(listX0 - 1, bannerY0 - 1, listX1 + 1, bannerY1 + 1, 0xFF7B4FD6);
        g.fill(listX0, bannerY0, listX1, bannerY1, 0xFF1C172B);
        String head = Lang.s("bot.approval.hud_header", Lang.s(pending.type().langKey())) + ": " + pending.title();
        g.text(this.font, this.font.plainSubstrByWidth(head, (listX1 - listX0) - 210), listX0 + 8, bannerY0 + 6, 0xFFE8D8FF, true);
        if (pending.details() != null && !pending.details().isBlank()) {
            g.text(this.font, this.font.plainSubstrByWidth(pending.details(), (listX1 - listX0) - 210),
                    listX0 + 8, bannerY0 + 19, 0xFFB0B8C8, false);
        }

        bannerBtnY0 = bannerY0 + 11;
        bannerBtnY1 = bannerY0 + 33;
        denyX1 = listX1 - 8;
        denyX0 = denyX1 - 60;
        alwaysX1 = denyX0 - 4;
        alwaysX0 = alwaysX1 - 60;
        allowX1 = alwaysX0 - 4;
        allowX0 = allowX1 - 66;

        drawSmallBtn(g, allowX0, bannerBtnY0, allowX1, bannerBtnY1, Lang.s("bot.approval.btn_allow"), 0xFF1F7A4D, mx, my);
        drawSmallBtn(g, alwaysX0, bannerBtnY0, alwaysX1, bannerBtnY1, Lang.s("bot.approval.btn_always"), 0xFF216F8C, mx, my);
        drawSmallBtn(g, denyX0, bannerBtnY0, denyX1, bannerBtnY1, Lang.s("bot.approval.btn_deny"), 0xFF8C333A, mx, my);
    }

    private void drawSmallBtn(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, String text, int baseBg, int mx, int my) {
        boolean hov = mx >= x0 && mx < x1 && my >= y0 && my < y1;
        int bg = hov ? (baseBg | 0x202020) : baseBg;
        g.fill(x0, y0, x1, y1, bg);
        g.centeredText(this.font, this.font.plainSubstrByWidth(text, (x1 - x0) - 4),
                (x0 + x1) / 2, y0 + (y1 - y0 - 8) / 2, 0xFFFFFFFF);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        double mx = event.x();
        double my = event.y();

        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            if (mx >= doneX0 && mx < doneX1 && my >= doneY0 && my < doneY1) {
                UiSound.click();
                onClose();
                return true;
            }
            for (int i = 0; i < 3; i++) {
                if (mx >= tabX0[i] && mx < tabX1[i] && my >= tabY0 && my < tabY1) {
                    if (activeTab != i) {
                        UiSound.click();
                        applyBotSeeds();
                        activeTab = i;
                        scroll = 0;
                        rebuildRows();
                    }
                    return true;
                }
            }
            if (BotApprovalManager.get().hasPending() && bannerY1 > bannerY0
                    && my >= bannerBtnY0 && my < bannerBtnY1) {
                if (mx >= allowX0 && mx < allowX1) {
                    UiSound.click();
                    BotApprovalManager.get().approveOnce();
                    updateLayoutBounds();
                    rebuildRows();
                    return true;
                }
                if (mx >= alwaysX0 && mx < alwaysX1) {
                    UiSound.click();
                    BotApprovalManager.get().approveAlways();
                    updateLayoutBounds();
                    rebuildRows();
                    return true;
                }
                if (mx >= denyX0 && mx < denyX1) {
                    UiSound.click();
                    BotApprovalManager.get().deny();
                    updateLayoutBounds();
                    rebuildRows();
                    return true;
                }
            }

            int maxS = maxScroll();
            if (maxS > 0 && mx >= listX1 - SCROLLBAR_W && mx < listX1 && my >= listY0 && my < listY1) {
                draggingScrollbar = true;
                scrollDragOffset = 0;
                updateScrollFromMouse(my);
                return true;
            }

            if (mx >= listX0 && mx < (maxS > 0 ? listX1 - SCROLLBAR_W : listX1) && my >= listY0 && my < listY1) {
                int y = listY0 - scroll;
                int contentRight = maxS > 0 ? listX1 - SCROLLBAR_W - 2 : listX1;
                for (Row r : rows) {
                    int rh = r.height();
                    if (my >= y && my < y + rh) {
                        if (r.click(listX0, y, contentRight, y + rh, mx, my)) {
                            UiSound.click();
                            return true;
                        }
                        break;
                    }
                    y += rh;
                }
            }
        }
        return super.mouseClicked(event, isDoubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingScrollbar) {
            updateScrollFromMouse(event.y());
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingScrollbar) {
            draggingScrollbar = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    private void updateScrollFromMouse(double my) {
        int maxS = maxScroll();
        if (maxS <= 0) return;
        int viewH = listY1 - listY0;
        double frac = Math.max(0.0, Math.min(1.0, (my - listY0) / Math.max(1, viewH)));
        scroll = (int) Math.round(frac * maxS);
        clampScroll();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (maxScroll() > 0 && scrollY != 0) {
            scroll -= (int) Math.round(scrollY * 22);
            clampScroll();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isEscape() && !(this.getFocused() instanceof EditBox eb && eb.canConsumeInput())) {
            onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        applyBotSeeds();
        BaseAreaStore.flushNow();
        Minecraft.getInstance().setScreenAndShow(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // --- Row implementations ---

    private interface Row {
        default int height() { return ROW_H; }
        void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my);
        default boolean click(int x0, int y0, int x1, int y1, double mx, double my) { return false; }
    }

    private final class HeaderRow implements Row {
        private final String sectionKey;
        private final String label;
        private final int accent;
        private final String badgeText;
        private final String quickBtnText;
        private final int quickBtnColor;
        private final Runnable onQuickBtn;

        HeaderRow(String sectionKey, String label, int accent) {
            this(sectionKey, label, accent, null, null, 0, null);
        }

        HeaderRow(String sectionKey, String label, int accent,
                  String badgeText, String quickBtnText, int quickBtnColor, Runnable onQuickBtn) {
            this.sectionKey = sectionKey;
            this.label = label;
            this.accent = accent;
            this.badgeText = badgeText;
            this.quickBtnText = quickBtnText;
            this.quickBtnColor = quickBtnColor;
            this.onQuickBtn = onQuickBtn;
        }

        @Override public int height() { return HEADER_H; }

        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            boolean hov = mx >= x0 && mx < x1 && my >= y0 && my < y1;
            g.fill(x0, y0, x1, y1, hov ? 0xFF232B3A : 0xFF191E29);
            g.fill(x0, y0, x0 + 3, y1, accent);

            boolean expanded = isExpanded(sectionKey);
            int cx = x0 + 11;
            int cy = (y0 + y1) / 2;
            if (expanded) {
                g.fill(cx - 3, cy - 1, cx + 4, cy, accent);
                g.fill(cx - 2, cy, cx + 3, cy + 1, accent);
                g.fill(cx - 1, cy + 1, cx + 2, cy + 2, accent);
                g.fill(cx, cy + 2, cx + 1, cy + 3, accent);
            } else {
                g.fill(cx - 1, cy - 3, cx, cy + 4, accent);
                g.fill(cx, cy - 2, cx + 1, cy + 3, accent);
                g.fill(cx + 1, cy - 1, cx + 2, cy + 2, accent);
                g.fill(cx + 2, cy, cx + 3, cy + 1, accent);
            }

            int rightLimit = quickBtnText != null ? x1 - 68 : x1 - 8;
            if (quickBtnText != null) {
                drawSmallBtn(g, x1 - 62, y0 + 4, x1 - 6, y1 - 4, quickBtnText, quickBtnColor, mx, my);
            }

            int textY = y0 + (HEADER_H - 8) / 2;
            if (badgeText != null && !badgeText.isEmpty()) {
                int bw = font.width(badgeText);
                if (rightLimit - bw > x0 + 110) {
                    g.text(font, badgeText, rightLimit - bw, textY, 0xFF8FA0B4, false);
                    rightLimit -= bw + 8;
                }
            }

            g.text(font, font.plainSubstrByWidth(label, Math.max(40, rightLimit - (x0 + 22))),
                    x0 + 20, textY, accent, true);
        }

        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (quickBtnText != null && onQuickBtn != null && mx >= x1 - 62 && mx < x1 - 6) {
                onQuickBtn.run();
                return true;
            }
            toggleSection(sectionKey);
            return true;
        }
    }

    private final class InfoRow implements Row {
        private final String text;
        InfoRow(String text) { this.text = text; }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            g.text(font, font.plainSubstrByWidth(text, (x1 - x0) - 20), x0 + 10, y0 + 11, 0xFF8896AA, false);
        }
    }

    private final class ToggleRow implements Row {
        private final String label, desc;
        private final BooleanSupplier getter;
        private final Consumer<Boolean> setter;
        ToggleRow(String label, String desc, BooleanSupplier getter, Consumer<Boolean> setter) {
            this.label = label; this.desc = desc; this.getter = getter; this.setter = setter;
        }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            g.text(font, font.plainSubstrByWidth(label, (x1 - x0) - 105), x0 + 8, y0 + 5, 0xFFE8EEF8, false);
            g.text(font, font.plainSubstrByWidth(desc, (x1 - x0) - 105), x0 + 8, y0 + 17, 0xFF8894A8, false);
            boolean on = getter.getAsBoolean();
            int bx0 = x1 - 74, bx1 = x1 - 6, by0 = y0 + 6, by1 = y1 - 6;
            drawSmallBtn(g, bx0, by0, bx1, by1, on ? Lang.s("common.on") : Lang.s("common.off"),
                    on ? 0xFF1F7A4D : 0xFF343B48, mx, my);
        }
        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (mx >= x1 - 74 && mx < x1 - 6) {
                setter.accept(!getter.getAsBoolean());
                return true;
            }
            return false;
        }
    }

    private final class CycleRow implements Row {
        private final String label, desc;
        private final Supplier<String> value;
        private final Runnable onNext;
        private final int accent;
        CycleRow(String label, String desc, Supplier<String> value, Runnable onNext, int accent) {
            this.label = label; this.desc = desc; this.value = value; this.onNext = onNext; this.accent = accent;
        }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            g.text(font, font.plainSubstrByWidth(label, (x1 - x0) - 125), x0 + 8, y0 + 5, 0xFFE8EEF8, false);
            g.text(font, font.plainSubstrByWidth(desc, (x1 - x0) - 125), x0 + 8, y0 + 17, 0xFF8894A8, false);
            drawSmallBtn(g, x1 - 110, y0 + 6, x1 - 6, y1 - 6, value.get(), accent, mx, my);
        }
        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (mx >= x1 - 110 && mx < x1 - 6) {
                onNext.run();
                return true;
            }
            return false;
        }
    }

    private final class StepRow implements Row {
        private final String label, desc;
        private final Supplier<String> value;
        private final Runnable onDec, onInc;
        StepRow(String label, String desc, Supplier<String> value, Runnable onDec, Runnable onInc) {
            this.label = label; this.desc = desc; this.value = value; this.onDec = onDec; this.onInc = onInc;
        }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            g.text(font, font.plainSubstrByWidth(label, (x1 - x0) - 125), x0 + 8, y0 + 5, 0xFFE8EEF8, false);
            g.text(font, font.plainSubstrByWidth(desc, (x1 - x0) - 125), x0 + 8, y0 + 17, 0xFF8894A8, false);
            int by0 = y0 + 6, by1 = y1 - 6;
            drawSmallBtn(g, x1 - 110, by0, x1 - 90, by1, "-", 0xFF333C4D, mx, my);
            g.centeredText(font, value.get(), x1 - 58, y0 + 11, 0xFFFFFFFF);
            drawSmallBtn(g, x1 - 26, by0, x1 - 6, by1, "+", 0xFF333C4D, mx, my);
        }
        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (mx >= x1 - 110 && mx < x1 - 90) { onDec.run(); return true; }
            if (mx >= x1 - 26 && mx < x1 - 6) { onInc.run(); return true; }
            return false;
        }
    }

    private final class ActionRow implements Row {
        private final String label, desc, btnText;
        private final int btnColor;
        private final Runnable onClick;
        ActionRow(String label, String desc, String btnText, int btnColor, Runnable onClick) {
            this.label = label; this.desc = desc; this.btnText = btnText; this.btnColor = btnColor; this.onClick = onClick;
        }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            g.text(font, font.plainSubstrByWidth(label, (x1 - x0) - 125), x0 + 8, y0 + 5, 0xFFE8EEF8, false);
            g.text(font, font.plainSubstrByWidth(desc, (x1 - x0) - 125), x0 + 8, y0 + 17, 0xFF8894A8, false);
            drawSmallBtn(g, x1 - 110, y0 + 6, x1 - 6, y1 - 6, btnText, btnColor, mx, my);
        }
        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (mx >= x1 - 110 && mx < x1 - 6) { onClick.run(); return true; }
            return false;
        }
    }

    private final class DoubleActionRow implements Row {
        private final String label, desc, b1, b2;
        private final int c1, c2;
        private final Runnable r1, r2;
        DoubleActionRow(String label, String desc, String b1, int c1, Runnable r1, String b2, int c2, Runnable r2) {
            this.label = label; this.desc = desc; this.b1 = b1; this.c1 = c1; this.r1 = r1;
            this.b2 = b2; this.c2 = c2; this.r2 = r2;
        }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            g.text(font, font.plainSubstrByWidth(label, (x1 - x0) - 180), x0 + 8, y0 + 5, 0xFFE8EEF8, false);
            g.text(font, font.plainSubstrByWidth(desc, (x1 - x0) - 180), x0 + 8, y0 + 17, 0xFF8894A8, false);
            int by0 = y0 + 6, by1 = y1 - 6;
            drawSmallBtn(g, x1 - 170, by0, x1 - 90, by1, b1, c1, mx, my);
            drawSmallBtn(g, x1 - 86, by0, x1 - 6, by1, b2, c2, mx, my);
        }
        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (mx >= x1 - 170 && mx < x1 - 90) { r1.run(); return true; }
            if (mx >= x1 - 86 && mx < x1 - 6) { r2.run(); return true; }
            return false;
        }
    }

    private final class SeedRow implements Row {
        final SeedTarget target;
        private final String label, desc;
        SeedRow(SeedTarget target, String label, String desc) {
            this.target = target;
            this.label = label;
            this.desc = desc;
        }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            g.text(font, font.plainSubstrByWidth(label, (x1 - x0) - 200), x0 + 8, y0 + 5, 0xFFE8EEF8, false);
            g.text(font, font.plainSubstrByWidth(desc, (x1 - x0) - 200), x0 + 8, y0 + 17, 0xFF8894A8, false);
            drawSmallBtn(g, x1 - 52, y0 + 6, x1 - 6, y1 - 6, Lang.s("autopilot.set.struct_seed_copy"), 0xFF28557A, mx, my);
        }
        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (mx >= x1 - 52 && mx < x1 - 6) {
                ChunkVaultSettings s = ChunkVaultSettings.get();
                OptionalLong eff = switch (target) {
                    case END -> s.autopilotStructureSeedSet()
                            ? OptionalLong.of(s.autopilotStructureSeed())
                            : (s.useSeed() ? OptionalLong.of(s.seed()) : s.effectiveBotSeed());
                    case NETHER -> s.effectiveBotSeed().isPresent()
                            ? s.effectiveBotSeed()
                            : (s.useSeed() ? OptionalLong.of(s.seed()) : OptionalLong.empty());
                    case OVERWORLD -> s.autopilotStructureSeedSet()
                            ? OptionalLong.of(s.autopilotStructureSeed())
                            : (s.useSeed() ? OptionalLong.of(s.seed()) : OptionalLong.empty());
                };
                if (eff.isPresent()) {
                    String val = Long.toString(eff.getAsLong());
                    switch (target) {
                        case OVERWORLD -> {
                            botSeedText = val;
                            if (botSeedBox != null) botSeedBox.setValue(val);
                        }
                        case NETHER -> {
                            botNetherSeedText = val;
                            if (botNetherSeedBox != null) botNetherSeedBox.setValue(val);
                        }
                        case END -> {
                            botEndSeedText = val;
                            if (botEndSeedBox != null) botEndSeedBox.setValue(val);
                        }
                    }
                    applyBotSeeds();
                }
                return true;
            }
            return false;
        }
    }

    private final class ZoneRow implements Row {
        private final BaseAreaStore.BaseZone zone;
        ZoneRow(BaseAreaStore.BaseZone zone) { this.zone = zone; }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            String bounds = "X:" + zone.minX() + ".." + zone.maxX() + " Z:" + zone.minZ() + ".." + zone.maxZ();
            g.text(font, font.plainSubstrByWidth(zone.name() + " (" + shortDim(zone.dimension()) + ")", (x1 - x0) - 180),
                    x0 + 8, y0 + 5, zone.enabled() ? 0xFF7CE8A8 : 0xFF8894A8, false);
            g.text(font, bounds, x0 + 8, y0 + 17, 0xFF8894A8, false);
            int by0 = y0 + 6, by1 = y1 - 6;
            drawSmallBtn(g, x1 - 166, by0, x1 - 114, by1,
                    zone.enabled() ? Lang.s("common.on") : Lang.s("common.off"),
                    zone.enabled() ? 0xFF1F7A4D : 0xFF343B48, mx, my);
            drawSmallBtn(g, x1 - 110, by0, x1 - 36, by1,
                    zone.protectBreak() ? Lang.s("base.badge.shield_on") : Lang.s("base.badge.shield_off"),
                    zone.protectBreak() ? 0xFF28557A : 0xFF343B48, mx, my);
            drawSmallBtn(g, x1 - 32, by0, x1 - 6, by1, "✕", 0xFF8C333A, mx, my);
        }
        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            BaseAreaStore.BaseState base = BaseAreaStore.state();
            if (mx >= x1 - 166 && mx < x1 - 114) { base.toggleZoneEnabled(zone.id()); rebuildRows(); return true; }
            if (mx >= x1 - 110 && mx < x1 - 36) { base.toggleZoneProtect(zone.id()); rebuildRows(); return true; }
            if (mx >= x1 - 32 && mx < x1 - 6) { base.removeZone(zone.id()); rebuildRows(); return true; }
            return false;
        }
    }

    private final class PortalRow implements Row {
        private final BaseAreaStore.PortalEntry portal;
        PortalRow(BaseAreaStore.PortalEntry portal) { this.portal = portal; }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            String link = portal.linkedPos() != null ? " -> " + portal.linkedPos().toShortString() : "";
            g.text(font, portal.name() + " (" + shortDim(portal.dimension()) + ")", x0 + 8, y0 + 5, 0xFFCBA6FF, false);
            g.text(font, portal.pos().toShortString() + link, x0 + 8, y0 + 17, 0xFF8894A8, false);
            drawSmallBtn(g, x1 - 32, y0 + 6, x1 - 6, y1 - 6, "✕", 0xFF8C333A, mx, my);
        }
        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (mx >= x1 - 32 && mx < x1 - 6) {
                BaseAreaStore.state().removePortal(portal.name());
                rebuildRows();
                return true;
            }
            return false;
        }
    }

    private final class HistoryRow implements Row {
        private final BotApprovalManager.HistoryEntry entry;
        HistoryRow(BotApprovalManager.HistoryEntry entry) { this.entry = entry; }
        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            int color = switch (entry.outcome()) {
                case "APPROVED" -> 0xFF50E088;
                case "ALWAYS" -> 0xFF38BDF8;
                case "DENIED" -> 0xFFFF6B6B;
                default -> 0xFF98A4B8;
            };
            g.text(font, "[" + entry.outcome() + "] " + Lang.s(entry.type().langKey()), x0 + 8, y0 + 5, color, false);
            g.text(font, font.plainSubstrByWidth(entry.title(), (x1 - x0) - 20), x0 + 8, y0 + 17, 0xFF98A4B8, false);
        }
    }

    private final class QueueItemRow implements Row {
        private final int index;
        private final GatherRequest req;

        QueueItemRow(int index, GatherRequest req) {
            this.index = index;
            this.req = req;
        }

        @Override public int height() {
            return 24;
        }

        @Override public void render(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int mx, int my) {
            g.fakeItem(req.iconStack(), x0 + 10, y0 + 4);
            String label = font.plainSubstrByWidth(req.displayLabel(), Math.max(80, (x1 - x0) - 68));
            g.text(font, label, x0 + 32, y0 + 8, 0xFFE8EEF8, false);
            drawSmallBtn(g, x1 - 28, y0 + 4, x1 - 6, y1 - 4, "✕", 0xFF7A2D36, mx, my);
        }

        @Override public boolean click(int x0, int y0, int x1, int y1, double mx, double my) {
            if (mx >= x1 - 28 && mx < x1 - 6) {
                GathererBot.get().removeAt(index);
                rebuildRows();
                return true;
            }
            return false;
        }
    }

    private static String shortDim(String dim) {
        if ("minecraft:overworld".equals(dim)) return "OW";
        if ("minecraft:the_nether".equals(dim)) return "Nether";
        if ("minecraft:the_end".equals(dim)) return "End";
        return dim;
    }
}

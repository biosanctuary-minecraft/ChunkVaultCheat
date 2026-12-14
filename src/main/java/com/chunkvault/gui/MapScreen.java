package com.chunkvault.gui;

import com.chunkvault.ChunkVaultClient;
import com.chunkvault.autopilot.BaseFinder;
import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.GhastAutopilot;
import com.chunkvault.autopilot.RoutePlanner;
import com.chunkvault.autopilot.SeedStructureLocator;
import com.chunkvault.autopilot.StructureTargetType;
import com.chunkvault.bot.BaseScanner;
import com.chunkvault.bot.GathererBot;
import com.chunkvault.Lang;
import com.chunkvault.save.ChunkBlockDiffTracker;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.save.MapPngExporter;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.AutoRecord;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import com.chunkvault.state.MapPinFilter;
import com.chunkvault.state.PreviewModeState;
import com.chunkvault.state.RecordingState;
import com.chunkvault.state.WaypointStore;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MapScreen extends Screen {

    private static final int TOP_BAR = 22;
    private static ItemStack shulkerIcon;
    private static final int BOTTOM_BAR = 18;
    private static final double MIN_SCALE = 0.125;
    private static final double MAX_SCALE = 16.0;
    private static final int RECT_BUDGET = 9000;
    private static final int FILTER_PANEL_W = 248;
    private static final int FILTER_PANEL_H = 180;
    private static final int WP_PANEL_H = 216;
    private static final int WP_ROW_H = 22;

    private static double lastScale = 1.0;
    private static boolean showPins = true;
    private static boolean followPlayer = false;

    private record PinGroup(ContainerDatabase.ContainerEntry top, int count, int sxDev, int syDev) {}

    private record CtxMenuItem(String id, String label, int accentColor) {}

    private static final int CTX_ITEM_H = 18;
    private static final int CTX_HEADER_H = 28;

    private final long openedAtMs = System.currentTimeMillis();

    private double centerX;
    private double centerZ;
    private double scale = lastScale;
    private double targetScale = lastScale;
    private long lastRenderNs;
    private boolean zoomHasPivot;
    private double zoomPivotX;
    private double zoomPivotY;
    private int frame;

    private double dev = 1.0;
    private int clipX0;
    private int clipY0;
    private int clipX1;
    private int clipY1;

    private int[] visCx = new int[512];
    private int[] visCz = new int[512];
    private int[][] visCol = new int[512][];
    private int visCount;

    private int btnX0;
    private int btnY0;
    private int btnX1;
    private int btnY1;
    private int newX0;
    private int newX1;
    private int expX0;
    private int expX1;
    private int dbX0;
    private int dbX1;
    private int areaX0;
    private int areaX1;
    private int setX0;
    private int setX1;
    private int baseBtnX0;
    private int baseBtnX1;
    private int botBtnX0;
    private int botBtnX1;
    private String toast;
    private long toastUntil;

    private boolean basePanelOpen;
    private boolean selectingBaseArea;
    private boolean draggingBaseArea;
    private int baseStartBx, baseStartBz, baseEndBx, baseEndBz;
    private int baseBarY0, baseBarY1;
    private int bbSelectX0, bbSelectX1;
    private int bbCoordsX0, bbCoordsX1;
    private int bbR50X0, bbR50X1;
    private int bbScanX0, bbScanX1;
    private int bbProtX0, bbProtX1;
    private int bbBotX0, bbBotX1;
    private int bbClearX0, bbClearX1;

    public MapScreen startBaseSelection() {
        this.basePanelOpen = true;
        this.selectingBaseArea = true;
        this.draggingBaseArea = false;
        this.areaPanelOpen = false;
        this.selectingArea = false;
        return this;
    }

    private int pinBtnX0;
    private int pinBtnY0;
    private int pinBtnX1;
    private int pinBtnY1;

    private int filterBtnX0;
    private int filterBtnY0;
    private int filterBtnX1;
    private int filterBtnY1;

    private int wpBtnX0;
    private int wpBtnY0;
    private int wpBtnX1;
    private int wpBtnY1;

    private int dimBtnX0;
    private int dimBtnY0;
    private int dimBtnX1;
    private int dimBtnY1;

    private int followBtnX0;
    private int followBtnY0;
    private int followBtnX1;
    private int followBtnY1;

    private int zoomOutBtnX0;
    private int zoomOutBtnY0;
    private int zoomOutBtnX1;
    private int zoomOutBtnY1;

    private int zoomInBtnX0;
    private int zoomInBtnY0;
    private int zoomInBtnX1;
    private int zoomInBtnY1;

    private boolean filterPanelOpen;
    private boolean wpPanelTab;
    private boolean wpShowAllDims;
    private int wpScroll;
    private String wpSearchQuery = "";
    private String highlightedWpId;
    private long highlightWpUntilMs;
    private EditBox filterSearchBox;
    private int fpX0;
    private int fpY0;
    private int fpX1;
    private int fpY1;
    private int fpTabFilterX0;
    private int fpTabFilterX1;
    private int fpTabWpX0;
    private int fpTabWpX1;
    private int fpTabY0;
    private int fpTabY1;
    private int wpAddX0;
    private int wpAddX1;
    private int wpDimX0;
    private int wpDimX1;
    private int wpCtrlY0;
    private int wpCtrlY1;
    private int wpListY0;
    private int wpListY1;
    private final List<WaypointStore.Waypoint> panelWaypoints = new ArrayList<>();
    private int fpResetX0;
    private int fpResetX1;
    private int fpResetY0;
    private int fpResetY1;
    private int fpStatusY0;
    private int fpStatusY1;
    private int fpTypesY0;
    private int fpShulkerAllX0;
    private int fpShulkerAllX1;
    private int fpShulkerNoneX0;
    private int fpShulkerNoneX1;
    private int fpShulkerBtnY0;
    private int fpShulkerBtnY1;
    private int fpSwatchesY0;
    private MapPinFilter.ShulkerColor hoveredColor;

    private int areaBarY0;
    private int areaBarY1;
    private int abCoordsX0;
    private int abCoordsX1;
    private int abRedrawX0;
    private int abRedrawX1;
    private int abClipX0;
    private int abClipX1;
    private int abTrimX0;
    private int abTrimX1;
    private int abHudX0;
    private int abHudX1;
    private int abAutoX0;
    private int abAutoX1;
    private int abPilotX0;
    private int abPilotX1;
    private int abHeatX0;
    private int abHeatX1;
    private int abPngX0;
    private int abPngX1;
    private boolean heatmapVisible;
    private int backSrvX0;
    private int backSrvX1;
    private int abClearX0;
    private int abClearX1;

    private boolean areaPanelOpen;
    private boolean selectingArea;
    private boolean draggingArea;
    private int areaStartCx;
    private int areaStartCz;
    private int areaEndCx;
    private int areaEndCz;
    private long trimConfirmUntil;

    private boolean draggingMap;
    private boolean dragged;
    private double dragStartX;
    private double dragStartY;

    private PinGroup hoveredPin;
    private WaypointStore.Waypoint hoveredWaypoint;
    private WaypointStore.Waypoint ctxWaypoint;
    private SeedStructureLocator.PredictedStructure hoveredStructure;
    private boolean hoveredStructureVisited;
    private int focusX;
    private int focusZ;
    private long focusUntil;

    private boolean ctxMenuOpen;
    private int ctxBlockX;
    private int ctxBlockZ;
    private int ctxMenuX0;
    private int ctxMenuY0;
    private int ctxMenuW;
    private int ctxMenuH;
    private final List<CtxMenuItem> ctxItems = new ArrayList<>();

    private int[] zoneX0 = new int[256];
    private int[] zoneX1 = new int[256];
    private int[] zoneZ = new int[256];
    private int zoneCount;
    private boolean[] zoneGrid = new boolean[0];
    private int zoneMinX;
    private int zoneMinZ;
    private int zoneSide;

    public MapScreen() {
        super(Lang.c("map.title"));
        recenterOnPlayer();
    }

    @Override
    protected void init() {
        super.init();
        filterSearchBox = new EditBox(this.font, 0, 0, FILTER_PANEL_W - 16, 15, Lang.c("map.filter.search"));
        filterSearchBox.setMaxLength(80);
        filterSearchBox.setValue(wpPanelTab ? wpSearchQuery : MapPinFilter.searchQuery());
        filterSearchBox.setHint(Lang.c("map.filter.search_hint"));
        filterSearchBox.setResponder(q -> {
            if (wpPanelTab) {
                wpSearchQuery = q;
                wpScroll = 0;
            } else {
                MapPinFilter.setSearchQuery(q);
            }
        });
        filterSearchBox.setVisible(filterPanelOpen && (ProjectMap.isOpen() || wpPanelTab));
        this.addWidget(filterSearchBox);
    }

    public boolean isTypingInSearch() {
        return filterSearchBox != null && filterSearchBox.isFocused() && filterSearchBox.canConsumeInput();
    }

    private void unfocusFilterSearch() {
        if (filterSearchBox != null) {
            filterSearchBox.setFocused(false);
        }
        if (this.getFocused() == filterSearchBox) {
            this.setFocused(null);
        }
    }

    private static ItemStack shulkerButtonIcon() {
        if (shulkerIcon == null) {
            shulkerIcon = new ItemStack(Items.SHULKER_BOX);
        }
        return shulkerIcon;
    }

    private void recenterOnPlayer() {
        var player = Minecraft.getInstance().player;
        if (player != null) {
            centerX = player.getX();
            centerZ = player.getZ();
        }
        zoomHasPivot = false;
    }

    private void zoomCenter(double factor) {
        targetScale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, targetScale * factor));
        lastScale = targetScale;
        zoomHasPivot = false;
    }

    public void focusOn(int x, int z) {
        followPlayer = false;
        centerX = x + 0.5;
        centerZ = z + 0.5;
        if (targetScale < 2.0) {
            targetScale = 2.0;
            lastScale = targetScale;
        }
        zoomHasPivot = false;
        focusX = x;
        focusZ = z;
        focusUntil = System.currentTimeMillis() + 3000;
        showPins = true;
    }

    void onAreaInputApplied() {
        selectingArea = false;
        draggingArea = false;
        areaPanelOpen = true;
        trimConfirmUntil = 0;
        if (AreaPlan.isActive()) {
            followPlayer = false;
            centerX = (AreaPlan.minCx() + AreaPlan.maxCx() + 1) * 8.0;
            centerZ = (AreaPlan.minCz() + AreaPlan.maxCz() + 1) * 8.0;
            showToast(Lang.s("area.set_toast", AreaPlan.totalChunks()));
        }
    }

    private int screenToChunkX(double mouseX) {
        double mapCX = this.width / 2.0;
        return ((int) Math.floor(centerX + (mouseX - mapCX) / scale)) >> 4;
    }

    private int screenToChunkZ(double mouseY) {
        double mapCY = TOP_BAR + (this.height - TOP_BAR - BOTTOM_BAR) / 2.0;
        return ((int) Math.floor(centerZ + (mouseY - mapCY) / scale)) >> 4;
    }

    private void updateFilterPanelBounds(boolean hasProject, boolean showDimBtn) {
        boolean visible = filterPanelOpen && (hasProject || wpPanelTab);
        if (!visible) {
            fpX0 = 0;
            fpY0 = 0;
            fpX1 = 0;
            fpY1 = 0;
            if (filterSearchBox != null) {
                filterSearchBox.setVisible(false);
            }
            return;
        }
        if (!hasProject) {
            wpPanelTab = true;
        }
        int panelH = wpPanelTab ? WP_PANEL_H : FILTER_PANEL_H;
        int anchorTop = (hasProject && showDimBtn) ? dimBtnY0 : wpBtnY0;
        fpX1 = this.width - 8;
        fpX0 = Math.max(8, fpX1 - FILTER_PANEL_W);
        fpY1 = anchorTop - 6;
        fpY0 = Math.max(TOP_BAR + 4, fpY1 - panelH);
        fpY1 = Math.min(this.height - BOTTOM_BAR - 4, fpY0 + panelH);
        if (filterSearchBox != null) {
            filterSearchBox.setVisible(true);
            filterSearchBox.setX(fpX0 + 8);
            filterSearchBox.setY(fpY0 + 24);
            filterSearchBox.setWidth((fpX1 - fpX0) - 16);
            filterSearchBox.setHeight(15);
            String expected = wpPanelTab ? wpSearchQuery : MapPinFilter.searchQuery();
            if (!filterSearchBox.isFocused() && !filterSearchBox.getValue().equals(expected)) {
                filterSearchBox.setValue(expected);
            }
        }
    }

    private void switchPanelTab(boolean toWaypoints) {
        wpPanelTab = toWaypoints;
        wpScroll = 0;
        if (filterSearchBox != null) {
            filterSearchBox.setValue(wpPanelTab ? wpSearchQuery : MapPinFilter.searchQuery());
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        frame++;

        Minecraft mc = Minecraft.getInstance();
        var player = mc.player;
        var level = mc.level;

        g.fill(0, 0, this.width, this.height, 0xFF0B0B0F);

        if (player == null || level == null) {
            g.centeredText(this.font, Lang.s("map.no_world"), this.width / 2, this.height / 2, 0xFFFFFFFF);
            return;
        }

        final int mapX0 = 0;
        final int mapY0 = TOP_BAR;
        final int mapX1 = this.width;
        final int mapY1 = this.height - BOTTOM_BAR;
        final int mapW = mapX1 - mapX0;
        final int mapH = mapY1 - mapY0;
        final double mapCX = mapX0 + mapW / 2.0;
        final double mapCY = mapY0 + mapH / 2.0;

        long nowNs = System.nanoTime();
        double dt = lastRenderNs == 0L ? 0.0 : Math.min(0.1, (nowNs - lastRenderNs) * 1.0e-9);
        lastRenderNs = nowNs;

        if (scale != targetScale && dt > 0.0) {
            double t = 1.0 - Math.exp(-11.5 * dt);
            double nextScale = Math.exp(Math.log(scale) + (Math.log(targetScale) - Math.log(scale)) * t);
            if (Math.abs(nextScale - targetScale) / targetScale < 0.001) {
                nextScale = targetScale;
            }
            if (!followPlayer && zoomHasPivot) {
                double blockX = centerX + (zoomPivotX - mapCX) / scale;
                double blockZ = centerZ + (zoomPivotY - mapCY) / scale;
                scale = nextScale;
                centerX = blockX - (zoomPivotX - mapCX) / scale;
                centerZ = blockZ - (zoomPivotY - mapCY) / scale;
            } else {
                scale = nextScale;
            }
        }

        var playerPos = player.getPosition(partialTick);
        double playerX = playerPos.x();
        double playerZ = playerPos.z();
        if (followPlayer && !draggingMap) {
            centerX = playerX;
            centerZ = playerZ;
        }

        String dimensionId = level.dimension().identifier().toString();
        boolean hasProject = ProjectMap.isOpen();
        if (!hasProject && filterPanelOpen && !wpPanelTab) {
            filterPanelOpen = false;
            unfocusFilterSearch();
        }
        boolean showAreaBar = hasProject && (selectingArea || (areaPanelOpen && AreaPlan.isActive()));
        boolean showBaseBar = selectingBaseArea || basePanelOpen;
        if (showBaseBar) {
            showAreaBar = false;
        }
        boolean showDimBtn = hasProject && areaPanelOpen && AreaPlan.isActive();

        pinBtnX1 = hasProject ? this.width - 8 : 0;
        pinBtnX0 = hasProject ? pinBtnX1 - 22 : 0;
        pinBtnY1 = hasProject ? this.height - BOTTOM_BAR - 8 : 0;
        pinBtnY0 = hasProject ? pinBtnY1 - 22 : 0;

        filterBtnX1 = hasProject ? pinBtnX0 - 6 : 0;
        filterBtnX0 = hasProject ? filterBtnX1 - 22 : 0;
        filterBtnY0 = pinBtnY0;
        filterBtnY1 = pinBtnY1;

        wpBtnX1 = hasProject ? filterBtnX0 - 6 : this.width - 8;
        wpBtnX0 = wpBtnX1 - 22;
        wpBtnY1 = this.height - BOTTOM_BAR - 8;
        wpBtnY0 = wpBtnY1 - 22;

        if (showDimBtn) {
            dimBtnX0 = pinBtnX0;
            dimBtnX1 = pinBtnX1;
            dimBtnY1 = pinBtnY0 - 6;
            dimBtnY0 = dimBtnY1 - 22;
        } else {
            dimBtnX0 = 0;
            dimBtnX1 = 0;
            dimBtnY0 = 0;
            dimBtnY1 = 0;
        }

        followBtnX0 = 8;
        followBtnX1 = followBtnX0 + 22;
        followBtnY1 = this.height - BOTTOM_BAR - 8;
        followBtnY0 = followBtnY1 - 22;

        zoomOutBtnX0 = 8;
        zoomOutBtnX1 = zoomOutBtnX0 + 22;
        zoomOutBtnY1 = followBtnY0 - 6;
        zoomOutBtnY0 = zoomOutBtnY1 - 22;

        zoomInBtnX0 = 8;
        zoomInBtnX1 = zoomInBtnX0 + 22;
        zoomInBtnY1 = zoomOutBtnY0 - 4;
        zoomInBtnY0 = zoomInBtnY1 - 22;

        updateFilterPanelBounds(hasProject, showDimBtn);

        boolean overPinBtn = hasProject && mouseX >= pinBtnX0 && mouseX < pinBtnX1
                && mouseY >= pinBtnY0 && mouseY < pinBtnY1;
        boolean overFilterBtn = hasProject && mouseX >= filterBtnX0 && mouseX < filterBtnX1
                && mouseY >= filterBtnY0 && mouseY < filterBtnY1;
        boolean overWpBtn = mouseX >= wpBtnX0 && mouseX < wpBtnX1
                && mouseY >= wpBtnY0 && mouseY < wpBtnY1;
        boolean overDimBtn = showDimBtn && mouseX >= dimBtnX0 && mouseX < dimBtnX1
                && mouseY >= dimBtnY0 && mouseY < dimBtnY1;
        boolean overFollowBtn = mouseX >= followBtnX0 && mouseX < followBtnX1
                && mouseY >= followBtnY0 && mouseY < followBtnY1;
        boolean overZoomOutBtn = mouseX >= zoomOutBtnX0 && mouseX < zoomOutBtnX1
                && mouseY >= zoomOutBtnY0 && mouseY < zoomOutBtnY1;
        boolean overZoomInBtn = mouseX >= zoomInBtnX0 && mouseX < zoomInBtnX1
                && mouseY >= zoomInBtnY0 && mouseY < zoomInBtnY1;
        boolean overFilterPanel = (hasProject || wpPanelTab) && filterPanelOpen
                && mouseX >= fpX0 && mouseX < fpX1 && mouseY >= fpY0 && mouseY < fpY1;
        boolean inAreaBar = showAreaBar && mouseY >= areaBarY0 && mouseY < areaBarY1;
        boolean inMap = mouseY >= mapY0 && mouseY < mapY1
                && !inAreaBar && !overPinBtn && !overFilterBtn && !overWpBtn && !overDimBtn
                && !overFollowBtn && !overZoomOutBtn && !overZoomInBtn && !overFilterPanel;

        dev = Math.max(1.0, (double) mc.getWindow().getWidth() / (double) this.width);
        clipX0 = (int) Math.round(mapX0 * dev);
        clipY0 = (int) Math.round(mapY0 * dev);
        clipX1 = (int) Math.round(mapX1 * dev);
        clipY1 = (int) Math.round(mapY1 * dev);

        double ppc = scale * 16.0;
        double ppcDev = ppc * dev;
        var manager = RecordingState.get().saveManager();

        boolean recording = RecordingState.get().isActive() && manager != null;
        if (!recording) {
            zoneCount = 0;
            zoneSide = 0;
        } else if (frame % 3 == 0 || zoneSide == 0) {
            updateZone(mc, level, player);
        }

        MapTextures.beginFrame(frame, dimensionId);
        boolean useTex = MapTextures.available();

        double halfW = (mapW / 2.0) / scale;
        double halfH = (mapH / 2.0) / scale;
        int minCx = (int) Math.floor((centerX - halfW) / 16.0);
        int maxCx = (int) Math.floor((centerX + halfW) / 16.0);
        int minCz = (int) Math.floor((centerZ - halfH) / 16.0);
        int maxCz = (int) Math.floor((centerZ + halfH) / 16.0);
        visCount = 0;

        if (!useTex && hasProject) {
            int rMinX = minCx >> 4;
            int rMaxX = maxCx >> 4;
            int rMinZ = minCz >> 4;
            int rMaxZ = maxCz >> 4;
            var regKeys = ProjectMap.regionKeys(dimensionId);
            for (int rz = rMinZ; rz <= rMaxZ; rz++) {
                int baseCz = rz << 4;
                for (int rx = rMinX; rx <= rMaxX; rx++) {
                    if (!regKeys.contains(MapCache.key(rx, rz))) {
                        continue;
                    }
                    ProjectMap.RegionTile tile = ProjectMap.getRegionTile(dimensionId, rx, rz, true);
                    if (tile == null) {
                        continue;
                    }
                    int baseCx = rx << 4;
                    for (int lz = 0; lz < 16; lz++) {
                        int cz = baseCz + lz;
                        if (cz < minCz || cz > maxCz) continue;
                        for (int lx = 0; lx < 16; lx++) {
                            int cx = baseCx + lx;
                            if (cx < minCx || cx > maxCx) continue;
                            int[] px = tile.getChunk(lx, lz);
                            if (px != null) {
                                addVisible(cx, cz, px);
                            }
                        }
                    }
                }
            }
        }

        g.enableScissor(mapX0, mapY0, mapX1, mapY1);
        float inv = (float) (1.0 / dev);
        g.pose().pushMatrix();
        g.pose().scale(inv, inv);

        if (hasProject && AreaPlan.isActive() && dimensionId.equals(AreaPlan.dimension())) {
            int abx0 = (int) Math.round((mapCX + (AreaPlan.minCx() * 16.0 - centerX) * scale) * dev);
            int abx1 = (int) Math.round((mapCX + ((AreaPlan.maxCx() + 1) * 16.0 - centerX) * scale) * dev);
            int aby0 = (int) Math.round((mapCY + (AreaPlan.minCz() * 16.0 - centerZ) * scale) * dev);
            int aby1 = (int) Math.round((mapCY + ((AreaPlan.maxCz() + 1) * 16.0 - centerZ) * scale) * dev);
            fillI(g, abx0, aby0, abx1, aby1, 0x2A18A8E0);
        }

        if (useTex && hasProject) {
            drawTerrainTextured(g, dimensionId, mapCX, mapCY, minCx, maxCx, minCz, maxCz);
        }

        for (int i = 0; i < visCount; i++) {
            int cx = visCx[i];
            int cz = visCz[i];
            int[] px = visCol[i];
            double sx = (mapCX + (cx * 16.0 - centerX) * scale) * dev;
            double sy = (mapCY + (cz * 16.0 - centerZ) * scale) * dev;
            int avg = MapCache.averageColor(px);
            if (avg != 0) {
                fillDev(g, sx, sy, sx + ppcDev, sy + ppcDev, avg);
            }
        }

        if (hasProject && AreaPlan.isActive() && dimensionId.equals(AreaPlan.dimension())) {
            drawPlannedAreaDev(g, player, mapCX, mapCY, minCx, maxCx, minCz, maxCz);
        }

        if (BaseAreaStore.state().showBaseOnMap) {
            drawBaseZonesDev(g, dimensionId, mapCX, mapCY);
            drawBaseObjectsDev(g, dimensionId, mapCX, mapCY);
        }

        if (selectingBaseArea && draggingBaseArea) {
            int bxMin = Math.min(baseStartBx, baseEndBx);
            int bxMax = Math.max(baseStartBx, baseEndBx);
            int bzMin = Math.min(baseStartBz, baseEndBz);
            int bzMax = Math.max(baseStartBz, baseEndBz);
            int px0 = (int) Math.round((mapCX + (bxMin - centerX) * scale) * dev);
            int px1 = (int) Math.round((mapCX + ((bxMax + 1) - centerX) * scale) * dev);
            int py0 = (int) Math.round((mapCY + (bzMin - centerZ) * scale) * dev);
            int py1 = (int) Math.round((mapCY + ((bzMax + 1) - centerZ) * scale) * dev);
            fillI(g, px0, py0, px1, py1, 0x3850E088);
            int t = Math.max(2, (int) Math.round(dev));
            fillI(g, px0, py0, px1, py0 + t, 0xFF50E088);
            fillI(g, px0, py1 - t, px1, py1, 0xFF50E088);
            fillI(g, px0, py0, px0 + t, py1, 0xFF50E088);
            fillI(g, px1 - t, py0, px1, py1, 0xFF50E088);
        }

        if (selectingArea && draggingArea) {
            int sx0 = Math.min(areaStartCx, areaEndCx);
            int sx1 = Math.max(areaStartCx, areaEndCx);
            int sz0 = Math.min(areaStartCz, areaEndCz);
            int sz1 = Math.max(areaStartCz, areaEndCz);
            int px0 = (int) Math.round((mapCX + (sx0 * 16.0 - centerX) * scale) * dev);
            int px1 = (int) Math.round((mapCX + ((sx1 + 1) * 16.0 - centerX) * scale) * dev);
            int py0 = (int) Math.round((mapCY + (sz0 * 16.0 - centerZ) * scale) * dev);
            int py1 = (int) Math.round((mapCY + ((sz1 + 1) * 16.0 - centerZ) * scale) * dev);
            fillI(g, px0, py0, px1, py1, 0x3838D8FF);
            int t = Math.max(2, (int) Math.round(dev));
            fillI(g, px0, py0, px1, py0 + t, 0xFF38D8FF);
            fillI(g, px0, py1 - t, px1, py1, 0xFF38D8FF);
            fillI(g, px0, py0, px0 + t, py1, 0xFF38D8FF);
            fillI(g, px1 - t, py0, px1, py1, 0xFF38D8FF);
        }

        if (recording && zoneCount > 0) {
            for (int i = 0; i < zoneCount; i++) {
                int x0 = (int) Math.round((mapCX + (zoneX0[i] * 16.0 - centerX) * scale) * dev);
                int x1 = (int) Math.round((mapCX + (zoneX1[i] * 16.0 - centerX) * scale) * dev);
                int y0 = (int) Math.round((mapCY + (zoneZ[i] * 16.0 - centerZ) * scale) * dev);
                int y1 = (int) Math.round((mapCY + ((zoneZ[i] + 1) * 16.0 - centerZ) * scale) * dev);
                fillI(g, x0, y0, x1, y1, 0x46FF1A1A);
            }
            if (zoneSide > 0) {
                int t = Math.max(2, (int) Math.round(dev));
                int borderColor = 0xEEFF4040;
                for (int iz = 0; iz < zoneSide; iz++) {
                    int cz = zoneMinZ + iz;
                    int y0 = (int) Math.round((mapCY + (cz * 16.0 - centerZ) * scale) * dev);
                    int y1 = (int) Math.round((mapCY + ((cz + 1) * 16.0 - centerZ) * scale) * dev);
                    int rowOff = iz * zoneSide;
                    for (int ix = 0; ix < zoneSide; ix++) {
                        if (!zoneGrid[rowOff + ix]) {
                            continue;
                        }
                        int cx = zoneMinX + ix;
                        int x0 = (int) Math.round((mapCX + (cx * 16.0 - centerX) * scale) * dev);
                        int x1 = (int) Math.round((mapCX + ((cx + 1) * 16.0 - centerX) * scale) * dev);
                        if (iz == 0 || !zoneGrid[rowOff - zoneSide + ix]) {
                            fillI(g, x0, y0, x1, y0 + t, borderColor);
                        }
                        if (iz == zoneSide - 1 || !zoneGrid[rowOff + zoneSide + ix]) {
                            fillI(g, x0, y1 - t, x1, y1, borderColor);
                        }
                        if (ix == 0 || !zoneGrid[rowOff + ix - 1]) {
                            fillI(g, x0, y0, x0 + t, y1, borderColor);
                        }
                        if (ix == zoneSide - 1 || !zoneGrid[rowOff + ix + 1]) {
                            fillI(g, x1 - t, y0, x1, y1, borderColor);
                        }
                    }
                }
            }
        }

        if (ppc >= 48) {
            for (int cx = minCx; cx <= maxCx + 1; cx++) {
                int x = (int) Math.round((mapCX + (cx * 16.0 - centerX) * scale) * dev);
                fillI(g, x, clipY0, x + 1, clipY1, 0x28FFFFFF);
            }
            for (int cz = minCz; cz <= maxCz + 1; cz++) {
                int y = (int) Math.round((mapCY + (cz * 16.0 - centerZ) * scale) * dev);
                fillI(g, clipX0, y, clipX1, y + 1, 0x28FFFFFF);
            }
        }

        if (inMap) {
            int hbx = (int) Math.floor(centerX + (mouseX - mapCX) / scale);
            int hbz = (int) Math.floor(centerZ + (mouseY - mapCY) / scale);
            double hx = (mapCX + ((hbx >> 4) * 16.0 - centerX) * scale) * dev;
            double hy = (mapCY + ((hbz >> 4) * 16.0 - centerZ) * scale) * dev;
            int x0 = (int) Math.round(hx);
            int y0 = (int) Math.round(hy);
            int x1 = (int) Math.round(hx + ppcDev);
            int y1 = (int) Math.round(hy + ppcDev);
            fillI(g, x0, y0, x1, y1, selectingArea ? 0x3538D8FF : 0x1EFFFFFF);
            int borderC = selectingArea ? 0xFF38D8FF : 0xB0FFFFFF;
            fillI(g, x0, y0, x1, y0 + 1, borderC);
            fillI(g, x0, y1 - 1, x1, y1, borderC);
            fillI(g, x0, y0, x0 + 1, y1, borderC);
            fillI(g, x1 - 1, y0, x1, y1, borderC);
        }

        double pcx = (mapCX + (playerX - centerX) * scale) * dev;
        double pcy = (mapCY + (playerZ - centerZ) * scale) * dev;
        double yaw = Math.toRadians(player.getViewYRot(partialTick));
        if (ChunkVaultSettings.get().highlightChunkChanges()) {
            drawChunkDiffOverlay(g, dimensionId, mapCX, mapCY, minCx, maxCx, minCz, maxCz, dev);
        }
        if (hasProject && heatmapVisible) {
            drawHeatmapOverlay(g, dimensionId, mapCX, mapCY, minCx, maxCx, minCz, maxCz, dev);
        }
        ElytraAutopilot elytra = ElytraAutopilot.get();
        boolean hideAreaRouteForGoto = elytra.isGotoMode() && elytra.isActive();
        if (hasProject && !hideAreaRouteForGoto && ChunkVaultSettings.get().autopilotShowRoute()
                && AreaPlan.isActive() && dimensionId.equals(AreaPlan.dimension())) {
            drawRouteOverlay(g, mapCX, mapCY, pcx, pcy, dev);
        }
        long now = System.currentTimeMillis();
        if (elytra.isGotoMode() && dimensionId.equals(elytra.gotoDimension())) {
            drawGotoOverlay(g, mapCX, mapCY, pcx, pcy, dev, elytra.gotoTarget(), elytra.isGotoLandOnArrival(), now);
        }
        if (elytra.isActive() && Level.NETHER.identifier().toString().equals(dimensionId)) {
            List<Vec3> netherPath = elytra.netherPathWaypoints();
            if (!netherPath.isEmpty()) {
                drawNetherPathOverlay(g, mapCX, mapCY, pcx, pcy, dev, netherPath);
            }
        }
        if (ctxMenuOpen) {
            int cxDev = (int) Math.round((mapCX + (ctxBlockX + 0.5 - centerX) * scale) * dev);
            int czDev = (int) Math.round((mapCY + (ctxBlockZ + 0.5 - centerZ) * scale) * dev);
            int arm = Math.max(4, (int) Math.round(5.0 * dev));
            int t = Math.max(1, (int) Math.round(dev));
            fillI(g, cxDev - arm, czDev - t / 2, cxDev + arm + 1, czDev + t / 2 + 1, 0xFF38D8FF);
            fillI(g, cxDev - t / 2, czDev - arm, cxDev + t / 2 + 1, czDev + arm + 1, 0xFF38D8FF);
        }
        hoveredStructure = null;
        hoveredStructureVisited = false;
        if (hasProject && ChunkVaultSettings.get().autopilotShowStructuresOnMap()
                && ChunkVaultSettings.get().autopilotStructureSeedSet()
                && ChunkVaultSettings.get().autopilotStructureType().requiredDimension().equals(dimensionId)) {
            drawPredictedStructures(g, dimensionId, mapCX, mapCY, minCx, maxCx, minCz, maxCz, mouseX, mouseY, inMap);
        }
        drawArrow(g, pcx, pcy, -Math.sin(yaw), Math.cos(yaw), 3.2 * dev + 5.0);

        hoveredPin = null;
        if (hasProject && showPins && !selectingArea) {
            drawContainerPins(g, dimensionId, mapCX, mapCY, minCx, maxCx, minCz, maxCz, mouseX, mouseY, inMap);
        }

        hoveredWaypoint = null;
        if (!selectingArea) {
            drawWaypointsDev(g, dimensionId, mapCX, mapCY, mouseX, mouseY, inMap);
        }

        if (focusUntil > now) {
            int fxDev = (int) Math.round((mapCX + (focusX + 0.5 - centerX) * scale) * dev);
            int fyDev = (int) Math.round((mapCY + (focusZ + 0.5 - centerZ) * scale) * dev);
            boolean pulse = ((now / 180) & 1) == 0;
            int ringR = (int) Math.round((pulse ? 9.0 : 7.0) * dev);
            int ringT = Math.max(2, (int) Math.round(2.0 * dev));
            int ringColor = pulse ? 0xFFFFFFFF : 0xFFFFD070;
            fillI(g, fxDev - ringR, fyDev - ringR, fxDev + ringR, fyDev - ringR + ringT, ringColor);
            fillI(g, fxDev - ringR, fyDev + ringR - ringT, fxDev + ringR, fyDev + ringR, ringColor);
            fillI(g, fxDev - ringR, fyDev - ringR, fxDev - ringR + ringT, fyDev + ringR, ringColor);
            fillI(g, fxDev + ringR - ringT, fyDev - ringR, fxDev + ringR, fyDev + ringR, ringColor);
        }

        g.pose().popMatrix();

        if (!selectingArea) {
            drawWaypointLabels(g, dimensionId, mapCX, mapCY);
        }
        if (BaseAreaStore.state().showBaseOnMap) {
            drawBaseZoneLabels(g, dimensionId, mapCX, mapCY);
        }
        if (selectingBaseArea && draggingBaseArea) {
            int wBlocks = Math.abs(baseEndBx - baseStartBx) + 1;
            int hBlocks = Math.abs(baseEndBz - baseStartBz) + 1;
            g.centeredText(this.font, Lang.s("base.drag_size", wBlocks, hBlocks),
                    this.width / 2, Math.max(TOP_BAR + 26, mouseY - 14), 0xFF50E088);
        }

        if (selectingArea && draggingArea) {
            int wChunks = Math.abs(areaEndCx - areaStartCx) + 1;
            int hChunks = Math.abs(areaEndCz - areaStartCz) + 1;
            String dimLabel = Lang.s("area.drag_size", wChunks, hChunks, wChunks * 16, hChunks * 16);
            int lw = this.font.width(dimLabel) + 12;
            int lx = Math.max(6, Math.min(this.width - lw - 6, mouseX + 12));
            int ly = Math.max(TOP_BAR + 26, Math.min(this.height - BOTTOM_BAR - 22, mouseY + 12));
            g.fill(lx - 1, ly - 1, lx + lw + 1, ly + 17, 0xFF38D8FF);
            g.fill(lx, ly, lx + lw, ly + 16, 0xF014161C);
            g.text(this.font, dimLabel, lx + 6, ly + 4, 0xFFFFFFFF, true);
        }

        g.disableScissor();

        drawZoomButtonIcon(g, zoomInBtnX0, zoomInBtnY0, zoomInBtnX1, zoomInBtnY1, true, overZoomInBtn, targetScale < MAX_SCALE);
        drawZoomButtonIcon(g, zoomOutBtnX0, zoomOutBtnY0, zoomOutBtnX1, zoomOutBtnY1, false, overZoomOutBtn, targetScale > MIN_SCALE);
        drawFollowToggleIcon(g, overFollowBtn);

        if (showDimBtn) {
            drawDimToggleIcon(g, overDimBtn);
        }
        drawWpToggleIcon(g, dimensionId, overWpBtn);
        if (hasProject) {
            drawFilterToggleIcon(g, overFilterBtn);
            drawPinToggleIcon(g, overPinBtn);
        }

        hoveredColor = null;
        if (filterPanelOpen && (hasProject || wpPanelTab)) {
            drawFilterPanel(g, mouseX, mouseY, partialTick, hasProject, dimensionId);
        }

        g.fill(0, 0, this.width, TOP_BAR, 0xFF1A1A22);
        g.fill(0, this.height - BOTTOM_BAR, this.width, this.height, 0xFF1A1A22);

        int x = 8;
        g.text(this.font, "ChunkVault", x, 7, 0xFFFFFFFF, true);
        x += this.font.width("ChunkVault") + 6;
        g.text(this.font, "—", x, 7, 0xFF808090, true);
        x += this.font.width("—") + 6;
        String projectLabel = hasProject ? ProjectMap.name() : Lang.s("map.no_project");
        g.text(this.font, projectLabel, x, 7, hasProject ? 0xFFFFD070 : 0xFF909090, true);
        x += this.font.width(projectLabel) + 12;

        btnY0 = 3;
        btnY1 = TOP_BAR - 3;

        newX0 = x;
        newX1 = drawTopButton(g, newX0, Lang.s("button.new_file"), 0xFF2E8B4E, 0xFF3FB365, mouseX, mouseY);
        expX0 = newX1 + 5;
        expX1 = drawTopButton(g, expX0, Lang.s("button.open"), 0xFFB8901A, 0xFFD9AE2C, mouseX, mouseY);
        int endX = expX1;

        boolean hoverDbBtn = false;
        if (hasProject) {
            boolean previewWorld = PreviewModeState.isInPreviewWorld();
            btnX0 = endX + 5;
            btnX1 = drawTopButton(g, btnX0, recording ? Lang.s("button.stop") : Lang.s("button.record"),
                    previewWorld ? 0xFF3A3E4A : (recording ? 0xFF7A2020 : 0xFFB03030),
                    previewWorld ? 0xFF4A4E5C : (recording ? 0xFF9E2C2C : 0xFFD84848), mouseX, mouseY);
            dbX0 = btnX1 + 5;
            dbX1 = dbX0 + 20;
            hoverDbBtn = mouseX >= dbX0 && mouseX < dbX1 && mouseY >= btnY0 && mouseY < btnY1;
            g.fill(dbX0, btnY0, dbX1, btnY1, 0xFFFFFFFF);
            g.fill(dbX0 + 1, btnY0 + 1, dbX1 - 1, btnY1 - 1, hoverDbBtn ? 0xFF6B468C : 0xFF4E3266);
            g.pose().pushMatrix();
            g.pose().translate(dbX0 + 4.0f, btnY0 + 2.0f);
            g.pose().scale(0.75f, 0.75f);
            g.item(shulkerButtonIcon(), 0, 0);
            g.pose().popMatrix();
            areaX0 = dbX1 + 5;
            boolean areaHighlighted = areaPanelOpen || selectingArea || AreaPlan.isActive();
            areaX1 = drawTopButton(g, areaX0, Lang.s("button.area"),
                    areaHighlighted ? 0xFF1F7A8C : 0xFF3A4B5C, areaHighlighted ? 0xFF2A9BB0 : 0xFF4E647A, mouseX, mouseY);
            endX = areaX1;
        } else {
            btnX0 = 0;
            btnX1 = 0;
            dbX0 = 0;
            dbX1 = 0;
            areaX0 = 0;
            areaX1 = 0;
        }

        setX0 = endX + 5;
        setX1 = drawTopButton(g, setX0, Lang.s("button.settings"), 0xFF4E5F82, 0xFF6B7FA8, mouseX, mouseY);

        baseBtnX0 = setX1 + 5;
        boolean baseHighlighted = basePanelOpen || selectingBaseArea || !BaseAreaStore.zonesForDimension(dimensionId).isEmpty();
        baseBtnX1 = drawTopButton(g, baseBtnX0, Lang.s("button.base"),
                baseHighlighted ? 0xFF1F7A4D : 0xFF3A4B5C,
                baseHighlighted ? 0xFF2AA367 : 0xFF4E647A, mouseX, mouseY);

        botBtnX0 = baseBtnX1 + 5;
        boolean botActive = GathererBot.get().isActive();
        botBtnX1 = drawTopButton(g, botBtnX0, Lang.s("button.bot"),
                botActive ? 0xFF5A3D82 : 0xFF444F68,
                botActive ? 0xFF7B4FD6 : 0xFF5A6888, mouseX, mouseY);

        if (PreviewModeState.isInPreviewWorld() && PreviewModeState.canReturnToServer()) {
            backSrvX0 = botBtnX1 + 5;
            backSrvX1 = drawTopButton(g, backSrvX0, Lang.s("button.back_server"), 0xFF2B6B8A, 0xFF3B8EB5, mouseX, mouseY);
        } else {
            backSrvX0 = 0;
            backSrvX1 = 0;
        }
        int rightTopBtnX1 = backSrvX1 > backSrvX0 ? backSrvX1 : botBtnX1;

        String status;
        int statusColor;
        if (recording) {
            status = Lang.s("map.status.recording", manager.chunksSaved(), manager.entitiesSeen());
            statusColor = 0xFFFF7070;
            if (this.width - this.font.width(status) - 8 <= rightTopBtnX1 + 8) {
                status = "● " + manager.chunksSaved() + " / " + manager.entitiesSeen();
            }
        } else if (hasProject) {
            status = Lang.s("map.status.idle");
            statusColor = 0xFF909090;
        } else {
            status = "";
            statusColor = 0;
        }
        int statusX = this.width - this.font.width(status) - 8;
        if (!status.isEmpty() && statusX > rightTopBtnX1 + 6) {
            g.text(this.font, status, statusX, 7, statusColor, true);
        }

        if (showAreaBar) {
            drawAreaBar(g, player, mouseX, mouseY, now);
        } else {
            areaBarY0 = 0;
            areaBarY1 = 0;
        }
        if (showBaseBar) {
            drawBaseBar(g, dimensionId, mouseX, mouseY);
        } else {
            baseBarY0 = 0;
            baseBarY1 = 0;
        }

        if (!hasProject) {
            g.centeredText(this.font, Lang.s("map.hint_no_project"),
                    this.width / 2, this.height / 2 - 4, 0xFF808090);
        } else if (ProjectMap.isLoading()) {
            String loadText = ProjectMap.loadingStatusText();
            int pct = ProjectMap.loadingPercent();
            int bw = Math.max(180, this.font.width(loadText) + 24);
            int bh = pct >= 0 ? 32 : 20;
            int bx0 = (this.width - bw) / 2;
            int by0 = (showAreaBar ? areaBarY1 : TOP_BAR) + 10;
            g.fill(bx0 - 1, by0 - 1, bx0 + bw + 1, by0 + bh + 1, 0xFF38D8FF);
            g.fill(bx0, by0, bx0 + bw, by0 + bh, 0xEA121620);
            g.centeredText(this.font, loadText, this.width / 2, by0 + 6, 0xFFFFFFFF);
            if (pct >= 0) {
                int barX0 = bx0 + 10;
                int barX1 = bx0 + bw - 10;
                int barY0 = by0 + 20;
                int barY1 = by0 + 25;
                g.fill(barX0, barY0, barX1, barY1, 0xFF1F2636);
                int fillW = (int) Math.round((barX1 - barX0) * (Math.max(0, Math.min(100, pct)) / 100.0));
                if (fillW > 0) {
                    g.fill(barX0, barY0, barX0 + fillW, barY1, 0xFF38D8FF);
                }
            }
        }

        String info = Lang.s("map.you", (int) Math.floor(player.getX()),
                (int) Math.floor(player.getY()), (int) Math.floor(player.getZ())) + "  |";
        if (inMap) {
            int bx = (int) Math.floor(centerX + (mouseX - mapCX) / scale);
            int bz = (int) Math.floor(centerZ + (mouseY - mapCY) / scale);
            info += "  " + Lang.s("map.cursor", bx, bz, bx >> 4, bz >> 4) + "  |";
        }
        g.text(this.font, info, 8, this.height - BOTTOM_BAR + 5, 0xFFFFFFFF, true);
        g.text(this.font, dimensionId, this.width - this.font.width(dimensionId) - 8,
                this.height - BOTTOM_BAR + 5, 0xFFCCCCCC, true);

        if (toast != null && now < toastUntil) {
            int toastY = showAreaBar ? areaBarY1 + 6 : TOP_BAR + 6;
            int tw = this.font.width(toast) + 16;
            int tx0 = (this.width - tw) / 2;
            g.fill(tx0, toastY, tx0 + tw, toastY + 18, 0xE0101015);
            g.text(this.font, toast, tx0 + 8, toastY + 5, 0xFF70FF90, true);
        }

        if (hoverDbBtn) {
            drawSimpleTooltip(g, List.of(Lang.s("db.title_short")), List.of(0xFFFFFFFF), mouseX, mouseY);
        } else if (overZoomInBtn) {
            drawSimpleTooltip(g, List.of(Lang.s("map.zoom_in_tip")), List.of(0xFFFFFFFF), mouseX, mouseY);
        } else if (overZoomOutBtn) {
            drawSimpleTooltip(g, List.of(Lang.s("map.zoom_out_tip")), List.of(0xFFFFFFFF), mouseX, mouseY);
        } else if (overFollowBtn) {
            String tip = Lang.s("map.follow_tip", followPlayer ? Lang.s("common.on") : Lang.s("common.off"));
            drawSimpleTooltip(g, List.of(tip), List.of(followPlayer ? 0xFF38D8FF : 0xFFFFFFFF), mouseX, mouseY);
        } else if (overDimBtn) {
            String tip = Lang.s("map.dim_toggle_tip",
                    AreaPlan.isDimOutside() ? Lang.s("common.on") : Lang.s("common.off"));
            drawSimpleTooltip(g, List.of(tip), List.of(0xFFFFFFFF), mouseX, mouseY);
        } else if (overWpBtn) {
            int dimWpCount = WaypointStore.forDimension(dimensionId).size();
            drawSimpleTooltip(g, List.of(Lang.s("map.wp.btn_tip") + " (" + dimWpCount + ")"), List.of(0xFFFFFFFF), mouseX, mouseY);
        } else if (overFilterBtn) {
            String tip = Lang.s("map.filter_btn_tip");
            if (MapPinFilter.isRestricting()) {
                drawSimpleTooltip(g, List.of(tip, Lang.s("map.filter_active_tip")),
                        List.of(0xFFFFFFFF, 0xFFFFD040), mouseX, mouseY);
            } else {
                drawSimpleTooltip(g, List.of(tip), List.of(0xFFFFFFFF), mouseX, mouseY);
            }
        } else if (overPinBtn) {
            String l1 = Lang.s("map.pins_toggle_tip", showPins ? Lang.s("common.on") : Lang.s("common.off"));
            String l2 = Lang.s("map.pins_unopened_tip",
                    ContainerDatabase.showUnopened() ? Lang.s("common.on") : Lang.s("common.off"));
            drawSimpleTooltip(g, List.of(l1, l2), List.of(0xFFFFFFFF, 0xFF9AA0B0), mouseX, mouseY);
        } else if (hoveredColor != null) {
            drawSimpleTooltip(g,
                    List.of(Lang.s(hoveredColor.langKey()), Lang.s("map.filter.color_hint")),
                    List.of(0xFFFFFFFF, 0xFF9AA0B0), mouseX, mouseY);
        } else if (hoveredWaypoint != null) {
            int dist = (int) Math.round(Math.hypot(hoveredWaypoint.x() + 0.5 - playerX, hoveredWaypoint.z() + 0.5 - playerZ));
            String coordsLine = "X:" + hoveredWaypoint.x() + "  Y:" + hoveredWaypoint.y() + "  Z:" + hoveredWaypoint.z()
                    + "  •  " + formatShortDist(dist);
            drawSimpleTooltip(g,
                    List.of(hoveredWaypoint.name(), coordsLine, Lang.s("wp.tip_hint")),
                    List.of(hoveredWaypoint.color(), 0xFFCCCCCC, 0xFF70FF90), mouseX, mouseY);
        } else if (hoveredPin != null) {
            drawPinTooltip(g, hoveredPin, mouseX, mouseY);
        } else if (hoveredStructure != null) {
            String title = Lang.s(hoveredStructure.type().tooltipKey(hoveredStructure.hasShip()));
            String stLabel = Lang.s(hoveredStructureVisited ? "autopilot.struct.visited" : "autopilot.struct.unvisited");
            String coordsLine = "X:" + hoveredStructure.blockX() + "  Z:" + hoveredStructure.blockZ() + "  •  " + stLabel;
            int titleCol = hoveredStructureVisited ? 0xFF70E090 : 0xFFFF77FF;
            int subCol = hoveredStructureVisited ? 0xFF9AA0B0 : 0xFFFFD070;
            drawSimpleTooltip(g, List.of(title, coordsLine), List.of(titleCol, subCol), mouseX, mouseY);
        } else if (!ctxMenuOpen && inMap && !draggingArea) {
            int bx = (int) Math.floor(centerX + (mouseX - mapCX) / scale);
            int bz = (int) Math.floor(centerZ + (mouseY - mapCY) / scale);
            int dist = (int) Math.round(Math.hypot(bx + 0.5 - playerX, bz + 0.5 - playerZ));
            drawCursorCoordBadge(g, mouseX, mouseY, bx, bz, dist);
        }

        if (ctxMenuOpen) {
            drawContextMenu(g, mouseX, mouseY, playerX, playerZ);
        }
    }

    private void drawWaypointsDev(GuiGraphicsExtractor g, String dimensionId,
                                  double mapCX, double mapCY, int mouseX, int mouseY, boolean inMap) {
        List<WaypointStore.Waypoint> wps = WaypointStore.forDimension(dimensionId);
        if (wps.isEmpty()) {
            return;
        }
        int r = Math.max(4, (int) Math.round(5.0 * dev));
        int borderW = Math.max(1, (int) Math.round(1.5 * dev));
        int hitR = Math.max(r + borderW + 3, (int) Math.round(7.5 * dev));
        int pad = r + borderW + 6;
        double mxDev = mouseX * dev;
        double myDev = mouseY * dev;
        WaypointStore.Waypoint best = null;
        double bestDistSq = Double.MAX_VALUE;
        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < wps.size(); i++) {
            WaypointStore.Waypoint wp = wps.get(i);
            boolean highlighted = wp.id().equals(highlightedWpId) && nowMs < highlightWpUntilMs;
            if (!wp.visible() && !highlighted) {
                continue;
            }
            int sx = (int) Math.round((mapCX + (wp.x() + 0.5 - centerX) * scale) * dev);
            int sy = (int) Math.round((mapCY + (wp.z() + 0.5 - centerZ) * scale) * dev);
            if (sx < clipX0 - pad || sx > clipX1 + pad || sy < clipY0 - pad || sy > clipY1 + pad) {
                continue;
            }
            if (inMap && Math.abs(mxDev - sx) <= hitR && Math.abs(myDev - sy) <= hitR) {
                double dx = mxDev - sx;
                double dy = myDev - sy;
                double d2 = dx * dx + dy * dy;
                if (d2 < bestDistSq) {
                    bestDistSq = d2;
                    best = wp;
                }
            }
            if (highlighted) {
                boolean pulse = ((nowMs / 200L) & 1L) == 0;
                int ringCol = pulse ? 0xFFFFFFFF : 0xFF38D8FF;
                int hr = r + Math.max(4, (int) Math.round(5.0 * dev));
                int hw = Math.max(1, (int) Math.round(1.5 * dev));
                fillI(g, sx - hr, sy - hr, sx + hr, sy - hr + hw, ringCol);
                fillI(g, sx - hr, sy + hr - hw, sx + hr, sy + hr, ringCol);
                fillI(g, sx - hr, sy - hr, sx - hr + hw, sy + hr, ringCol);
                fillI(g, sx + hr - hw, sy - hr, sx + hr, sy + hr, ringCol);
            }
            drawDiamondDev(g, sx, sy, r, borderW, 0xFF0A0C12, wp.color());
            int dotR = Math.max(1, (int) Math.round(dev));
            fillI(g, sx - dotR, sy - dotR, sx + dotR + 1, sy + dotR + 1, 0xFFFFFFFF);
        }
        if (best != null) {
            int sx = (int) Math.round((mapCX + (best.x() + 0.5 - centerX) * scale) * dev);
            int sy = (int) Math.round((mapCY + (best.z() + 0.5 - centerZ) * scale) * dev);
            drawDiamondDev(g, sx, sy, r + 1, borderW, 0xFFFFFFFF, best.color());
            hoveredWaypoint = best;
        }
    }

    private void drawWaypointLabels(GuiGraphicsExtractor g, String dimensionId, double mapCX, double mapCY) {
        List<WaypointStore.Waypoint> wps = WaypointStore.forDimension(dimensionId);
        if (wps.isEmpty()) {
            return;
        }
        for (int i = 0; i < wps.size(); i++) {
            WaypointStore.Waypoint wp = wps.get(i);
            if (!wp.visible()) {
                continue;
            }
            int sx = (int) Math.round(mapCX + (wp.x() + 0.5 - centerX) * scale);
            int sy = (int) Math.round(mapCY + (wp.z() + 0.5 - centerZ) * scale);
            if (sx < -60 || sx > this.width + 60 || sy < TOP_BAR - 20 || sy > this.height - BOTTOM_BAR + 20) {
                continue;
            }
            String lbl = wp.name();
            int tw = this.font.width(lbl);
            int lx = sx - tw / 2;
            int ly = sy + 8;
            g.fill(lx - 3, ly - 1, lx + tw + 3, ly + 9, 0xB80B0D14);
            g.text(this.font, lbl, lx, ly, wp.color(), true);
        }
    }

    private void drawGotoOverlay(GuiGraphicsExtractor g, double mapCX, double mapCY,
                                 double pcx, double pcy, double dev,
                                 BlockPos target, boolean land, long now) {
        if (target == null) {
            return;
        }
        double gx = (mapCX + (target.getX() + 0.5 - centerX) * scale) * dev;
        double gy = (mapCY + (target.getZ() + 0.5 - centerZ) * scale) * dev;
        int lineW = Math.max(2, (int) Math.round(1.5 * dev));
        int lineCol = land ? 0xCCF0B840 : 0xCC38D8FF;
        drawDevLine(g, pcx, pcy, gx, gy, lineW, lineCol);

        int ix = (int) Math.round(gx);
        int iy = (int) Math.round(gy);
        boolean pulse = ((now / 260) & 1) == 0;
        int r = Math.max(4, (int) Math.round((pulse ? 6.0 : 5.0) * dev));
        int borderW = Math.max(1, (int) Math.round(1.5 * dev));
        int fillCol = land ? 0xFFFFC040 : 0xFF38D8FF;
        drawDiamondDev(g, ix, iy, r, borderW, 0xFFFFFFFF, fillCol);
        int dotR = Math.max(1, (int) Math.round(dev));
        fillI(g, ix - dotR, iy - dotR, ix + dotR + 1, iy + dotR + 1, 0xFF0B0E16);
    }

    private void drawCursorCoordBadge(GuiGraphicsExtractor g, int mouseX, int mouseY, int bx, int bz, int dist) {
        String coordsPart = "X: " + bx + "  Z: " + bz;
        String distPart = "  •  " + formatShortDist(dist);
        int wCoords = this.font.width(coordsPart);
        int wTotal = wCoords + this.font.width(distPart);
        int padX = 6;
        int badgeW = wTotal + padX * 2;
        int badgeH = 14;

        int x0 = Math.max(6, Math.min(this.width - badgeW - 6, mouseX - badgeW / 2));
        int y0 = mouseY - badgeH - 10;
        if (y0 < TOP_BAR + 4) {
            y0 = mouseY + 14;
        }
        y0 = Math.max(TOP_BAR + 4, Math.min(this.height - BOTTOM_BAR - badgeH - 4, y0));

        g.fill(x0 - 1, y0 - 1, x0 + badgeW + 1, y0 + badgeH + 1, 0xAA38D8FF);
        g.fill(x0, y0, x0 + badgeW, y0 + badgeH, 0xDC10141E);
        g.text(this.font, coordsPart, x0 + padX, y0 + 3, 0xFFFFFFFF, true);
        g.text(this.font, distPart, x0 + padX + wCoords, y0 + 3, 0xFF38D8FF, true);
    }

    private void openContextMenu(double mx, double my) {
        unfocusFilterSearch();
        ctxWaypoint = null;
        if (hoveredWaypoint != null) {
            ctxWaypoint = hoveredWaypoint;
            ctxBlockX = hoveredWaypoint.x();
            ctxBlockZ = hoveredWaypoint.z();
        } else if (hoveredPin != null) {
            ctxBlockX = hoveredPin.top().x();
            ctxBlockZ = hoveredPin.top().z();
        } else if (hoveredStructure != null) {
            ctxBlockX = hoveredStructure.blockX();
            ctxBlockZ = hoveredStructure.blockZ();
        } else {
            double mapCX = this.width / 2.0;
            double mapCY = TOP_BAR + (this.height - TOP_BAR - BOTTOM_BAR) / 2.0;
            ctxBlockX = (int) Math.floor(centerX + (mx - mapCX) / scale);
            ctxBlockZ = (int) Math.floor(centerZ + (my - mapCY) / scale);
        }

        ctxItems.clear();
        ctxItems.add(new CtxMenuItem("fly_land", Lang.s("map.ctx.fly_land"), 0xFFFFD070));
        ctxItems.add(new CtxMenuItem("fly", Lang.s("map.ctx.fly_hover"), 0xFF38D8FF));
        if (ctxWaypoint != null) {
            ctxItems.add(new CtxMenuItem("edit_wp", Lang.s("map.ctx.edit_waypoint"), ctxWaypoint.color()));
            ctxItems.add(new CtxMenuItem("delete_wp", Lang.s("map.ctx.delete_waypoint"), 0xFFFF6060));
        } else {
            ctxItems.add(new CtxMenuItem("add_wp", Lang.s("map.ctx.add_waypoint"), 0xFF55FFAA));
        }
        ctxItems.add(new CtxMenuItem("base_r64", Lang.s("map.ctx.base_here"), 0xFF50E088));
        ctxItems.add(new CtxMenuItem("forest_here", Lang.s("map.ctx.forest_here"), 0xFF70FF90));
        ctxItems.add(new CtxMenuItem("copy", Lang.s("map.ctx.copy_coords"), 0xFF9AA8C0));
        ctxItems.add(new CtxMenuItem("center", Lang.s("map.ctx.center_player"), 0xFF70FF90));
        if (ElytraAutopilot.get().isActive() || GhastAutopilot.get().isActive()) {
            ctxItems.add(new CtxMenuItem("stop", Lang.s("map.ctx.stop_flight"), 0xFFFF6060));
        }

        String headerTitle = "X: " + ctxBlockX + "  Z: " + ctxBlockZ;
        var player = Minecraft.getInstance().player;
        int dist = player != null
                ? (int) Math.round(Math.hypot(ctxBlockX + 0.5 - player.getX(), ctxBlockZ + 0.5 - player.getZ()))
                : 0;
        String headerSub = Lang.s("map.ctx.chunk_dist", ctxBlockX >> 4, ctxBlockZ >> 4, formatShortDist(dist));
        int maxW = Math.max(this.font.width(headerTitle) + 14, this.font.width(headerSub) + 14);
        for (CtxMenuItem item : ctxItems) {
            maxW = Math.max(maxW, this.font.width(item.label()) + 24);
        }
        ctxMenuW = Math.max(158, maxW);
        ctxMenuH = CTX_HEADER_H + ctxItems.size() * CTX_ITEM_H + 4;

        int x0 = (int) Math.round(mx) + 2;
        if (x0 + ctxMenuW > this.width - 6) {
            x0 = (int) Math.round(mx) - ctxMenuW - 2;
        }
        int y0 = (int) Math.round(my) + 2;
        if (y0 + ctxMenuH > this.height - BOTTOM_BAR - 4) {
            y0 = (int) Math.round(my) - ctxMenuH - 2;
        }
        ctxMenuX0 = Math.max(6, Math.min(this.width - ctxMenuW - 6, x0));
        ctxMenuY0 = Math.max(TOP_BAR + 4, Math.min(this.height - BOTTOM_BAR - ctxMenuH - 4, y0));
        ctxMenuOpen = true;
    }

    private void drawContextMenu(GuiGraphicsExtractor g, int mouseX, int mouseY, double playerX, double playerZ) {
        int x0 = ctxMenuX0;
        int y0 = ctxMenuY0;
        int w = ctxMenuW;
        int h = ctxMenuH;

        g.fill(x0 + 3, y0 + 3, x0 + w + 3, y0 + h + 3, 0x70000000);
        g.fill(x0 - 1, y0 - 1, x0 + w + 1, y0 + h + 1, 0xFF38D8FF);
        g.fill(x0, y0, x0 + w, y0 + h, 0xF4121620);
        g.fill(x0, y0, x0 + w, y0 + CTX_HEADER_H, 0xFF1A202E);
        g.fill(x0, y0 + CTX_HEADER_H, x0 + w, y0 + CTX_HEADER_H + 1, 0xFF2D3548);

        String headerTitle = "X: " + ctxBlockX + "  Z: " + ctxBlockZ;
        int dist = (int) Math.round(Math.hypot(ctxBlockX + 0.5 - playerX, ctxBlockZ + 0.5 - playerZ));
        String headerSub = Lang.s("map.ctx.chunk_dist", ctxBlockX >> 4, ctxBlockZ >> 4, formatShortDist(dist));
        g.text(this.font, headerTitle, x0 + 7, y0 + 4, 0xFF38D8FF, true);
        g.text(this.font, headerSub, x0 + 7, y0 + 15, 0xFF9AA0B0, false);

        for (int i = 0; i < ctxItems.size(); i++) {
            CtxMenuItem item = ctxItems.get(i);
            int ry0 = y0 + CTX_HEADER_H + 2 + i * CTX_ITEM_H;
            int ry1 = ry0 + CTX_ITEM_H;
            boolean hov = mouseX >= x0 + 1 && mouseX < x0 + w - 1 && mouseY >= ry0 && mouseY < ry1;
            if (hov) {
                g.fill(x0 + 1, ry0, x0 + w - 1, ry1, 0xFF253046);
                g.fill(x0 + 1, ry0, x0 + 3, ry1, item.accentColor());
            }
            g.fill(x0 + 7, ry0 + 7, x0 + 11, ry0 + 11, item.accentColor());
            g.text(this.font, item.label(), x0 + 16, ry0 + 5, hov ? 0xFFFFFFFF : 0xFFD8DEE9, hov);
        }
    }

    private static String formatShortDist(int meters) {
        if (meters < 1000) {
            return Lang.s("hud.dist_m", meters);
        }
        return Lang.s("hud.dist_km", String.format(Locale.ROOT, "%.1f", meters / 1000.0));
    }

    private void drawZoomButtonIcon(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1,
                                    boolean plus, boolean hover, boolean enabled) {
        int border = hover && enabled ? 0xFFFFFFFF : 0xFF3A3A48;
        int bg = hover && enabled ? 0xF0262A34 : 0xE014161C;
        g.fill(x0 - 1, y0 - 1, x1 + 1, y1 + 1, border);
        g.fill(x0, y0, x1, y1, bg);

        int cx = (x0 + x1) / 2;
        int cy = (y0 + y1) / 2;
        int col = enabled ? 0xFFFFFFFF : 0xFF555B6A;
        g.fill(cx - 5, cy - 1, cx + 5, cy + 1, col);
        if (plus) {
            g.fill(cx - 1, cy - 5, cx + 1, cy + 5, col);
        }
    }

    private void drawFollowToggleIcon(GuiGraphicsExtractor g, boolean hover) {
        int border = followPlayer ? 0xFF38D8FF : hover ? 0xFFFFFFFF : 0xFF3A3A48;
        int bg = followPlayer ? 0xF01C2836 : hover ? 0xF0262A34 : 0xE014161C;
        g.fill(followBtnX0 - 1, followBtnY0 - 1, followBtnX1 + 1, followBtnY1 + 1, border);
        g.fill(followBtnX0, followBtnY0, followBtnX1, followBtnY1, bg);

        int cx = (followBtnX0 + followBtnX1) / 2;
        int cy = (followBtnY0 + followBtnY1) / 2;
        int col = followPlayer ? 0xFF38D8FF : hover ? 0xFFFFFFFF : 0xFF9AA0B0;

        g.fill(cx - 4, cy - 5, cx + 4, cy - 4, col);
        g.fill(cx - 4, cy + 4, cx + 4, cy + 5, col);
        g.fill(cx - 5, cy - 4, cx - 4, cy + 4, col);
        g.fill(cx + 4, cy - 4, cx + 5, cy + 4, col);

        g.fill(cx - 1, cy - 7, cx + 1, cy - 5, col);
        g.fill(cx - 1, cy + 5, cx + 1, cy + 7, col);
        g.fill(cx - 7, cy - 1, cx - 5, cy + 1, col);
        g.fill(cx + 5, cy - 1, cx + 7, cy + 1, col);

        g.fill(cx - 2, cy - 2, cx + 2, cy + 2, followPlayer ? 0xFFFFFFFF : col);
    }

    private void drawFilterToggleIcon(GuiGraphicsExtractor g, boolean hover) {
        boolean active = filterPanelOpen && !wpPanelTab;
        int border = active ? 0xFF38D8FF : hover ? 0xFFFFFFFF : 0xFF3A3A48;
        int bg = active ? 0xF01C2836 : hover ? 0xF0262A34 : 0xE014161C;
        g.fill(filterBtnX0 - 1, filterBtnY0 - 1, filterBtnX1 + 1, filterBtnY1 + 1, border);
        g.fill(filterBtnX0, filterBtnY0, filterBtnX1, filterBtnY1, bg);

        int cx = (filterBtnX0 + filterBtnX1) / 2;
        int cy = (filterBtnY0 + filterBtnY1) / 2;
        int col = active ? 0xFF38D8FF : 0xFFFFFFFF;

        g.fill(cx - 6, cy - 5, cx + 6, cy - 3, col);
        g.fill(cx - 4, cy - 3, cx + 4, cy - 1, col);
        g.fill(cx - 2, cy - 1, cx + 2, cy + 1, col);
        g.fill(cx - 1, cy + 1, cx + 1, cy + 5, col);
        g.fill(cx, cy + 5, cx + 1, cy + 6, col);

        if (MapPinFilter.isRestricting()) {
            g.fill(filterBtnX1 - 6, filterBtnY0 + 2, filterBtnX1 - 2, filterBtnY0 + 6, 0xFFFFD040);
        }
    }

    private void drawWpToggleIcon(GuiGraphicsExtractor g, String dimensionId, boolean hover) {
        boolean active = filterPanelOpen && wpPanelTab;
        int border = active ? 0xFF38D8FF : hover ? 0xFFFFFFFF : 0xFF3A3A48;
        int bg = active ? 0xF01C2836 : hover ? 0xF0262A34 : 0xE014161C;
        g.fill(wpBtnX0 - 1, wpBtnY0 - 1, wpBtnX1 + 1, wpBtnY1 + 1, border);
        g.fill(wpBtnX0, wpBtnY0, wpBtnX1, wpBtnY1, bg);

        int cx = (wpBtnX0 + wpBtnX1) / 2;
        int cy = (wpBtnY0 + wpBtnY1) / 2;
        int col = active ? 0xFF38D8FF : 0xFFFFFFFF;
        // White Xaero-style diamond pin icon
        int r = 5;
        for (int dy = -r; dy <= r; dy++) {
            int span = r - Math.abs(dy);
            g.fill(cx - span, cy + dy, cx + span + 1, cy + dy + 1, col);
        }
        g.fill(cx - 1, cy - 1, cx + 2, cy + 2, 0xFF14161C);

        int dimCount = WaypointStore.forDimension(dimensionId).size();
        if (dimCount > 0) {
            g.fill(wpBtnX1 - 5, wpBtnY0 + 2, wpBtnX1 - 2, wpBtnY0 + 5, 0xFF55FFAA);
        }
    }

    private void drawFilterPanel(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick,
                                 boolean hasProject, String dimensionId) {
        g.fill(fpX0 - 1, fpY0 - 1, fpX1 + 1, fpY1 + 1, 0xFF3A3A48);
        g.fill(fpX0, fpY0, fpX1, fpY1, 0xF214161C);

        int innerX0 = fpX0 + 8;
        int innerX1 = fpX1 - 8;
        int innerW = innerX1 - innerX0;

        int dimWpCount = WaypointStore.forDimension(dimensionId).size();
        fpTabY0 = fpY0 + 4;
        fpTabY1 = fpY0 + 20;

        if (hasProject) {
            String filterLbl = Lang.s("map.panel.tab_filter");
            String wpLbl = Lang.s("map.panel.tab_waypoints", dimWpCount);
            int fw = Math.max(54, this.font.width(filterLbl) + 12);
            int ww = Math.max(76, this.font.width(wpLbl) + 12);
            fpTabFilterX0 = innerX0;
            fpTabFilterX1 = fpTabFilterX0 + fw;
            fpTabWpX0 = fpTabFilterX1 + 4;
            fpTabWpX1 = Math.min(innerX1 - 48, fpTabWpX0 + ww);

            drawTabPill(g, fpTabFilterX0, fpTabFilterX1, fpTabY0, fpTabY1, filterLbl, !wpPanelTab, mouseX, mouseY);
            drawTabPill(g, fpTabWpX0, fpTabWpX1, fpTabY0, fpTabY1, wpLbl, wpPanelTab, mouseX, mouseY);
        } else {
            fpTabFilterX0 = 0;
            fpTabFilterX1 = 0;
            fpTabWpX0 = innerX0;
            fpTabWpX1 = innerX1;
            drawTabPill(g, fpTabWpX0, fpTabWpX1, fpTabY0, fpTabY1,
                    Lang.s("map.panel.tab_waypoints", dimWpCount), true, mouseX, mouseY);
        }

        if (!wpPanelTab && hasProject) {
            String resetTxt = Lang.s("map.filter.reset");
            int rw = this.font.width(resetTxt) + 8;
            fpResetX1 = innerX1;
            fpResetX0 = fpResetX1 - rw;
            fpResetY0 = fpY0 + 5;
            fpResetY1 = fpY0 + 18;
            boolean resetHover = mouseX >= fpResetX0 && mouseX < fpResetX1 && mouseY >= fpResetY0 && mouseY < fpResetY1;
            g.fill(fpResetX0, fpResetY0, fpResetX1, fpResetY1, 0xFF5A6074);
            g.fill(fpResetX0 + 1, fpResetY0 + 1, fpResetX1 - 1, fpResetY1 - 1,
                    resetHover ? 0xFF7A3838 : MapPinFilter.isRestricting() ? 0xFF5A2A2A : 0xFF262A34);
            g.text(this.font, resetTxt, fpResetX0 + 4, fpResetY0 + 3, 0xFFFFFFFF, true);
        } else {
            fpResetX0 = 0;
            fpResetX1 = 0;
        }

        if (filterSearchBox != null) {
            filterSearchBox.extractRenderState(g, mouseX, mouseY, partialTick);
        }

        if (wpPanelTab || !hasProject) {
            drawWaypointsTabBody(g, innerX0, innerX1, innerW, mouseX, mouseY, dimensionId);
            return;
        }

        fpStatusY0 = fpY0 + 44;
        fpStatusY1 = fpStatusY0 + 15;
        int thirdW = (innerW - 8) / 3;
        drawFilterPill(g, innerX0, innerX0 + thirdW, fpStatusY0, fpStatusY1,
                Lang.s("map.filter.opened"), MapPinFilter.showOpened(), 0xFF2E6B48, mouseX, mouseY);
        drawFilterPill(g, innerX0 + thirdW + 4, innerX0 + thirdW * 2 + 4, fpStatusY0, fpStatusY1,
                Lang.s("map.filter.unopened"), MapPinFilter.showUnopened(), 0xFF8A6A1A, mouseX, mouseY);
        String originLbl = MapPinFilter.onlyPlayer()
                ? Lang.s("map.filter.only_player")
                : (MapPinFilter.hideNatural() ? Lang.s("map.filter.hide_natural") : Lang.s("map.filter.origin_all"));
        boolean originActive = MapPinFilter.onlyPlayer() || MapPinFilter.hideNatural();
        int originColor = MapPinFilter.onlyPlayer() ? 0xFF286B8A : 0xFF6B368A;
        drawFilterPill(g, innerX0 + thirdW * 2 + 8, innerX1, fpStatusY0, fpStatusY1,
                originLbl, originActive, originColor, mouseX, mouseY);

        fpTypesY0 = fpStatusY1 + 5;
        String[] typeLabels = {
                Lang.s("map.filter.type.chests"),
                Lang.s("map.filter.type.barrels"),
                Lang.s("map.filter.type.shulkers"),
                Lang.s("map.filter.type.ender"),
                Lang.s("map.filter.type.hoppers"),
                Lang.s("map.filter.type.dispensers"),
                Lang.s("map.filter.type.furnaces"),
                Lang.s("map.filter.type.brewing"),
                Lang.s("map.filter.type.crafters")
        };
        boolean[] typeActive = {
                MapPinFilter.chests(),
                MapPinFilter.barrels(),
                MapPinFilter.shulkers(),
                MapPinFilter.enderChests(),
                MapPinFilter.hoppers(),
                MapPinFilter.dispensers(),
                MapPinFilter.furnaces(),
                MapPinFilter.brewing(),
                MapPinFilter.crafters()
        };
        int colW = (innerW - 6) / 3;
        for (int i = 0; i < 9; i++) {
            int col = i % 3;
            int row = i / 3;
            int px0 = innerX0 + col * (colW + 3);
            int px1 = col == 2 ? innerX1 : px0 + colW;
            int py0 = fpTypesY0 + row * 17;
            int py1 = py0 + 15;
            int pillBg = i == 3 ? 0xFF1A7A70 : 0xFF1F6A7A;
            drawFilterPill(g, px0, px1, py0, py1, typeLabels[i], typeActive[i], pillBg, mouseX, mouseY);
        }

        int shulkerHeaderY = fpTypesY0 + 3 * 17 + 4;
        g.text(this.font, Lang.s("map.filter.shulker_colors"), innerX0, shulkerHeaderY + 2, 0xFF9AA0B0, true);

        String noneTxt = Lang.s("map.filter.none");
        String allTxt = Lang.s("map.filter.all");
        int noneW = this.font.width(noneTxt) + 8;
        int allW = this.font.width(allTxt) + 8;
        fpShulkerBtnY0 = shulkerHeaderY;
        fpShulkerBtnY1 = shulkerHeaderY + 12;
        fpShulkerNoneX1 = innerX1;
        fpShulkerNoneX0 = fpShulkerNoneX1 - noneW;
        fpShulkerAllX1 = fpShulkerNoneX0 - 3;
        fpShulkerAllX0 = fpShulkerAllX1 - allW;

        drawTinyAction(g, fpShulkerAllX0, fpShulkerAllX1, fpShulkerBtnY0, fpShulkerBtnY1, allTxt, mouseX, mouseY);
        drawTinyAction(g, fpShulkerNoneX0, fpShulkerNoneX1, fpShulkerBtnY0, fpShulkerBtnY1, noneTxt, mouseX, mouseY);

        fpSwatchesY0 = fpShulkerBtnY1 + 4;
        int swW = 20;
        int swH = 14;
        int swGap = 4;
        List<MapPinFilter.ShulkerColor> colors = MapPinFilter.SHULKER_COLORS;
        for (int i = 0; i < colors.size(); i++) {
            int row = i < 9 ? 0 : 1;
            int col = i < 9 ? i : i - 9;
            int sx0 = innerX0 + col * (swW + swGap);
            int sy0 = fpSwatchesY0 + row * (swH + 4);
            int sx1 = sx0 + swW;
            int sy1 = sy0 + swH;
            MapPinFilter.ShulkerColor sc = colors.get(i);
            boolean enabled = MapPinFilter.isShulkerColorEnabled(sc.id());
            boolean hover = mouseX >= sx0 && mouseX < sx1 && mouseY >= sy0 && mouseY < sy1;
            if (hover) {
                hoveredColor = sc;
            }
            int border = hover ? 0xFFFFFFFF : enabled ? 0xFFB0B8CC : 0xFF343844;
            g.fill(sx0, sy0, sx1, sy1, border);
            int fill = sc.rgb();
            if (!enabled) {
                int r = ((fill >> 16) & 0xFF) / 3;
                int gr = ((fill >> 8) & 0xFF) / 3;
                int b = (fill & 0xFF) / 3;
                fill = 0xFF000000 | (r << 16) | (gr << 8) | b;
            }
            g.fill(sx0 + 1, sy0 + 1, sx1 - 1, sy1 - 1, fill);
            if (!enabled) {
                for (int d = 2; d < swH - 2; d++) {
                    int lx = sx0 + 2 + (d - 2) * (swW - 5) / Math.max(1, swH - 5);
                    g.fill(lx, sy0 + d, lx + 2, sy0 + d + 1, 0xDDFF5050);
                }
            }
        }
    }

    private void drawFilterPill(GuiGraphicsExtractor g, int x0, int x1, int y0, int y1,
                                String label, boolean active, int activeBg, int mouseX, int mouseY) {
        boolean hover = mouseX >= x0 && mouseX < x1 && mouseY >= y0 && mouseY < y1;
        int border = hover ? 0xFFFFFFFF : active ? 0xFF70849A : 0xFF343844;
        int bg = active ? activeBg : hover ? 0xFF282C36 : 0xFF1A1D24;
        g.fill(x0, y0, x1, y1, border);
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, bg);
        int textColor = active ? 0xFFFFFFFF : 0xFF808696;
        String fit = fitText(label, (x1 - x0) - 8);
        int tx = x0 + ((x1 - x0) - this.font.width(fit)) / 2;
        g.text(this.font, fit, tx, y0 + 4, textColor, true);
    }

    private void drawTinyAction(GuiGraphicsExtractor g, int x0, int x1, int y0, int y1,
                                String label, int mouseX, int mouseY) {
        boolean hover = mouseX >= x0 && mouseX < x1 && mouseY >= y0 && mouseY < y1;
        g.fill(x0, y0, x1, y1, hover ? 0xFFFFFFFF : 0xFF444A5C);
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, hover ? 0xFF343A4A : 0xFF1E222C);
        g.text(this.font, label, x0 + 4, y0 + 2, 0xFFE0E4EE, true);
    }

    private String fitText(String text, int maxW) {
        if (maxW <= 0) {
            return "";
        }
        if (this.font.width(text) <= maxW) {
            return text;
        }
        String cut = text;
        while (cut.length() > 1 && this.font.width(cut + "…") > maxW) {
            cut = cut.substring(0, cut.length() - 1);
        }
        return cut + "…";
    }

    private void drawTabPill(GuiGraphicsExtractor g, int x0, int x1, int y0, int y1,
                             String label, boolean active, int mx, int my) {
        boolean hov = mx >= x0 && mx < x1 && my >= y0 && my < y1;
        g.fill(x0, y0, x1, y1, active ? 0xFF38D8FF : hov ? 0xFFB0B8CC : 0xFF343844);
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, active ? 0xFF1C2C3E : hov ? 0xFF252A36 : 0xFF181B22);
        String fit = fitText(label, (x1 - x0) - 6);
        int tx = x0 + ((x1 - x0) - this.font.width(fit)) / 2;
        g.text(this.font, fit, tx, y0 + 4, active ? 0xFFFFFFFF : 0xFF9AA0B0, true);
    }

    private List<WaypointStore.Waypoint> collectFilteredPanelWaypoints(String dimensionId) {
        List<WaypointStore.Waypoint> src = wpShowAllDims ? WaypointStore.all() : WaypointStore.forDimension(dimensionId);
        String q = wpSearchQuery == null ? "" : wpSearchQuery.trim().toLowerCase(Locale.ROOT);
        panelWaypoints.clear();
        for (WaypointStore.Waypoint wp : src) {
            if (!q.isEmpty()) {
                String hay = (wp.name() + " " + wp.x() + " " + wp.y() + " " + wp.z() + " " + wp.dimension())
                        .toLowerCase(Locale.ROOT);
                if (!hay.contains(q)) {
                    continue;
                }
            }
            panelWaypoints.add(wp);
        }
        return panelWaypoints;
    }

    private void drawWaypointsTabBody(GuiGraphicsExtractor g, int innerX0, int innerX1, int innerW,
                                      int mouseX, int mouseY, String dimensionId) {
        wpCtrlY0 = fpY0 + 43;
        wpCtrlY1 = wpCtrlY0 + 16;
        int halfW = (innerW - 6) / 2;
        wpAddX0 = innerX0;
        wpAddX1 = wpAddX0 + halfW;
        wpDimX0 = wpAddX1 + 6;
        wpDimX1 = innerX1;

        drawFilterPill(g, wpAddX0, wpAddX1, wpCtrlY0, wpCtrlY1,
                Lang.s("map.wp.add_btn"), true, 0xFF256846, mouseX, mouseY);
        drawFilterPill(g, wpDimX0, wpDimX1, wpCtrlY0, wpCtrlY1,
                Lang.s(wpShowAllDims ? "map.wp.dim_all" : "map.wp.dim_cur"), wpShowAllDims, 0xFF2B4C70, mouseX, mouseY);

        wpListY0 = wpCtrlY1 + 4;
        wpListY1 = fpY1 - 6;
        List<WaypointStore.Waypoint> list = collectFilteredPanelWaypoints(dimensionId);
        if (list.isEmpty()) {
            String empty = Lang.s("map.wp.empty");
            List<String> lines = new ArrayList<>();
            for (var seq : this.font.split(Component.literal(empty), innerW - 8)) {
                g.text(this.font, seq, innerX0 + 4, wpListY0 + 12 + lines.size() * 11, 0xFF80889A, false);
                lines.add("");
            }
            return;
        }

        int visibleRows = Math.max(1, (wpListY1 - wpListY0) / WP_ROW_H);
        int maxScroll = Math.max(0, list.size() - visibleRows);
        wpScroll = Math.max(0, Math.min(wpScroll, maxScroll));

        long nowMs = System.currentTimeMillis();
        for (int i = 0; i < visibleRows && (wpScroll + i) < list.size(); i++) {
            WaypointStore.Waypoint wp = list.get(wpScroll + i);
            int ry0 = wpListY0 + i * WP_ROW_H;
            int ry1 = ry0 + WP_ROW_H - 2;
            boolean rowHov = mouseX >= innerX0 && mouseX < innerX1 && mouseY >= ry0 && mouseY < ry1;
            boolean isHi = wp.id().equals(highlightedWpId) && nowMs < highlightWpUntilMs;
            int rowBg = isHi ? 0xFF23384C : rowHov ? 0xFF232834 : 0xFF191C24;
            g.fill(innerX0, ry0, innerX1, ry1, isHi ? 0xFF38D8FF : rowHov ? 0xFF4C556B : 0xFF272C38);
            g.fill(innerX0 + 1, ry0 + 1, innerX1 - 1, ry1 - 1, rowBg);

            // Color diamond swatch
            int swCx = innerX0 + 8;
            int swCy = (ry0 + ry1) / 2;
            for (int dy = -3; dy <= 3; dy++) {
                int span = 3 - Math.abs(dy);
                g.fill(swCx - span, swCy + dy, swCx + span + 1, swCy + dy + 1, wp.color());
            }

            // Micro buttons on right: [Eye] [Edit] [Del]
            int btnSz = 14;
            int btnY0 = ry0 + 3;
            int btnY1 = btnY0 + btnSz;
            int delX1 = innerX1 - 3;
            int delX0 = delX1 - btnSz;
            int editX1 = delX0 - 2;
            int editX0 = editX1 - btnSz;
            int eyeX1 = editX0 - 2;
            int eyeX0 = eyeX1 - btnSz;

            drawMicroBtn(g, eyeX0, btnY0, btnSz, wp.visible() ? 0xFF20382C : 0xFF24242E,
                    mouseX, mouseY, wp.visible() ? 0xFF70FF90 : 0xFF777E8E, "V");
            drawMicroBtn(g, editX0, btnY0, btnSz, 0xFF243044, mouseX, mouseY, 0xFF8CC8FF, "E");
            drawMicroBtn(g, delX0, btnY0, btnSz, 0xFF3A2024, mouseX, mouseY, 0xFFFF6868, "X");

            int textMaxW = eyeX0 - (innerX0 + 17);
            String title = fitText(wp.name(), textMaxW);
            g.text(this.font, title, innerX0 + 15, ry0 + 2, wp.visible() ? 0xFFFFFFFF : 0xFF8C92A2, false);
            String coords = wp.x() + ", " + wp.y() + ", " + wp.z();
            if (wpShowAllDims) {
                coords += " [" + wp.dimension().replace("minecraft:", "") + "]";
            }
            g.text(this.font, fitText(coords, textMaxW), innerX0 + 15, ry0 + 11, 0xFF8892A8, false);
        }

        if (maxScroll > 0) {
            int barX0 = innerX1 + 2;
            int barX1 = innerX1 + 4;
            int barH = wpListY1 - wpListY0;
            g.fill(barX0, wpListY0, barX1, wpListY1, 0xFF222630);
            int thumbH = Math.max(10, barH * visibleRows / list.size());
            int thumbY = wpListY0 + (int) ((barH - thumbH) * (wpScroll / (double) maxScroll));
            g.fill(barX0, thumbY, barX1, thumbY + thumbH, 0xFF38D8FF);
        }
    }

    private void drawMicroBtn(GuiGraphicsExtractor g, int x0, int y0, int sz, int bg,
                              int mx, int my, int fg, String ch) {
        boolean hov = mx >= x0 && mx < x0 + sz && my >= y0 && my < y0 + sz;
        g.fill(x0, y0, x0 + sz, y0 + sz, hov ? 0xFFFFFFFF : 0xFF3C4456);
        g.fill(x0 + 1, y0 + 1, x0 + sz - 1, y0 + sz - 1, hov ? 0xFF343E52 : bg);
        g.centeredText(this.font, ch, x0 + sz / 2, y0 + 3, fg);
    }

    private boolean handleFilterPanelClick(MouseButtonEvent event, boolean isDoubleClick) {
        double mx = event.x();
        double my = event.y();
        int btn = event.button();
        boolean hasProject = ProjectMap.isOpen();
        var level = Minecraft.getInstance().level;
        String dimensionId = level != null ? level.dimension().identifier().toString() : "minecraft:overworld";

        if (btn == InputConstants.MOUSE_BUTTON_LEFT && my >= fpTabY0 && my < fpTabY1) {
            if (hasProject && fpTabFilterX1 > fpTabFilterX0 && mx >= fpTabFilterX0 && mx < fpTabFilterX1) {
                UiSound.click();
                switchPanelTab(false);
                return true;
            }
            if (fpTabWpX1 > fpTabWpX0 && mx >= fpTabWpX0 && mx < fpTabWpX1) {
                UiSound.click();
                switchPanelTab(true);
                return true;
            }
        }

        if (filterSearchBox != null
                && mx >= filterSearchBox.getX() && mx < filterSearchBox.getX() + filterSearchBox.getWidth()
                && my >= filterSearchBox.getY() && my < filterSearchBox.getY() + filterSearchBox.getHeight()) {
            this.setFocused(filterSearchBox);
            filterSearchBox.setFocused(true);
            filterSearchBox.mouseClicked(event, isDoubleClick);
            return true;
        }
        unfocusFilterSearch();

        if (wpPanelTab || !hasProject) {
            return handleWaypointsTabClick(mx, my, btn, dimensionId);
        }

        if (btn == InputConstants.MOUSE_BUTTON_LEFT
                && fpResetX1 > fpResetX0 && mx >= fpResetX0 && mx < fpResetX1 && my >= fpResetY0 && my < fpResetY1) {
            UiSound.click();
            MapPinFilter.reset();
            if (filterSearchBox != null) {
                filterSearchBox.setValue("");
            }
            return true;
        }

        int innerX0 = fpX0 + 8;
        int innerX1 = fpX1 - 8;
        int innerW = innerX1 - innerX0;
        int halfW = (innerW - 4) / 2;

        if (btn == InputConstants.MOUSE_BUTTON_LEFT && my >= fpStatusY0 && my < fpStatusY1) {
            int thirdW = (innerW - 8) / 3;
            if (mx >= innerX0 && mx < innerX0 + thirdW) {
                UiSound.click();
                MapPinFilter.toggleShowOpened();
                return true;
            }
            if (mx >= innerX0 + thirdW + 4 && mx < innerX0 + thirdW * 2 + 4) {
                UiSound.click();
                MapPinFilter.toggleShowUnopened();
                return true;
            }
            if (mx >= innerX0 + thirdW * 2 + 8 && mx < innerX1) {
                UiSound.click();
                MapPinFilter.cycleOriginFilter();
                return true;
            }
        }

        if (btn == InputConstants.MOUSE_BUTTON_LEFT && my >= fpTypesY0 && my < fpTypesY0 + 3 * 17) {
            int row = (int) ((my - fpTypesY0) / 17);
            double localY = (my - fpTypesY0) - row * 17;
            if (row >= 0 && row < 3 && localY < 15) {
                int colW = (innerW - 6) / 3;
                int col = -1;
                for (int c = 0; c < 3; c++) {
                    int px0 = innerX0 + c * (colW + 3);
                    int px1 = c == 2 ? innerX1 : px0 + colW;
                    if (mx >= px0 && mx < px1) {
                        col = c;
                        break;
                    }
                }
                if (col >= 0) {
                    UiSound.click();
                    int idx = row * 3 + col;
                    switch (idx) {
                        case 0 -> MapPinFilter.toggleChests();
                        case 1 -> MapPinFilter.toggleBarrels();
                        case 2 -> MapPinFilter.toggleShulkers();
                        case 3 -> MapPinFilter.toggleEnderChests();
                        case 4 -> MapPinFilter.toggleHoppers();
                        case 5 -> MapPinFilter.toggleDispensers();
                        case 6 -> MapPinFilter.toggleFurnaces();
                        case 7 -> MapPinFilter.toggleBrewing();
                        case 8 -> MapPinFilter.toggleCrafters();
                        default -> {}
                    }
                    return true;
                }
            }
        }

        if (btn == InputConstants.MOUSE_BUTTON_LEFT && my >= fpShulkerBtnY0 && my < fpShulkerBtnY1) {
            if (mx >= fpShulkerAllX0 && mx < fpShulkerAllX1) {
                UiSound.click();
                MapPinFilter.setAllShulkerColors(true);
                return true;
            }
            if (mx >= fpShulkerNoneX0 && mx < fpShulkerNoneX1) {
                UiSound.click();
                MapPinFilter.setAllShulkerColors(false);
                return true;
            }
        }

        if (btn == InputConstants.MOUSE_BUTTON_LEFT || btn == InputConstants.MOUSE_BUTTON_RIGHT) {
            int swW = 20;
            int swH = 14;
            int swGap = 4;
            List<MapPinFilter.ShulkerColor> colors = MapPinFilter.SHULKER_COLORS;
            for (int i = 0; i < colors.size(); i++) {
                int row = i < 9 ? 0 : 1;
                int col = i < 9 ? i : i - 9;
                int sx0 = innerX0 + col * (swW + swGap);
                int sy0 = fpSwatchesY0 + row * (swH + 4);
                if (mx >= sx0 && mx < sx0 + swW && my >= sy0 && my < sy0 + swH) {
                    UiSound.click();
                    String colorId = colors.get(i).id();
                    if (btn == InputConstants.MOUSE_BUTTON_RIGHT) {
                        MapPinFilter.soloShulkerColor(colorId);
                    } else {
                        MapPinFilter.toggleShulkerColor(colorId);
                    }
                    return true;
                }
            }
        }

        return true;
    }

    private boolean handleWaypointsTabClick(double mx, double my, int btn, String dimensionId) {
        int innerX0 = fpX0 + 8;
        int innerX1 = fpX1 - 8;

        if (btn == InputConstants.MOUSE_BUTTON_LEFT && my >= wpCtrlY0 && my < wpCtrlY1) {
            if (mx >= wpAddX0 && mx < wpAddX1) {
                UiSound.click();
                var player = Minecraft.getInstance().player;
                int px = player != null ? (int) Math.floor(player.getX()) : (int) Math.floor(centerX);
                int py = player != null ? (int) Math.floor(player.getY()) : 64;
                int pz = player != null ? (int) Math.floor(player.getZ()) : (int) Math.floor(centerZ);
                Minecraft.getInstance().setScreenAndShow(new WaypointEditScreen(this, dimensionId, px, py, pz));
                return true;
            }
            if (mx >= wpDimX0 && mx < wpDimX1) {
                UiSound.click();
                wpShowAllDims = !wpShowAllDims;
                wpScroll = 0;
                return true;
            }
        }

        List<WaypointStore.Waypoint> list = collectFilteredPanelWaypoints(dimensionId);
        int visibleRows = Math.max(1, (wpListY1 - wpListY0) / WP_ROW_H);
        for (int i = 0; i < visibleRows && (wpScroll + i) < list.size(); i++) {
            WaypointStore.Waypoint wp = list.get(wpScroll + i);
            int ry0 = wpListY0 + i * WP_ROW_H;
            int ry1 = ry0 + WP_ROW_H - 2;
            if (mx >= innerX0 && mx < innerX1 && my >= ry0 && my < ry1) {
                if (btn == InputConstants.MOUSE_BUTTON_RIGHT) {
                    UiSound.click();
                    hoveredWaypoint = wp;
                    openContextMenu(mx, my);
                    return true;
                }
                if (btn == InputConstants.MOUSE_BUTTON_LEFT) {
                    int btnSz = 14;
                    int btnY0 = ry0 + 3;
                    int btnY1 = btnY0 + btnSz;
                    int delX1 = innerX1 - 3;
                    int delX0 = delX1 - btnSz;
                    int editX1 = delX0 - 2;
                    int editX0 = editX1 - btnSz;
                    int eyeX1 = editX0 - 2;
                    int eyeX0 = eyeX1 - btnSz;
                    UiSound.click();
                    if (my >= btnY0 && my < btnY1) {
                        if (mx >= delX0 && mx < delX1) {
                            WaypointStore.remove(wp.id());
                            showToast(Lang.s("wp.deleted", wp.name()));
                            return true;
                        }
                        if (mx >= editX0 && mx < editX1) {
                            Minecraft.getInstance().setScreenAndShow(new WaypointEditScreen(this, wp));
                            return true;
                        }
                        if (mx >= eyeX0 && mx < eyeX1) {
                            WaypointStore.update(wp.id(), wp.name(), wp.x(), wp.y(), wp.z(), wp.color(), !wp.visible());
                            return true;
                        }
                    }
                    // Jump to waypoint on map & pulse highlight
                    highlightedWpId = wp.id();
                    highlightWpUntilMs = System.currentTimeMillis() + 5000L;
                    focusOn(wp.x(), wp.z());
                    showToast(Lang.s("map.wp.jumped", wp.name(), wp.x(), wp.z()));
                    return true;
                }
            }
        }
        return true;
    }

    private void drawDimToggleIcon(GuiGraphicsExtractor g, boolean hover) {
        int border = hover ? 0xFFFFFFFF : 0xFF3A3A48;
        int bg = hover ? 0xF0262A34 : 0xE014161C;
        g.fill(dimBtnX0 - 1, dimBtnY0 - 1, dimBtnX1 + 1, dimBtnY1 + 1, border);
        g.fill(dimBtnX0, dimBtnY0, dimBtnX1, dimBtnY1, bg);

        int cx = (dimBtnX0 + dimBtnX1) / 2;
        int cy = (dimBtnY0 + dimBtnY1) / 2;
        boolean on = AreaPlan.isDimOutside();
        int col = on ? 0xFFFFFFFF : 0xFF6E7382;

        g.fill(cx - 6, cy - 6, cx - 2, cy - 5, col);
        g.fill(cx - 6, cy - 6, cx - 5, cy - 2, col);
        g.fill(cx + 2, cy - 6, cx + 6, cy - 5, col);
        g.fill(cx + 5, cy - 6, cx + 6, cy - 2, col);
        g.fill(cx - 6, cy + 5, cx - 2, cy + 6, col);
        g.fill(cx - 6, cy + 2, cx - 5, cy + 6, col);
        g.fill(cx + 2, cy + 5, cx + 6, cy + 6, col);
        g.fill(cx + 5, cy + 2, cx + 6, cy + 6, col);

        g.fill(cx - 3, cy - 3, cx + 3, cy + 3, on ? 0xFFFFFFFF : 0xFF555B6A);
        if (!on) {
            for (int i = -6; i <= 6; i++) {
                g.fill(cx + i, cy + i, cx + i + 2, cy + i + 1, 0xFFFF7070);
            }
        }
    }

    private void drawPinToggleIcon(GuiGraphicsExtractor g, boolean hover) {
        int border = hover ? 0xFFFFFFFF : 0xFF3A3A48;
        int bg = hover ? 0xF0262A34 : 0xE014161C;
        g.fill(pinBtnX0 - 1, pinBtnY0 - 1, pinBtnX1 + 1, pinBtnY1 + 1, border);
        g.fill(pinBtnX0, pinBtnY0, pinBtnX1, pinBtnY1, bg);

        int cx = (pinBtnX0 + pinBtnX1) / 2;
        int cy = (pinBtnY0 + pinBtnY1) / 2;
        int col = showPins ? 0xFFFFFFFF : 0xFF6E7382;

        g.fill(cx - 3, cy - 6, cx + 3, cy - 5, col);
        g.fill(cx - 4, cy - 5, cx + 4, cy - 1, col);
        g.fill(cx - 3, cy - 1, cx + 3, cy + 1, col);
        g.fill(cx - 2, cy + 1, cx + 2, cy + 3, col);
        g.fill(cx - 1, cy + 3, cx + 1, cy + 5, col);
        g.fill(cx, cy + 5, cx + 1, cy + 6, col);
        g.fill(cx - 1, cy - 4, cx + 1, cy - 2, bg);

        if (!showPins) {
            for (int i = -6; i <= 6; i++) {
                g.fill(cx + i, cy + i, cx + i + 2, cy + i + 1, 0xFFFF7070);
            }
        }
    }

    private void drawSimpleTooltip(GuiGraphicsExtractor g, List<String> lines, List<Integer> colors, int mouseX, int mouseY) {
        int maxW = 0;
        for (String line : lines) {
            maxW = Math.max(maxW, this.font.width(line));
        }
        int boxW = maxW + 12;
        int boxH = lines.size() * 11 + 8;
        int tx = mouseX + 10;
        int ty = mouseY + 12;
        if (tx + boxW > this.width - 4) {
            tx = Math.max(4, mouseX - boxW - 8);
        }
        if (ty + boxH > this.height - BOTTOM_BAR - 4) {
            ty = Math.max(TOP_BAR + 4, mouseY - boxH - 8);
        }
        g.fill(tx - 1, ty - 1, tx + boxW + 1, ty + boxH + 1, 0xFF3A3A48);
        g.fill(tx, ty, tx + boxW, ty + boxH, 0xF214161C);
        for (int i = 0; i < lines.size(); i++) {
            g.text(this.font, lines.get(i), tx + 6, ty + 5 + i * 11, colors.get(i), true);
        }
    }

    private void drawPlannedAreaDev(GuiGraphicsExtractor g,
                                    LocalPlayer player, double mapCX, double mapCY,
                                    int minCx, int maxCx, int minCz, int maxCz) {
        int aMinX = AreaPlan.minCx();
        int aMaxX = AreaPlan.maxCx();
        int aMinZ = AreaPlan.minCz();
        int aMaxZ = AreaPlan.maxCz();

        int bx0 = (int) Math.round((mapCX + (aMinX * 16.0 - centerX) * scale) * dev);
        int bx1 = (int) Math.round((mapCX + ((aMaxX + 1) * 16.0 - centerX) * scale) * dev);
        int by0 = (int) Math.round((mapCY + (aMinZ * 16.0 - centerZ) * scale) * dev);
        int by1 = (int) Math.round((mapCY + ((aMaxZ + 1) * 16.0 - centerZ) * scale) * dev);

        if (AreaPlan.isDimOutside()) {
            int dimColor = 0x9A080A0F;
            fillI(g, clipX0, clipY0, clipX1, by0, dimColor);
            fillI(g, clipX0, by1, clipX1, clipY1, dimColor);
            int midY0 = Math.max(clipY0, by0);
            int midY1 = Math.min(clipY1, by1);
            if (midY1 > midY0) {
                fillI(g, clipX0, midY0, bx0, midY1, dimColor);
                fillI(g, bx1, midY0, clipX1, midY1, dimColor);
            }
        }



        int t = Math.max(2, (int) Math.round(dev));
        fillI(g, bx0, by0, bx1, by0 + t, 0xEE38D8FF);
        fillI(g, bx0, by1 - t, bx1, by1, 0xEE38D8FF);
        fillI(g, bx0, by0, bx0 + t, by1, 0xEE38D8FF);
        fillI(g, bx1 - t, by0, bx1, by1, 0xEE38D8FF);

        AreaPlan.Progress prog = AreaPlan.computeProgress(player.blockPosition().getX() >> 4, player.blockPosition().getZ() >> 4);
        if (prog.hasMissing()) {
            int nx0 = (int) Math.round((mapCX + (prog.nearestCx() * 16.0 - centerX) * scale) * dev);
            int nx1 = (int) Math.round((mapCX + ((prog.nearestCx() + 1) * 16.0 - centerX) * scale) * dev);
            int ny0 = (int) Math.round((mapCY + (prog.nearestCz() * 16.0 - centerZ) * scale) * dev);
            int ny1 = (int) Math.round((mapCY + ((prog.nearestCz() + 1) * 16.0 - centerZ) * scale) * dev);
            int pulseColor = (((System.currentTimeMillis() / 300) & 1) == 0) ? 0xFFFFD070 : 0xFFFFFFFF;
            fillI(g, nx0, ny0, nx1, ny0 + t, pulseColor);
            fillI(g, nx0, ny1 - t, nx1, ny1, pulseColor);
            fillI(g, nx0, ny0, nx0 + t, ny1, pulseColor);
            fillI(g, nx1 - t, ny0, nx1, ny1, pulseColor);
        }
    }

    private void drawAreaBar(GuiGraphicsExtractor g, LocalPlayer player, int mouseX, int mouseY, long now) {
        areaBarY0 = TOP_BAR;
        areaBarY1 = TOP_BAR + 20;
        g.fill(0, areaBarY0, this.width, areaBarY1, 0xE814161C);
        g.fill(0, areaBarY1 - 1, this.width, areaBarY1, 0xFF3A3A48);

        abCoordsX0 = 0;
        abCoordsX1 = 0;
        abRedrawX0 = 0;
        abRedrawX1 = 0;
        abClipX0 = 0;
        abClipX1 = 0;
        abTrimX0 = 0;
        abTrimX1 = 0;
        abHudX0 = 0;
        abHudX1 = 0;
        abAutoX0 = 0;
        abAutoX1 = 0;
        abPilotX0 = 0;
        abPilotX1 = 0;
        abHeatX0 = 0;
        abHeatX1 = 0;
        abPngX0 = 0;
        abPngX1 = 0;
        abClearX0 = 0;
        abClearX1 = 0;

        int cy = areaBarY0 + 6;
        int by0 = areaBarY0 + 2;
        int by1 = areaBarY1 - 3;

        if (selectingArea) {
            String cancelLabel = Lang.s("common.cancel");
            abClearX1 = this.width - 8;
            abClearX0 = abClearX1 - this.font.width(cancelLabel) - 10;
            drawMiniButton(g, abClearX0, abClearX1, by0, by1, cancelLabel,
                    0xFF5A2A2A, 0xFF7A3838, mouseX, mouseY);

            String coordsLabel = Lang.s("area.btn_coords");
            abCoordsX1 = abClearX0 - 4;
            abCoordsX0 = abCoordsX1 - this.font.width(coordsLabel) - 10;
            drawMiniButton(g, abCoordsX0, abCoordsX1, by0, by1, coordsLabel,
                    0xFF1F6A7A, 0xFF2B8AA0, mouseX, mouseY);

            String hint = Lang.s("area.select_hint");
            if (this.font.width(hint) <= abCoordsX0 - 14) {
                g.text(this.font, hint, 8, cy, 0xFF38D8FF, true);
            } else {
                g.text(this.font, Lang.s("area.select_hint_short"), 8, cy, 0xFF38D8FF, true);
            }
            return;
        }

        int rx = this.width - 8;

        String clearTxt = Lang.s("area.btn_clear");
        abClearX1 = rx;
        abClearX0 = abClearX1 - this.font.width(clearTxt) - 10;
        drawMiniButton(g, abClearX0, abClearX1, by0, by1, clearTxt, 0xFF5A2A2A, 0xFF7A3838, mouseX, mouseY);
        rx = abClearX0 - 4;

        String autoTxt = Lang.s("area.btn_autostop", AreaPlan.isAutoStop() ? Lang.s("common.on") : Lang.s("common.off"));
        abAutoX1 = rx;
        abAutoX0 = abAutoX1 - this.font.width(autoTxt) - 10;
        drawMiniButton(g, abAutoX0, abAutoX1, by0, by1, autoTxt,
                AreaPlan.isAutoStop() ? 0xFF2E6B48 : 0xFF262A34,
                AreaPlan.isAutoStop() ? 0xFF3E8C5E : 0xFF363C4A, mouseX, mouseY);
        rx = abAutoX0 - 4;

        String hudTxt = Lang.s("area.btn_hud", AreaPlan.isHudVisible() ? Lang.s("common.on") : Lang.s("common.off"));
        abHudX1 = rx;
        abHudX0 = abHudX1 - this.font.width(hudTxt) - 10;
        drawMiniButton(g, abHudX0, abHudX1, by0, by1, hudTxt,
                AreaPlan.isHudVisible() ? 0xFF1F6A7A : 0xFF262A34,
                AreaPlan.isHudVisible() ? 0xFF2B8AA0 : 0xFF363C4A, mouseX, mouseY);
        rx = abHudX0 - 4;

        boolean confirmingTrim = trimConfirmUntil > now;
        String trimTxt = confirmingTrim ? Lang.s("area.btn_trim_confirm") : Lang.s("area.btn_trim");
        abTrimX1 = rx;
        abTrimX0 = abTrimX1 - this.font.width(trimTxt) - 10;
        drawMiniButton(g, abTrimX0, abTrimX1, by0, by1, trimTxt,
                confirmingTrim ? 0xFFA82C2C : 0xFF6B4A1E,
                confirmingTrim ? 0xFFD03838 : 0xFF8C6228, mouseX, mouseY);
        rx = abTrimX0 - 4;

        String clipTxt = Lang.s("area.btn_clip", AreaPlan.isClipToArea() ? Lang.s("common.on") : Lang.s("common.off"));
        abClipX1 = rx;
        abClipX0 = abClipX1 - this.font.width(clipTxt) - 10;
        drawMiniButton(g, abClipX0, abClipX1, by0, by1, clipTxt,
                AreaPlan.isClipToArea() ? 0xFF8A6A1A : 0xFF262A34,
                AreaPlan.isClipToArea() ? 0xFFB08924 : 0xFF363C4A, mouseX, mouseY);
        rx = abClipX0 - 4;

        String redrawTxt = Lang.s("area.btn_redraw");
        abRedrawX1 = rx;
        abRedrawX0 = abRedrawX1 - this.font.width(redrawTxt) - 10;
        drawMiniButton(g, abRedrawX0, abRedrawX1, by0, by1, redrawTxt, 0xFF2E384D, 0xFF42516E, mouseX, mouseY);
        rx = abRedrawX0 - 4;

        GhastAutopilot pilot = GhastAutopilot.get();
        ElytraAutopilot elytra = ElytraAutopilot.get();
        boolean pilotOn = pilot.isActive() || elytra.isActive();
        boolean pilotAlert = pilot.state() == GhastAutopilot.State.PAUSED_ALERT
                || elytra.state() == ElytraAutopilot.State.PAUSED_ALERT;
        String pilotTxt = Lang.s("area.btn_pilot");
        abPilotX1 = rx;
        abPilotX0 = abPilotX1 - this.font.width(pilotTxt) - 10;
        drawMiniButton(g, abPilotX0, abPilotX1, by0, by1, pilotTxt,
                pilotOn ? 0xFF2E7A48 : (pilotAlert ? 0xFF8A2C2C : 0xFF2E384D),
                pilotOn ? 0xFF3FA060 : (pilotAlert ? 0xFFB03838 : 0xFF42516E), mouseX, mouseY);
        rx = abPilotX0 - 4;

        String heatTxt = Lang.s("area.btn_heat");
        abHeatX1 = rx;
        abHeatX0 = abHeatX1 - this.font.width(heatTxt) - 10;
        drawMiniButton(g, abHeatX0, abHeatX1, by0, by1, heatTxt,
                heatmapVisible ? 0xFF8A4A18 : 0xFF262A34,
                heatmapVisible ? 0xFFB56422 : 0xFF363C4A, mouseX, mouseY);
        rx = abHeatX0 - 4;

        String pngTxt = Lang.s("area.btn_png");
        abPngX1 = rx;
        abPngX0 = abPngX1 - this.font.width(pngTxt) - 10;
        drawMiniButton(g, abPngX0, abPngX1, by0, by1, pngTxt, 0xFF2B4A68, 0xFF3A648C, mouseX, mouseY);

        AreaPlan.Progress prog = AreaPlan.computeProgress(player.blockPosition().getX() >> 4, player.blockPosition().getZ() >> 4);
        String pct = String.format(Locale.ROOT, "%.1f%%", prog.percent());
        String summary = Lang.s("area.bar_summary", prog.recorded(), prog.total(), pct, prog.remaining());
        int maxSummaryW = abPngX0 - 14;
        if (this.font.width(summary) > maxSummaryW) {
            summary = prog.recorded() + "/" + prog.total() + " (" + pct + ")";
        }
        if (this.font.width(summary) > maxSummaryW) {
            summary = pct;
        }
        int summaryColor = prog.remaining() == 0 && prog.total() > 0 ? 0xFF70FF90 : 0xFFFFFFFF;
        if (maxSummaryW > 20 && this.font.width(summary) <= maxSummaryW) {
            g.text(this.font, summary, 8, cy, summaryColor, true);
        }
    }

    private void drawBaseZonesDev(GuiGraphicsExtractor g, String dimensionId, double mapCX, double mapCY) {
        List<BaseAreaStore.BaseZone> zones = BaseAreaStore.zonesForDimension(dimensionId);
        if (zones.isEmpty()) return;
        int t = Math.max(2, (int) Math.round(dev));
        for (BaseAreaStore.BaseZone z : zones) {
            int bx0 = (int) Math.round((mapCX + (z.minX() - centerX) * scale) * dev);
            int bx1 = (int) Math.round((mapCX + ((z.maxX() + 1) - centerX) * scale) * dev);
            int by0 = (int) Math.round((mapCY + (z.minZ() - centerZ) * scale) * dev);
            int by1 = (int) Math.round((mapCY + ((z.maxZ() + 1) - centerZ) * scale) * dev);
            if (bx1 < clipX0 || bx0 > clipX1 || by1 < clipY0 || by0 > clipY1) continue;
            int fill = z.enabled() ? 0x3340D080 : 0x1E667788;
            int border = z.enabled() ? (z.protectBreak() ? 0xEE50E088 : 0xCC70C8FF) : 0x99667788;
            fillI(g, bx0, by0, bx1, by1, fill);
            fillI(g, bx0, by0, bx1, by0 + t, border);
            fillI(g, bx0, by1 - t, bx1, by1, border);
            fillI(g, bx0, by0, bx0 + t, by1, border);
            fillI(g, bx1 - t, by0, bx1, by1, border);
        }
    }

    private void drawBaseZoneLabels(GuiGraphicsExtractor g, String dimensionId, double mapCX, double mapCY) {
        for (BaseAreaStore.BaseZone z : BaseAreaStore.zonesForDimension(dimensionId)) {
            int sx0 = (int) Math.round(mapCX + (z.minX() - centerX) * scale);
            int sx1 = (int) Math.round(mapCX + ((z.maxX() + 1) - centerX) * scale);
            int sy0 = (int) Math.round(mapCY + (z.minZ() - centerZ) * scale);
            if (sx1 - sx0 < 28 || sy0 < TOP_BAR + 2 || sy0 > this.height - BOTTOM_BAR - 12) continue;
            String label = this.font.plainSubstrByWidth(z.name(), Math.max(24, (sx1 - sx0) - 6));
            g.text(this.font, label, sx0 + 4, sy0 + 3, z.enabled() ? 0xFF7CE8A8 : 0xFFAAB4C4, true);
        }
    }

    private void drawBaseObjectsDev(GuiGraphicsExtractor g, String dimensionId, double mapCX, double mapCY) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        int r = Math.max(2, (int) Math.round(2.8 * dev));

        if (base.pinnedNoPortalEnabled && base.pinnedNoPortalCenter != null && dimensionId.equals(base.pinnedNoPortalDim)) {
            int rad = base.pinnedNoPortalRadius;
            BlockPos c = base.pinnedNoPortalCenter;
            int rx0 = (int) Math.round((mapCX + (c.getX() - rad - centerX) * scale) * dev);
            int rx1 = (int) Math.round((mapCX + (c.getX() + rad - centerX) * scale) * dev);
            int ry0 = (int) Math.round((mapCY + (c.getZ() - rad - centerZ) * scale) * dev);
            int ry1 = (int) Math.round((mapCY + (c.getZ() + rad - centerZ) * scale) * dev);
            int t = Math.max(1, (int) Math.round(dev));
            fillI(g, rx0, ry0, rx1, ry0 + t, 0xAAE060FF);
            fillI(g, rx0, ry1 - t, rx1, ry1, 0xAAE060FF);
            fillI(g, rx0, ry0, rx0 + t, ry1, 0xAAE060FF);
            fillI(g, rx1 - t, ry0, rx1, ry1, 0xAAE060FF);
        }

        if (dimensionId.equals(base.baseDimension)) {
            for (BlockPos p : base.beds) drawBaseDot(g, mapCX, mapCY, p, r, 0xFFFF6688);
            if (base.manualBedPos != null) drawBaseDot(g, mapCX, mapCY, base.manualBedPos, r + 1, 0xFFFF3366);
            for (BlockPos p : base.gearChests) drawBaseDot(g, mapCX, mapCY, p, r, 0xFFFFC840);
            for (BlockPos p : base.bufferChests) drawBaseDot(g, mapCX, mapCY, p, r, 0xFF38D8FF);
            for (BlockPos p : base.craftingTables) drawBaseDot(g, mapCX, mapCY, p, r - 1, 0xFF60D8FF);
            for (BlockPos p : base.enderChests) drawBaseDot(g, mapCX, mapCY, p, r, 0xFFAA66FF);
        }

        for (BaseAreaStore.PortalEntry pe : base.portals) {
            if (dimensionId.equals(pe.dimension())) {
                drawDiamondDev(g,
                        (int) Math.round((mapCX + (pe.pos().getX() + 0.5 - centerX) * scale) * dev),
                        (int) Math.round((mapCY + (pe.pos().getZ() + 0.5 - centerZ) * scale) * dev),
                        r + 1, Math.max(1, (int) Math.round(dev)), 0xFFFFFFFF, 0xFFCC55FF);
            }
        }

        BlockPos forest = BaseAreaStore.activeForestTarget != null ? BaseAreaStore.activeForestTarget : base.manualForestPos;
        if (forest != null && "minecraft:overworld".equals(dimensionId)) {
            drawDiamondDev(g,
                    (int) Math.round((mapCX + (forest.getX() + 0.5 - centerX) * scale) * dev),
                    (int) Math.round((mapCY + (forest.getZ() + 0.5 - centerZ) * scale) * dev),
                    r + 2, Math.max(1, (int) Math.round(dev)), 0xFFFFFFFF, 0xFF50FF70);
        }
    }

    private void drawBaseDot(GuiGraphicsExtractor g, double mapCX, double mapCY, BlockPos p, int r, int color) {
        int sx = (int) Math.round((mapCX + (p.getX() + 0.5 - centerX) * scale) * dev);
        int sy = (int) Math.round((mapCY + (p.getZ() + 0.5 - centerZ) * scale) * dev);
        if (sx + r < clipX0 || sx - r > clipX1 || sy + r < clipY0 || sy - r > clipY1) return;
        int rr = Math.max(2, r);
        fillI(g, sx - rr - 1, sy - rr - 1, sx + rr + 1, sy + rr + 1, 0xE0000000);
        fillI(g, sx - rr, sy - rr, sx + rr, sy + rr, color);
    }

    private void drawBaseBar(GuiGraphicsExtractor g, String dimensionId, int mouseX, int mouseY) {
        baseBarY0 = TOP_BAR;
        baseBarY1 = TOP_BAR + 20;
        g.fill(0, baseBarY0, this.width, baseBarY1, 0xE8121B17);
        g.fill(0, baseBarY1 - 1, this.width, baseBarY1, 0xFF2D5944);

        bbSelectX0 = bbSelectX1 = 0;
        bbCoordsX0 = bbCoordsX1 = 0;
        bbR50X0 = bbR50X1 = 0;
        bbScanX0 = bbScanX1 = 0;
        bbProtX0 = bbProtX1 = 0;
        bbBotX0 = bbBotX1 = 0;
        bbClearX0 = bbClearX1 = 0;

        int cy = baseBarY0 + 6;
        int by0 = baseBarY0 + 2;
        int by1 = baseBarY1 - 3;

        if (selectingBaseArea) {
            String cancelLabel = Lang.s("common.cancel");
            bbClearX1 = this.width - 8;
            bbClearX0 = bbClearX1 - this.font.width(cancelLabel) - 10;
            drawMiniButton(g, bbClearX0, bbClearX1, by0, by1, cancelLabel,
                    0xFF5A2A2A, 0xFF7A3838, mouseX, mouseY);

            String coordsLabel = Lang.s("area.btn_coords");
            bbCoordsX1 = bbClearX0 - 4;
            bbCoordsX0 = bbCoordsX1 - this.font.width(coordsLabel) - 10;
            drawMiniButton(g, bbCoordsX0, bbCoordsX1, by0, by1, coordsLabel,
                    0xFF1F7A4D, 0xFF2AA367, mouseX, mouseY);

            String hint = Lang.s("base.select_hint");
            if (this.font.width(hint) > bbCoordsX0 - 14) {
                hint = Lang.s("base.select_hint_short");
            }
            g.text(this.font, hint, 8, cy, 0xFF50E088, true);
            return;
        }

        int rx = this.width - 8;

        String clearTxt = Lang.s("base.bar.clear");
        bbClearX1 = rx;
        bbClearX0 = bbClearX1 - this.font.width(clearTxt) - 10;
        drawMiniButton(g, bbClearX0, bbClearX1, by0, by1, clearTxt, 0xFF5A2A2A, 0xFF7A3838, mouseX, mouseY);
        rx = bbClearX0 - 4;

        String botTxt = Lang.s("button.bot");
        bbBotX1 = rx;
        bbBotX0 = bbBotX1 - this.font.width(botTxt) - 10;
        drawMiniButton(g, bbBotX0, bbBotX1, by0, by1, botTxt, 0xFF5A3D82, 0xFF7B4FD6, mouseX, mouseY);
        rx = bbBotX0 - 4;

        BaseAreaStore.BaseState base = BaseAreaStore.state();
        String protTxt = Lang.s("base.bar.protect", base.baseProtectBreak ? Lang.s("common.on") : Lang.s("common.off"));
        bbProtX1 = rx;
        bbProtX0 = bbProtX1 - this.font.width(protTxt) - 10;
        drawMiniButton(g, bbProtX0, bbProtX1, by0, by1, protTxt,
                base.baseProtectBreak ? 0xFF1F7A4D : 0xFF262A34,
                base.baseProtectBreak ? 0xFF2AA367 : 0xFF363C4A, mouseX, mouseY);
        rx = bbProtX0 - 4;

        String scanTxt = Lang.s("base.bar.scan");
        bbScanX1 = rx;
        bbScanX0 = bbScanX1 - this.font.width(scanTxt) - 10;
        drawMiniButton(g, bbScanX0, bbScanX1, by0, by1, scanTxt, 0xFF28557A, 0xFF3674A6, mouseX, mouseY);
        rx = bbScanX0 - 4;

        String r50Txt = Lang.s("base.btn.r50");
        bbR50X1 = rx;
        bbR50X0 = bbR50X1 - this.font.width(r50Txt) - 10;
        drawMiniButton(g, bbR50X0, bbR50X1, by0, by1, r50Txt, 0xFF28557A, 0xFF3674A6, mouseX, mouseY);
        rx = bbR50X0 - 4;

        String coordsTxt = Lang.s("area.btn_coords");
        bbCoordsX1 = rx;
        bbCoordsX0 = bbCoordsX1 - this.font.width(coordsTxt) - 10;
        drawMiniButton(g, bbCoordsX0, bbCoordsX1, by0, by1, coordsTxt, 0xFF2E384D, 0xFF42516E, mouseX, mouseY);
        rx = bbCoordsX0 - 4;

        String selTxt = Lang.s("base.bar.select");
        bbSelectX1 = rx;
        bbSelectX0 = bbSelectX1 - this.font.width(selTxt) - 10;
        drawMiniButton(g, bbSelectX0, bbSelectX1, by0, by1, selTxt, 0xFF1F7A4D, 0xFF2AA367, mouseX, mouseY);

        int zCount = BaseAreaStore.zonesForDimension(dimensionId).size();
        String summary = Lang.s("base.bar.summary", zCount, base.beds.size(), base.portals.size());
        int maxW = bbSelectX0 - 14;
        if (maxW > 20) {
            g.text(this.font, fitText(summary, maxW), 8, cy, 0xFF7CE8A8, true);
        }
    }

    private void drawMiniButton(GuiGraphicsExtractor g, int x0, int x1, int y0, int y1,
                                String text, int bg, int bgHover, int mouseX, int mouseY) {
        boolean hover = mouseX >= x0 && mouseX < x1 && mouseY >= y0 && mouseY < y1;
        g.fill(x0, y0, x1, y1, 0xFF5A6074);
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, hover ? bgHover : bg);
        g.text(this.font, text, x0 + 5, y0 + 4, 0xFFFFFFFF, true);
    }

    private void drawContainerPins(GuiGraphicsExtractor g, String dimensionId,
                                   double mapCX, double mapCY,
                                   int minCx, int maxCx, int minCz, int maxCz,
                                   int mouseX, int mouseY, boolean inMap) {
        List<ContainerDatabase.ContainerEntry> visible = ContainerDatabase.inChunkRange(dimensionId, minCx, maxCx, minCz, maxCz);
        if (visible.isEmpty()) {
            return;
        }
        Map<Long, List<ContainerDatabase.ContainerEntry>> grouped = new LinkedHashMap<>();
        for (ContainerDatabase.ContainerEntry e : visible) {
            if (ContainerDatabase.isSecondaryHalf(e)) {
                continue;
            }
            if (!MapPinFilter.matches(e)) {
                continue;
            }
            long colKey = (((long) e.x()) << 32) | (e.z() & 0xFFFFFFFFL);
            grouped.computeIfAbsent(colKey, k -> new ArrayList<>()).add(e);
        }

        int pinR = Math.max((int) Math.round(2.5 * dev),
                Math.min((int) Math.round(5.0 * dev), (int) Math.round((scale * 0.5 + 2.5) * dev)));
        int outline = Math.max(1, (int) Math.round(dev));
        int innerDot = Math.max(1, (int) Math.round(dev));
        int hitR = Math.max(pinR + outline, (int) Math.round(5.0 * dev));
        int pad = (int) Math.round(16.0 * dev);
        double mxDev = mouseX * dev;
        double myDev = mouseY * dev;

        List<PinGroup> pins = new ArrayList<>(grouped.size());
        PinGroup bestHover = null;
        double bestDistSq = Double.MAX_VALUE;

        for (List<ContainerDatabase.ContainerEntry> col : grouped.values()) {
            ContainerDatabase.ContainerEntry top = col.get(0);
            for (int i = 1; i < col.size(); i++) {
                ContainerDatabase.ContainerEntry cand = col.get(i);
                if (cand.opened() != top.opened()) {
                    if (cand.opened()) {
                        top = cand;
                    }
                } else if (cand.y() > top.y()) {
                    top = cand;
                }
            }
            int sxDev = (int) Math.round((mapCX + (top.x() + 0.5 - centerX) * scale) * dev);
            int syDev = (int) Math.round((mapCY + (top.z() + 0.5 - centerZ) * scale) * dev);
            if (sxDev < clipX0 - pad || sxDev > clipX1 + pad || syDev < clipY0 - pad || syDev > clipY1 + pad) {
                continue;
            }
            PinGroup pg = new PinGroup(top, col.size(), sxDev, syDev);
            pins.add(pg);

            if (inMap && Math.abs(mxDev - sxDev) <= hitR && Math.abs(myDev - syDev) <= hitR) {
                double dx = mxDev - sxDev;
                double dy = myDev - syDev;
                double d2 = dx * dx + dy * dy;
                if (d2 < bestDistSq) {
                    bestDistSq = d2;
                    bestHover = pg;
                }
            }
        }

        for (PinGroup pg : pins) {
            int sxDev = pg.sxDev();
            int syDev = pg.syDev();
            boolean isHovered = pg == bestHover;
            int color = ContainerDatabase.colorFor(pg.top());
            int outlineColor = isHovered ? 0xFFFFFFFF : 0xE0000000;
            fillI(g, sxDev - pinR - outline, syDev - pinR - outline,
                    sxDev + pinR + outline, syDev + pinR + outline, outlineColor);
            fillI(g, sxDev - pinR, syDev - pinR, sxDev + pinR, syDev + pinR, color);
            if (!pg.top().opened()) {
                fillI(g, sxDev - innerDot, syDev - innerDot, sxDev + innerDot, syDev + innerDot, 0xFF14161C);
            }
            if (pg.count() > 1 && scale >= 0.75) {
                String badge = String.valueOf(pg.count());
                int bx = sxDev + pinR;
                int by = syDev + pinR - (int) Math.round(3.0 * dev);
                int bwDev = (int) Math.round(this.font.width(badge) * dev);
                fillI(g, bx - (int) Math.round(2.0 * dev), by - (int) Math.round(dev),
                        bx + bwDev + (int) Math.round(dev), by + (int) Math.round(9.0 * dev), 0xE014161C);
                g.pose().pushMatrix();
                g.pose().translate(bx, by);
                g.pose().scale((float) dev, (float) dev);
                g.text(this.font, badge, 0, 0, 0xFFFFFFFF, false);
                g.pose().popMatrix();
            }
        }
        hoveredPin = bestHover;
    }

    private void drawPinTooltip(GuiGraphicsExtractor g, PinGroup pin, int mouseX, int mouseY) {
        ContainerDatabase.ContainerEntry e = pin.top();
        ContainerDatabase.ContainerEntry partner = ContainerDatabase.partnerOf(e);
        boolean dbl = partner != null && e.slotCount() == 27 && partner.slotCount() == 27;

        List<String> lines = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();

        String title = e.displayTitle() + (dbl ? " (" + Lang.s("viewer.double") + ")" : "");
        lines.add(title);
        colors.add(0xFFFFFFFF);

        if (e.opened()) {
            int filled = dbl ? (e.filledSlots() + partner.filledSlots()) : e.filledSlots();
            int total = dbl ? 54 : e.slotCount();
            lines.add("X:" + e.x() + " Y:" + e.y() + " Z:" + e.z() + "  •  " + filled + "/" + total);
            colors.add(0xFF9AA0B0);
        } else {
            lines.add("X:" + e.x() + " Y:" + e.y() + " Z:" + e.z() + "  •  " + Lang.s("db.unopened_tag"));
            colors.add(0xFFFFD070);
        }

        if (pin.count() > 1) {
            lines.add(Lang.s("map.pin.stack", pin.count()));
            colors.add(0xFFFFD070);
        }
        lines.add(Lang.s("map.pin.click"));
        colors.add(0xFF70FF90);

        drawSimpleTooltip(g, lines, colors, mouseX, mouseY);
    }

    private void drawTerrainTextured(GuiGraphicsExtractor g, String dimensionId,
                                     double mapCX, double mapCY, int minCx, int maxCx, int minCz, int maxCz) {
        double pxPerBlock = scale * dev;
        int lodIdx = pxPerBlock >= 0.5 ? 0 : (pxPerBlock >= 0.25 ? 1 : 2);
        var regionKeys = ProjectMap.regionKeys(dimensionId);
        int rMinX = minCx >> 4;
        int rMaxX = maxCx >> 4;
        int rMinZ = minCz >> 4;
        int rMaxZ = maxCz >> 4;
        double originX = rMinX * 256.0;
        double originZ = rMinZ * 256.0;
        double offX = (mapCX + (originX - centerX) * scale) * dev;
        double offY = (mapCY + (originZ - centerZ) * scale) * dev;
        if (scale == targetScale) {
            offX = Math.round(offX);
            offY = Math.round(offY);
        }

        g.pose().pushMatrix();
        g.pose().translate((float) offX, (float) offY);
        float texScale = (float) pxPerBlock;
        g.pose().scale(texScale, texScale);
        for (int rz = rMinZ; rz <= rMaxZ; rz++) {
            int relZ = (rz - rMinZ) * 256;
            for (int rx = rMinX; rx <= rMaxX; rx++) {
                if (!regionKeys.contains(MapCache.key(rx, rz))) {
                    continue;
                }
                MapTextures.Lod lod = MapTextures.acquire(dimensionId, rx, rz, lodIdx, frame, false);
                if (lod == null) {
                    continue;
                }
                int relX = (rx - rMinX) * 256;
                int size = lod.size;
                g.blit(RenderPipelines.GUI_TEXTURED, lod.id, relX, relZ, 0, 0, 256, 256,
                        size, size, size, size);
            }
        }
        g.pose().popMatrix();
    }

    private void updateZone(Minecraft mc, ClientLevel level, LocalPlayer player) {
        int effR = Math.max(2, mc.options.getEffectiveRenderDistance());
        int scanR = effR + 1;
        long effRSq = (long) effR * effR;
        int pcx = (int) Math.floor(player.getX() / 16.0);
        int pcz = (int) Math.floor(player.getZ() / 16.0);
        int side = scanR * 2 + 1;
        if (zoneGrid.length != side * side) {
            zoneGrid = new boolean[side * side];
        } else {
            Arrays.fill(zoneGrid, false);
        }
        zoneMinX = pcx - scanR;
        zoneMinZ = pcz - scanR;
        zoneSide = side;
        zoneCount = 0;

        for (int iz = 0; iz < side; iz++) {
            int dz = iz - scanR;
            int cz = zoneMinZ + iz;
            int rowOff = iz * side;
            int runStart = Integer.MIN_VALUE;
            for (int ix = 0; ix <= side; ix++) {
                boolean loaded = false;
                if (ix < side) {
                    int dx = ix - scanR;
                    long lx = Math.max(0, Math.abs(dx) - 2);
                    long lz = Math.max(0, Math.abs(dz) - 2);
                    if (lx * lx + lz * lz < effRSq && isLoaded(level, zoneMinX + ix, cz)) {
                        loaded = true;
                        zoneGrid[rowOff + ix] = true;
                    }
                }
                if (loaded && runStart == Integer.MIN_VALUE) {
                    runStart = zoneMinX + ix;
                } else if (!loaded && runStart != Integer.MIN_VALUE) {
                    if (zoneCount == zoneX0.length) {
                        int n = zoneCount * 2;
                        zoneX0 = Arrays.copyOf(zoneX0, n);
                        zoneX1 = Arrays.copyOf(zoneX1, n);
                        zoneZ = Arrays.copyOf(zoneZ, n);
                    }
                    zoneX0[zoneCount] = runStart;
                    zoneX1[zoneCount] = zoneMinX + ix;
                    zoneZ[zoneCount] = cz;
                    zoneCount++;
                    runStart = Integer.MIN_VALUE;
                }
            }
        }
    }

    private static boolean isLoaded(ClientLevel level, int cx, int cz) {
        var chunk = level.getChunk(cx, cz);
        return chunk instanceof LevelChunk && !(chunk instanceof EmptyLevelChunk);
    }

    private void addVisible(int cx, int cz, int[] colors) {
        if (visCount == visCx.length) {
            int n = visCount * 2;
            visCx = Arrays.copyOf(visCx, n);
            visCz = Arrays.copyOf(visCz, n);
            visCol = Arrays.copyOf(visCol, n);
        }
        visCx[visCount] = cx;
        visCz[visCount] = cz;
        visCol[visCount] = colors;
        visCount++;
    }

    private void fillDev(GuiGraphicsExtractor g, double x0, double y0, double x1, double y1, int color) {
        int ix0 = (int) Math.round(x0);
        int iy0 = (int) Math.round(y0);
        int ix1 = (int) Math.round(x1);
        int iy1 = (int) Math.round(y1);
        if (ix1 <= ix0 && x1 > x0) {
            ix1 = ix0 + 1;
        }
        if (iy1 <= iy0 && y1 > y0) {
            iy1 = iy0 + 1;
        }
        fillI(g, ix0, iy0, ix1, iy1, color);
    }

    private void fillI(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int color) {
        int ax0 = Math.max(x0, clipX0);
        int ay0 = Math.max(y0, clipY0);
        int ax1 = Math.min(x1, clipX1);
        int ay1 = Math.min(y1, clipY1);
        if (ax1 > ax0 && ay1 > ay0) {
            g.fill(ax0, ay0, ax1, ay1, color);
        }
    }

    private void drawChunkDiffOverlay(GuiGraphicsExtractor g, String dimensionId, double mapCX, double mapCY,
                                      int minCx, int maxCx, int minCz, int maxCz, double dev) {
        if ((maxCx - minCx + 1) * (maxCz - minCz + 1) > 4096) {
            return;
        }
        ChunkBlockDiffTracker tracker = ChunkBlockDiffTracker.get();
        int blockPx = Math.max(1, (int) Math.ceil(scale * dev));
        for (int cz = minCz; cz <= maxCz; cz++) {
            for (int cx = minCx; cx <= maxCx; cx++) {
                byte[] mask = tracker.getColumnMask(dimensionId, cx, cz);
                if (mask == null) {
                    continue;
                }
                int baseBx = cx << 4;
                int baseBz = cz << 4;
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        byte code = mask[(lz << 4) | lx];
                        if (code == 0) {
                            continue;
                        }
                        int col = switch (code) {
                            case 3 -> 0xCCFF3B4E;
                            case 2 -> 0xBB2ECC71;
                            default -> 0xBBF59E0B;
                        };
                        int sx0 = (int) Math.round((mapCX + (baseBx + lx - centerX) * scale) * dev);
                        int sy0 = (int) Math.round((mapCY + (baseBz + lz - centerZ) * scale) * dev);
                        fillI(g, sx0, sy0, sx0 + blockPx, sy0 + blockPx, col);
                    }
                }
            }
        }
    }

    private void drawHeatmapOverlay(GuiGraphicsExtractor g, String dimensionId, double mapCX, double mapCY,
                                    int minCx, int maxCx, int minCz, int maxCz, double dev) {
        Map<Long, Integer> heat = BaseFinder.forDimension(dimensionId);
        if (heat.isEmpty()) {
            return;
        }
        double ppc = 16.0 * scale * dev;
        for (var e : heat.entrySet()) {
            long key = e.getKey();
            int cx = MapCache.keyX(key);
            int cz = MapCache.keyZ(key);
            if (cx < minCx || cx > maxCx || cz < minCz || cz > maxCz) {
                continue;
            }
            int score = e.getValue();
            int col = score >= 60 ? 0x88FF2828 : (score >= 25 ? 0x66FF8820 : 0x44FFE040);
            int x0 = (int) Math.round((mapCX + (cx * 16.0 - centerX) * scale) * dev);
            int y0 = (int) Math.round((mapCY + (cz * 16.0 - centerZ) * scale) * dev);
            int x1 = Math.max(x0 + 1, (int) Math.round(x0 + ppc));
            int y1 = Math.max(y0 + 1, (int) Math.round(y0 + ppc));
            fillI(g, x0, y0, x1, y1, col);
        }
    }

    private void drawPredictedStructures(GuiGraphicsExtractor g,
                                         String dimensionId, double mapCX, double mapCY,
                                         int minCx, int maxCx, int minCz, int maxCz,
                                         int mouseX, int mouseY, boolean inMap) {
        ChunkVaultSettings s = ChunkVaultSettings.get();
        int qMinCx;
        int qMaxCx;
        int qMinCz;
        int qMaxCz;
        if (AreaPlan.isActive() && dimensionId.equals(AreaPlan.dimension())) {
            qMinCx = AreaPlan.minCx();
            qMaxCx = AreaPlan.maxCx();
            qMinCz = AreaPlan.minCz();
            qMaxCz = AreaPlan.maxCz();
        } else {
            int centerCx = (minCx + maxCx) >> 1;
            int centerCz = (minCz + maxCz) >> 1;
            int halfX = Math.min(256, Math.max(64, (maxCx - minCx) / 2 + 64));
            int halfZ = Math.min(256, Math.max(64, (maxCz - minCz) / 2 + 64));
            qMinCx = Math.floorDiv(centerCx - halfX, 64) * 64;
            qMaxCx = Math.floorDiv(centerCx + halfX + 63, 64) * 64;
            qMinCz = Math.floorDiv(centerCz - halfZ, 64) * 64;
            qMaxCz = Math.floorDiv(centerCz + halfZ + 63, 64) * 64;
        }
        List<SeedStructureLocator.PredictedStructure> list = SeedStructureLocator.get().query(
                s.autopilotStructureSeed(), s.autopilotEndCitySalt(), dimensionId,
                qMinCx, qMaxCx, qMinCz, qMaxCz, s.autopilotStructureType());
        if (list.isEmpty()) {
            return;
        }
        int r = Math.max(3, (int) Math.round(4.5 * dev));
        int borderW = Math.max(1, (int) Math.round(1.5 * dev));
        int hitR = Math.max(r + borderW + 2, (int) Math.round(6.5 * dev));
        int pad = r + borderW + 4;
        double mxDev = mouseX * dev;
        double myDev = mouseY * dev;
        SeedStructureLocator.PredictedStructure best = null;
        boolean bestVisited = false;
        double bestDistSq = Double.MAX_VALUE;
        for (int i = 0; i < list.size(); i++) {
            SeedStructureLocator.PredictedStructure st = list.get(i);
            int sxDev = (int) Math.round((mapCX + (st.blockX() + 0.5 - centerX) * scale) * dev);
            int syDev = (int) Math.round((mapCY + (st.blockZ() + 0.5 - centerZ) * scale) * dev);
            if (sxDev < clipX0 - pad || sxDev > clipX1 + pad || syDev < clipY0 - pad || syDev > clipY1 + pad) {
                continue;
            }
            boolean visited = ProjectMap.hasChunk(dimensionId, st.chunkX(), st.chunkZ())
                    || ProjectMap.hasChunk(dimensionId, st.blockX() >> 4, st.blockZ() >> 4);
            if (inMap && Math.abs(mxDev - sxDev) <= hitR && Math.abs(myDev - syDev) <= hitR) {
                double dx = mxDev - sxDev;
                double dy = myDev - syDev;
                double d2 = dx * dx + dy * dy;
                if (d2 < bestDistSq) {
                    bestDistSq = d2;
                    best = st;
                    bestVisited = visited;
                }
            }
            int fillCol = visited ? 0x9950D070 : 0xFFFF55FF;
            int borderCol = visited ? 0xCC1E4A28 : 0xFFFFD040;
            drawDiamondDev(g, sxDev, syDev, r, borderW, borderCol, fillCol);
        }
        if (best != null) {
            int sxDev = (int) Math.round((mapCX + (best.blockX() + 0.5 - centerX) * scale) * dev);
            int syDev = (int) Math.round((mapCY + (best.blockZ() + 0.5 - centerZ) * scale) * dev);
            int fillCol = bestVisited ? 0xCC60E888 : 0xFFFF77FF;
            drawDiamondDev(g, sxDev, syDev, r + 1, borderW, 0xFFFFFFFF, fillCol);
            hoveredStructure = best;
            hoveredStructureVisited = bestVisited;
        }
    }

    private void drawDiamondDev(GuiGraphicsExtractor g, int cx, int cy, int r, int borderW, int borderCol, int fillCol) {
        int outer = r + borderW;
        for (int dy = -outer; dy <= outer; dy++) {
            int span = outer - Math.abs(dy);
            fillI(g, cx - span, cy + dy, cx + span + 1, cy + dy + 1, borderCol);
        }
        for (int dy = -r; dy <= r; dy++) {
            int span = r - Math.abs(dy);
            fillI(g, cx - span, cy + dy, cx + span + 1, cy + dy + 1, fillCol);
        }
    }

    private void drawNetherPathOverlay(GuiGraphicsExtractor g, double mapCX, double mapCY,
                                       double pcx, double pcy, double dev, List<Vec3> path) {
        int lineW = Math.max(2, (int) Math.round(1.5 * dev));
        double prevX = pcx;
        double prevY = pcy;
        for (int i = 0; i < path.size(); i++) {
            Vec3 wp = path.get(i);
            double wx = (mapCX + (wp.x - centerX) * scale) * dev;
            double wy = (mapCY + (wp.z - centerZ) * scale) * dev;
            drawDevLine(g, prevX, prevY, wx, wy, lineW, 0xEEFF9030);
            int r = Math.max(1, (int) Math.round(1.5 * dev));
            int ix = (int) Math.round(wx);
            int iy = (int) Math.round(wy);
            fillI(g, ix - r, iy - r, ix + r + 1, iy + r + 1, 0xFF38D8FF);
            prevX = wx;
            prevY = wy;
        }
    }

    private void drawRouteOverlay(GuiGraphicsExtractor g, double mapCX, double mapCY,
                                  double pcx, double pcy, double dev) {
        List<BlockPos> wps = RoutePlanner.get().previewWaypoints(25);
        if (wps.isEmpty()) {
            return;
        }
        int lineW = Math.max(1, (int) Math.round(dev));
        double prevX = pcx;
        double prevY = pcy;
        boolean startFromPlayer = GhastAutopilot.get().isActive() || ElytraAutopilot.get().isActive();
        for (int i = 0; i < wps.size(); i++) {
            BlockPos wp = wps.get(i);
            double wx = (mapCX + (wp.getX() + 0.5 - centerX) * scale) * dev;
            double wy = (mapCY + (wp.getZ() + 0.5 - centerZ) * scale) * dev;
            if (i > 0 || startFromPlayer) {
                drawDevLine(g, prevX, prevY, wx, wy, lineW, 0xAA70FF90);
            }
            prevX = wx;
            prevY = wy;
        }
        BlockPos cur = GhastAutopilot.get().isActive() ? GhastAutopilot.get().currentTarget() : (ElytraAutopilot.get().isActive() ? ElytraAutopilot.get().currentTarget() : null);
        if (cur == null) {
            cur = wps.get(0);
        }
        int tx = (int) Math.round((mapCX + (cur.getX() + 0.5 - centerX) * scale) * dev);
        int ty = (int) Math.round((mapCY + (cur.getZ() + 0.5 - centerZ) * scale) * dev);
        int r = Math.max(2, (int) Math.round(2.5 * dev));
        fillI(g, tx - r - 1, ty - r - 1, tx + r + 1, ty + r + 1, 0xE0000000);
        fillI(g, tx - r, ty - r, tx + r, ty + r, 0xFFFFD070);
    }

    private void drawDevLine(GuiGraphicsExtractor g, double x0, double y0, double x1, double y1, int thickness, int color) {
        int pad = thickness + 2;
        if ((x0 < clipX0 - pad && x1 < clipX0 - pad)
                || (x0 > clipX1 + pad && x1 > clipX1 + pad)
                || (y0 < clipY0 - pad && y1 < clipY0 - pad)
                || (y0 > clipY1 + pad && y1 > clipY1 + pad)) {
            return;
        }
        int half = thickness / 2;
        if (Math.abs(x1 - x0) < 0.75) {
            int ix = (int) Math.round((x0 + x1) * 0.5);
            int iy0 = (int) Math.round(Math.min(y0, y1));
            int iy1 = (int) Math.round(Math.max(y0, y1));
            fillI(g, ix - half, iy0 - half, ix - half + thickness, iy1 - half + thickness, color);
            return;
        }
        if (Math.abs(y1 - y0) < 0.75) {
            int iy = (int) Math.round((y0 + y1) * 0.5);
            int ix0 = (int) Math.round(Math.min(x0, x1));
            int ix1 = (int) Math.round(Math.max(x0, x1));
            fillI(g, ix0 - half, iy - half, ix1 - half + thickness, iy - half + thickness, color);
            return;
        }
        double dx = x1 - x0;
        double dy = y1 - y0;
        double len = Math.hypot(dx, dy);
        if (len < 1.0) {
            return;
        }
        g.pose().pushMatrix();
        g.pose().translate((float) x0, (float) y0);
        g.pose().rotate((float) Math.atan2(dy, dx));
        g.fill(0, -half, (int) Math.ceil(len), -half + thickness, color);
        g.pose().popMatrix();
    }

    private void drawArrow(GuiGraphicsExtractor g, double cx, double cy, double fx, double fy, double len) {
        if (cx < clipX0 - len || cx > clipX1 + len || cy < clipY0 - len || cy > clipY1 + len) {
            return;
        }
        double wid = len * 0.72;
        double tipU = len;
        double backU = -0.8 * len;
        double notchU = -0.3 * len;
        double reach = len + 3;
        int xMin = (int) Math.floor(cx - reach);
        int xMax = (int) Math.ceil(cx + reach);
        int yMin = (int) Math.floor(cy - reach);
        int yMax = (int) Math.ceil(cy + reach);
        for (int iy = yMin; iy <= yMax; iy++) {
            int runStart = xMin;
            int runClass = 0;
            for (int ix = xMin; ix <= xMax + 1; ix++) {
                int cls = 0;
                if (ix <= xMax) {
                    double px = ix + 0.5 - cx;
                    double py = iy + 0.5 - cy;
                    double u = px * fx + py * fy;
                    double v = -px * fy + py * fx;
                    if (u > backU - 2 && u < tipU + 2 && Math.abs(v) < wid + 2) {
                        if (inTri(u, v, tipU, 0, backU, wid, notchU, 0)
                                || inTri(u, v, tipU, 0, notchU, 0, backU, -wid)) {
                            cls = 2;
                        } else {
                            double d = Math.min(
                                    Math.min(segDist(u, v, tipU, 0, backU, wid), segDist(u, v, backU, wid, notchU, 0)),
                                    Math.min(segDist(u, v, notchU, 0, backU, -wid), segDist(u, v, backU, -wid, tipU, 0)));
                            if (d <= 1.1) {
                                cls = 1;
                            }
                        }
                    }
                }
                if (cls != runClass) {
                    if (runClass != 0) {
                        fillI(g, runStart, iy, ix, iy + 1, runClass == 2 ? 0xFFFFFFFF : 0xE0000000);
                    }
                    runStart = ix;
                    runClass = cls;
                }
            }
        }
    }

    private static boolean inTri(double px, double py, double ax, double ay, double bx, double by,
                                 double cx, double cy) {
        double d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by);
        double d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy);
        double d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay);
        boolean neg = d1 < 0 || d2 < 0 || d3 < 0;
        boolean pos = d1 > 0 || d2 > 0 || d3 > 0;
        return !(neg && pos);
    }

    private static double segDist(double px, double py, double ax, double ay, double bx, double by) {
        double dx = bx - ax;
        double dy = by - ay;
        double t = ((px - ax) * dx + (py - ay) * dy) / (dx * dx + dy * dy);
        t = Math.max(0, Math.min(1, t));
        double qx = ax + t * dx - px;
        double qy = ay + t * dy - py;
        return Math.sqrt(qx * qx + qy * qy);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (filterPanelOpen && event.isEscape()) {
            filterPanelOpen = false;
            unfocusFilterSearch();
            return true;
        }
        if (filterSearchBox != null && filterSearchBox.isFocused() && filterSearchBox.canConsumeInput()) {
            return super.keyPressed(event);
        }
        if (!(this.getFocused() instanceof EditBox eb && eb.canConsumeInput())) {
            int key = event.key();
            if (key == InputConstants.KEY_EQUALS || key == InputConstants.KEY_ADD) {
                zoomCenter(1.25);
                return true;
            }
            if (key == InputConstants.KEY_MINUS || key == 333) {
                zoomCenter(0.8);
                return true;
            }
            if (System.currentTimeMillis() - openedAtMs >= 180L) {
                if (ChunkVaultClient.matchesOpenMap(event)) {
                    this.onClose();
                    return true;
                }
                if (ChunkVaultClient.matchesToggleRecord(event)) {
                    toggleRecording();
                    return true;
                }
                if (ChunkVaultClient.matchesToggleHud(event)) {
                    boolean on = AreaPlan.toggleHud();
                    showToast(Lang.s("area.btn_hud", on ? Lang.s("common.on") : Lang.s("common.off")));
                    return true;
                }
                if (ChunkVaultClient.matchesToggleMinimap(event)) {
                    boolean on = !ChunkVaultSettings.get().minimapEnabled();
                    ChunkVaultSettings.get().setMinimapEnabled(on);
                    showToast(Lang.s("minimap.toggle_msg", on ? Lang.s("common.on") : Lang.s("common.off")));
                    return true;
                }
                if (ChunkVaultClient.matchesToggleAutopilot(event)) {
                    ChunkVaultClient.toggleAutopilot();
                    return true;
                }
                if (ChunkVaultClient.matchesStopAutopilot(event)) {
                    ChunkVaultClient.stopAutopilotWithFeedback();
                    return true;
                }
                if (ChunkVaultClient.matchesCvGoto(event)) {
                    Minecraft.getInstance().setScreenAndShow(new GotoCoordsScreen(this));
                    return true;
                }
                if (ChunkVaultClient.matchesToggleDiffHighlight(event)) {
                    boolean on = !ChunkVaultSettings.get().highlightChunkChanges();
                    ChunkVaultSettings.get().setHighlightChunkChanges(on);
                    showToast(Lang.s("diff.toggle_msg", on ? Lang.s("common.on") : Lang.s("common.off")));
                    return true;
                }
                if (ChunkVaultClient.matchesOpenBot(event)) {
                    Minecraft.getInstance().setScreenAndShow(new BotScreen(this));
                    return true;
                }
            }
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        double mx = event.x();
        double my = event.y();

        if (ctxMenuOpen) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT
                    && mx >= ctxMenuX0 && mx < ctxMenuX0 + ctxMenuW
                    && my >= ctxMenuY0 && my < ctxMenuY0 + ctxMenuH) {
                int idx = (int) Math.floor((my - (ctxMenuY0 + CTX_HEADER_H + 2)) / CTX_ITEM_H);
                if (idx >= 0 && idx < ctxItems.size()) {
                    UiSound.click();
                    String id = ctxItems.get(idx).id();
                    ctxMenuOpen = false;
                    switch (id) {
                        case "fly" -> {
                            if (ElytraAutopilot.get().startGoto(ctxBlockX, null, ctxBlockZ, false)) {
                                Minecraft.getInstance().setScreenAndShow(null);
                            }
                        }
                        case "fly_land" -> {
                            if (ElytraAutopilot.get().startGoto(ctxBlockX, null, ctxBlockZ, true)) {
                                Minecraft.getInstance().setScreenAndShow(null);
                            }
                        }
                        case "base_r64" -> {
                            Minecraft mc = Minecraft.getInstance();
                            String dim = mc.level != null ? mc.level.dimension().identifier().toString() : "minecraft:overworld";
                            BaseAreaStore.BaseZone added = BaseAreaStore.addZoneRadius(dim, null, ctxBlockX, ctxBlockZ, 64);
                            if (added != null) {
                                showToast(Lang.s("base.toast.added", added.name()));
                                if (ChunkVaultSettings.get().botAutoScanBase()) {
                                    BaseScanner.scanNow(mc, false);
                                }
                            }
                        }
                        case "forest_here" -> {
                            Minecraft mc = Minecraft.getInstance();
                            int wy = mc.player != null ? (int) Math.floor(mc.player.getY()) : 64;
                            BlockPos pos = new BlockPos(ctxBlockX, wy, ctxBlockZ);
                            BaseAreaStore.state().setManualForestPos(pos);
                            BaseAreaStore.activeForestTarget = pos;
                            showToast(Lang.s("bot.toast.forest_set", ctxBlockX, ctxBlockZ));
                        }
                        case "add_wp" -> {
                            Minecraft mc = Minecraft.getInstance();
                            String dim = mc.level != null ? mc.level.dimension().identifier().toString() : "minecraft:overworld";
                            int wy = mc.player != null ? (int) Math.floor(mc.player.getY()) : 64;
                            mc.setScreenAndShow(new WaypointEditScreen(this, dim, ctxBlockX, wy, ctxBlockZ));
                        }
                        case "edit_wp" -> {
                            if (ctxWaypoint != null) {
                                Minecraft.getInstance().setScreenAndShow(new WaypointEditScreen(this, ctxWaypoint));
                            }
                        }
                        case "delete_wp" -> {
                            if (ctxWaypoint != null) {
                                WaypointStore.remove(ctxWaypoint.id());
                                showToast(Lang.s("wp.deleted", ctxWaypoint.name()));
                            }
                        }
                        case "copy" -> {
                            Minecraft.getInstance().keyboardHandler.setClipboard(ctxBlockX + " " + ctxBlockZ);
                            showToast(Lang.s("map.ctx.copied", ctxBlockX, ctxBlockZ));
                        }
                        case "center" -> recenterOnPlayer();
                        case "stop" -> {
                            ChunkVaultClient.stopAutopilot();
                            showToast(Lang.s("autopilot.elytra.stopped"));
                        }
                    }
                }
                return true;
            }
            if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
                boolean inAreaBar = areaBarY1 > areaBarY0 && my >= areaBarY0 && my < areaBarY1;
                boolean inBaseBar = baseBarY1 > baseBarY0 && my >= baseBarY0 && my < baseBarY1;
                boolean inFilter = filterPanelOpen && fpX1 > fpX0 && mx >= fpX0 && mx < fpX1 && my >= fpY0 && my < fpY1;
                if (my >= TOP_BAR && my < this.height - BOTTOM_BAR && !inAreaBar && !inBaseBar && !inFilter) {
                    UiSound.click();
                    openContextMenu(mx, my);
                    return true;
                }
            }
            ctxMenuOpen = false;
            return true;
        }

        if (filterPanelOpen && fpX1 > fpX0 && mx >= fpX0 && mx < fpX1 && my >= fpY0 && my < fpY1) {
            return handleFilterPanelClick(event, isDoubleClick);
        }

        unfocusFilterSearch();

        if (mx >= wpBtnX0 && mx < wpBtnX1 && my >= wpBtnY0 && my < wpBtnY1) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                UiSound.click();
                if (filterPanelOpen && wpPanelTab) {
                    filterPanelOpen = false;
                    unfocusFilterSearch();
                } else {
                    filterPanelOpen = true;
                    switchPanelTab(true);
                }
                return true;
            }
        }

        if (mx >= zoomInBtnX0 && mx < zoomInBtnX1 && my >= zoomInBtnY0 && my < zoomInBtnY1) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                UiSound.click();
                zoomCenter(1.25);
                return true;
            }
        }

        if (mx >= zoomOutBtnX0 && mx < zoomOutBtnX1 && my >= zoomOutBtnY0 && my < zoomOutBtnY1) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                UiSound.click();
                zoomCenter(0.8);
                return true;
            }
        }

        if (mx >= followBtnX0 && mx < followBtnX1 && my >= followBtnY0 && my < followBtnY1) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                UiSound.click();
                followPlayer = !followPlayer;
                if (followPlayer) {
                    recenterOnPlayer();
                }
                return true;
            }
        }

        if (filterBtnX1 > filterBtnX0 && mx >= filterBtnX0 && mx < filterBtnX1 && my >= filterBtnY0 && my < filterBtnY1) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                UiSound.click();
                if (filterPanelOpen && !wpPanelTab) {
                    filterPanelOpen = false;
                    unfocusFilterSearch();
                } else {
                    filterPanelOpen = true;
                    switchPanelTab(false);
                }
                return true;
            }
        }

        if (dimBtnX1 > dimBtnX0 && mx >= dimBtnX0 && mx < dimBtnX1 && my >= dimBtnY0 && my < dimBtnY1) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                UiSound.click();
                AreaPlan.toggleDimOutside();
                return true;
            }
        }

        if (pinBtnX1 > pinBtnX0 && mx >= pinBtnX0 && mx < pinBtnX1 && my >= pinBtnY0 && my < pinBtnY1) {
            if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
                UiSound.click();
                showPins = !showPins;
                return true;
            }
            if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
                UiSound.click();
                boolean on = ContainerDatabase.toggleShowUnopened();
                showToast(Lang.s("db.filter_unopened", on ? Lang.s("common.on") : Lang.s("common.off")));
                return true;
            }
        }

        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && my >= btnY0 && my < btnY1) {
            if (mx >= newX0 && mx < newX1) {
                UiSound.click();
                if (recordingBlocks()) {
                    return true;
                }
                Minecraft.getInstance().setScreenAndShow(new NewProjectScreen(this));
                return true;
            }
            if (mx >= expX0 && mx < expX1) {
                UiSound.click();
                if (recordingBlocks()) {
                    return true;
                }
                Minecraft.getInstance().setScreenAndShow(new ExplorerScreen(this));
                return true;
            }
            if (btnX1 > btnX0 && mx >= btnX0 && mx < btnX1) {
                UiSound.click();
                if (PreviewModeState.isInPreviewWorld()) {
                    showToast(Lang.s("preview.record_blocked"));
                    return true;
                }
                toggleRecording();
                return true;
            }
            if (dbX1 > dbX0 && mx >= dbX0 && mx < dbX1) {
                UiSound.click();
                Minecraft.getInstance().setScreenAndShow(new ContainerDatabaseScreen(this));
                return true;
            }
            if (areaX1 > areaX0 && mx >= areaX0 && mx < areaX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                basePanelOpen = false;
                selectingBaseArea = false;
                draggingBaseArea = false;
                if (!AreaPlan.isActive()) {
                    selectingArea = !selectingArea;
                    areaPanelOpen = selectingArea;
                    draggingArea = false;
                } else {
                    areaPanelOpen = !areaPanelOpen;
                    if (!areaPanelOpen) {
                        selectingArea = false;
                        draggingArea = false;
                    }
                }
                return true;
            }
            if (mx >= setX0 && mx < setX1) {
                UiSound.click();
                Minecraft.getInstance().setScreenAndShow(new SettingsScreen(this));
                return true;
            }
            if (mx >= baseBtnX0 && mx < baseBtnX1) {
                UiSound.click();
                areaPanelOpen = false;
                selectingArea = false;
                draggingArea = false;
                basePanelOpen = !basePanelOpen;
                if (!basePanelOpen) {
                    selectingBaseArea = false;
                    draggingBaseArea = false;
                }
                return true;
            }
            if (mx >= botBtnX0 && mx < botBtnX1) {
                UiSound.click();
                Minecraft.getInstance().setScreenAndShow(new BotScreen(this));
                return true;
            }
            if (backSrvX1 > backSrvX0 && mx >= backSrvX0 && mx < backSrvX1) {
                UiSound.click();
                PreviewModeState.returnToServer();
                return true;
            }
        }

        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && baseBarY1 > baseBarY0
                && my >= baseBarY0 && my < baseBarY1) {
            Minecraft mc = Minecraft.getInstance();
            String dim = mc.level != null ? mc.level.dimension().identifier().toString() : "minecraft:overworld";
            if (selectingBaseArea) {
                if (bbCoordsX1 > bbCoordsX0 && mx >= bbCoordsX0 && mx < bbCoordsX1) {
                    UiSound.click();
                    mc.setScreenAndShow(new BaseAreaInputScreen(this));
                    return true;
                }
                if (bbClearX1 > bbClearX0 && mx >= bbClearX0 && mx < bbClearX1) {
                    UiSound.click();
                    selectingBaseArea = false;
                    draggingBaseArea = false;
                    return true;
                }
                return true;
            }
            if (bbSelectX1 > bbSelectX0 && mx >= bbSelectX0 && mx < bbSelectX1) {
                UiSound.click();
                selectingBaseArea = true;
                draggingBaseArea = false;
                return true;
            }
            if (bbCoordsX1 > bbCoordsX0 && mx >= bbCoordsX0 && mx < bbCoordsX1) {
                UiSound.click();
                mc.setScreenAndShow(new BaseAreaInputScreen(this));
                return true;
            }
            if (bbR50X1 > bbR50X0 && mx >= bbR50X0 && mx < bbR50X1) {
                UiSound.click();
                if (mc.player != null) {
                    BaseAreaStore.BaseZone added = BaseAreaStore.addZoneRadius(dim, null,
                            (int) Math.floor(mc.player.getX()),
                            (int) Math.floor(mc.player.getZ()), 50);
                    if (added != null) showToast(Lang.s("base.toast.added", added.name()));
                    if (ChunkVaultSettings.get().botAutoScanBase()) BaseScanner.scanNow(mc, false);
                }
                return true;
            }
            if (bbScanX1 > bbScanX0 && mx >= bbScanX0 && mx < bbScanX1) {
                UiSound.click();
                BaseScanner.scanNow(mc, true);
                return true;
            }
            if (bbProtX1 > bbProtX0 && mx >= bbProtX0 && mx < bbProtX1) {
                UiSound.click();
                boolean next = !BaseAreaStore.state().baseProtectBreak;
                BaseAreaStore.state().setBaseProtectBreak(next);
                showToast(Lang.s("base.bar.protect", next ? Lang.s("common.on") : Lang.s("common.off")));
                return true;
            }
            if (bbBotX1 > bbBotX0 && mx >= bbBotX0 && mx < bbBotX1) {
                UiSound.click();
                mc.setScreenAndShow(new BotScreen(this));
                return true;
            }
            if (bbClearX1 > bbClearX0 && mx >= bbClearX0 && mx < bbClearX1) {
                UiSound.click();
                BaseAreaStore.state().clearZonesForDimension(dim);
                showToast(Lang.s("base.toast.cleared"));
                return true;
            }
            return true;
        }

        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && areaBarY1 > areaBarY0
                && my >= areaBarY0 && my < areaBarY1) {
            if (selectingArea) {
                if (abCoordsX1 > abCoordsX0 && mx >= abCoordsX0 && mx < abCoordsX1) {
                    UiSound.click();
                    Minecraft.getInstance().setScreenAndShow(new AreaInputScreen(this));
                    return true;
                }
                if (mx >= abClearX0 && mx < abClearX1) {
                    UiSound.click();
                    selectingArea = false;
                    draggingArea = false;
                    if (!AreaPlan.isActive()) {
                        areaPanelOpen = false;
                    }
                }
                return true;
            }
            if (abPilotX1 > abPilotX0 && mx >= abPilotX0 && mx < abPilotX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                ChunkVaultClient.toggleAutopilot();
                return true;
            }
            if (abHeatX1 > abHeatX0 && mx >= abHeatX0 && mx < abHeatX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                heatmapVisible = !heatmapVisible;
                return true;
            }
            if (abPngX1 > abPngX0 && mx >= abPngX0 && mx < abPngX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                var lvl = Minecraft.getInstance().level;
                String dim = lvl != null ? lvl.dimension().identifier().toString() : "minecraft:overworld";
                MapPngExporter.exportCurrentDimensionAsync(dim, this::showToast);
                return true;
            }
            if (mx >= abRedrawX0 && mx < abRedrawX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                selectingArea = true;
                draggingArea = false;
                return true;
            }
            if (mx >= abClipX0 && mx < abClipX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                AreaPlan.toggleClipToArea();
                return true;
            }
            if (mx >= abTrimX0 && mx < abTrimX1) {
                UiSound.click();
                if (recordingBlocks()) {
                    trimConfirmUntil = 0;
                    return true;
                }
                long now = System.currentTimeMillis();
                if (trimConfirmUntil > now) {
                    trimConfirmUntil = 0;
                    var res = AreaPlan.trimProjectToArea();
                    if (res.removedChunks() == 0 && res.removedContainers() == 0) {
                        showToast(Lang.s("area.trim_empty"));
                    } else {
                        showToast(Lang.s("area.trimmed", res.removedChunks(), res.removedContainers()));
                    }
                } else {
                    trimConfirmUntil = now + 4000;
                }
                return true;
            }
            if (mx >= abHudX0 && mx < abHudX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                AreaPlan.toggleHud();
                return true;
            }
            if (mx >= abAutoX0 && mx < abAutoX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                AreaPlan.toggleAutoStop();
                return true;
            }
            if (mx >= abClearX0 && mx < abClearX1) {
                UiSound.click();
                trimConfirmUntil = 0;
                AreaPlan.clearPlan();
                areaPanelOpen = false;
                showToast(Lang.s("area.cleared"));
                return true;
            }
            return true;
        }

        trimConfirmUntil = 0;

        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
            if (selectingBaseArea) {
                selectingBaseArea = false;
                draggingBaseArea = false;
                return true;
            }
            if (selectingArea) {
                selectingArea = false;
                draggingArea = false;
                if (!AreaPlan.isActive()) {
                    areaPanelOpen = false;
                }
                return true;
            }
            boolean inAreaBar = areaBarY1 > areaBarY0 && my >= areaBarY0 && my < areaBarY1;
            boolean inBaseBar = baseBarY1 > baseBarY0 && my >= baseBarY0 && my < baseBarY1;
            if (inAreaBar && abPilotX1 > abPilotX0 && mx >= abPilotX0 && mx < abPilotX1) {
                UiSound.click();
                Minecraft.getInstance().setScreenAndShow(new SettingsScreen(this, SettingsScreen.TAB_AUTOPILOT));
                return true;
            }
            if (my >= TOP_BAR && my < this.height - BOTTOM_BAR && !inAreaBar && !inBaseBar) {
                UiSound.click();
                openContextMenu(mx, my);
                return true;
            }
            return false;
        }

        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT
                && my >= TOP_BAR && my < this.height - BOTTOM_BAR) {
            if (selectingBaseArea) {
                draggingBaseArea = true;
                double mapCX = this.width / 2.0;
                double mapCY = TOP_BAR + (this.height - TOP_BAR - BOTTOM_BAR) / 2.0;
                baseStartBx = (int) Math.floor(centerX + (mx - mapCX) / scale);
                baseStartBz = (int) Math.floor(centerZ + (my - mapCY) / scale);
                baseEndBx = baseStartBx;
                baseEndBz = baseStartBz;
                return true;
            }
            if (selectingArea && ProjectMap.isOpen()) {
                draggingArea = true;
                areaStartCx = screenToChunkX(mx);
                areaStartCz = screenToChunkZ(my);
                areaEndCx = areaStartCx;
                areaEndCz = areaStartCz;
                return true;
            }
            draggingMap = true;
            dragged = false;
            dragStartX = mx;
            dragStartY = my;
            return true;
        }
        return super.mouseClicked(event, isDoubleClick);
    }

    private boolean recordingBlocks() {
        if (RecordingState.get().isActive()) {
            showToast(Lang.s("toast.stop_first"));
            return true;
        }
        return false;
    }

    private void toggleRecording() {
        if (RecordingState.get().isActive()) {
            var result = ChunkVaultClient.stopRecording();
            if (result != null) {
                showToast(Lang.s("toast.stopped", result.chunks(), result.chests(), result.entities()));
            }
            return;
        }
        if (Minecraft.getInstance().level == null || !ProjectMap.isOpen()) {
            return;
        }
        int captured = ChunkVaultClient.startRecording(ProjectMap.name());
        if (captured >= 0) {
            AutoRecord.setWorld(AutoRecord.serverKey(), ProjectMap.name());
            showToast(Lang.s("toast.started", captured));
        }
    }

    private int drawTopButton(GuiGraphicsExtractor g, int x0, String text, int bg, int bgHover,
                              int mouseX, int mouseY) {
        int x1 = x0 + this.font.width(text) + 14;
        boolean hover = mouseX >= x0 && mouseX < x1 && mouseY >= btnY0 && mouseY < btnY1;
        g.fill(x0, btnY0, x1, btnY1, 0xFFFFFFFF);
        g.fill(x0 + 1, btnY0 + 1, x1 - 1, btnY1 - 1, hover ? bgHover : bg);
        g.text(this.font, text, x0 + 7, 7, 0xFFFFFFFF, true);
        return x1;
    }

    void showToast(String text) {
        toast = text;
        toastUntil = System.currentTimeMillis() + 5000;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingBaseArea) {
            double mapCX = this.width / 2.0;
            double mapCY = TOP_BAR + (this.height - TOP_BAR - BOTTOM_BAR) / 2.0;
            baseEndBx = (int) Math.floor(centerX + (event.x() - mapCX) / scale);
            baseEndBz = (int) Math.floor(centerZ + (event.y() - mapCY) / scale);
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingArea) {
            areaEndCx = screenToChunkX(event.x());
            areaEndCz = screenToChunkZ(event.y());
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingMap) {
            if (!dragged && Math.hypot(event.x() - dragStartX, event.y() - dragStartY) >= 4.0) {
                dragged = true;
                followPlayer = false;
            }
            centerX -= dragX / scale;
            centerZ -= dragY / scale;
            zoomHasPivot = false;
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingBaseArea) {
            draggingBaseArea = false;
            selectingBaseArea = false;
            double mapCX = this.width / 2.0;
            double mapCY = TOP_BAR + (this.height - TOP_BAR - BOTTOM_BAR) / 2.0;
            baseEndBx = (int) Math.floor(centerX + (event.x() - mapCX) / scale);
            baseEndBz = (int) Math.floor(centerZ + (event.y() - mapCY) / scale);
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) {
                String dim = mc.level.dimension().identifier().toString();
                BaseAreaStore.BaseZone added = BaseAreaStore.addZoneFromBlocks(
                        dim, null, baseStartBx, baseStartBz, baseEndBx, baseEndBz);
                basePanelOpen = true;
                if (added != null) {
                    showToast(Lang.s("base.toast.added", added.name()));
                    if (ChunkVaultSettings.get().botAutoScanBase()) {
                        BaseScanner.scanNow(mc, false);
                    }
                }
            }
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingArea) {
            draggingArea = false;
            selectingArea = false;
            areaEndCx = screenToChunkX(event.x());
            areaEndCz = screenToChunkZ(event.y());
            var level = Minecraft.getInstance().level;
            if (level != null && ProjectMap.isOpen()) {
                String dim = level.dimension().identifier().toString();
                AreaPlan.setFromChunks(dim, areaStartCx, areaStartCz, areaEndCx, areaEndCz);
                areaPanelOpen = true;
                showToast(Lang.s("area.set_toast", AreaPlan.totalChunks()));
            }
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingMap) {
            draggingMap = false;
            if (!dragged && hoveredWaypoint != null) {
                Minecraft.getInstance().setScreenAndShow(new WaypointEditScreen(this, hoveredWaypoint));
                return true;
            }
            if (!dragged && hoveredPin != null && ProjectMap.isOpen()) {
                Minecraft mc = Minecraft.getInstance();
                if (mc.level != null) {
                    String dim = mc.level.dimension().identifier().toString();
                    ContainerDatabase.ContainerEntry top = hoveredPin.top();
                    mc.setScreenAndShow(new ContainerViewerScreen(
                            this, dim, top.x(), top.z(), top.key(), MapPinFilter::matches));
                    return true;
                }
            }
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY == 0) {
            return false;
        }
        ctxMenuOpen = false;
        if (filterPanelOpen && fpX1 > fpX0 && mouseX >= fpX0 && mouseX < fpX1 && mouseY >= fpY0 && mouseY < fpY1) {
            if (wpPanelTab) {
                wpScroll = Math.max(0, wpScroll + (scrollY > 0 ? -1 : 1));
            }
            return true;
        }
        if (followPlayer) {
            zoomCenter(scrollY > 0 ? 1.25 : 0.8);
            return true;
        }
        targetScale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, targetScale * (scrollY > 0 ? 1.25 : 0.8)));
        lastScale = targetScale;
        zoomPivotX = mouseX;
        zoomPivotY = mouseY;
        zoomHasPivot = true;
        return true;
    }

    @Override
    public void onClose() {
        if (ctxMenuOpen) {
            ctxMenuOpen = false;
            return;
        }
        if (filterPanelOpen) {
            filterPanelOpen = false;
            unfocusFilterSearch();
            return;
        }
        if (selectingBaseArea) {
            selectingBaseArea = false;
            draggingBaseArea = false;
            return;
        }
        if (selectingArea) {
            selectingArea = false;
            draggingArea = false;
            if (!AreaPlan.isActive()) {
                areaPanelOpen = false;
            }
            return;
        }
        super.onClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}

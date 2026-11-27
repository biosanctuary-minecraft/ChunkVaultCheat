package com.chunkvault.gui;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.GhastAutopilot;
import com.chunkvault.autopilot.RouteMode;
import com.chunkvault.autopilot.RoutePlanner;
import com.chunkvault.autopilot.StructureTargetType;
import com.chunkvault.autopilot.SafetyMonitor;
import com.chunkvault.autopilot.SeedStructureLocator;
import com.chunkvault.state.AreaEtaTracker;
import com.chunkvault.state.AreaPlan;
import com.chunkvault.state.ChunkVaultSettings;
import com.chunkvault.state.RecordingState;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;

import java.util.Locale;

public final class AreaHudOverlay {

    private static final String[] ARROWS = {"↑", "↗", "→", "↘", "↓", "↙", "←", "↖"};

    private AreaHudOverlay() {}

    public static void register() {
        HudElementRegistry.attachElementBefore(
                VanillaHudElements.CHAT,
                Identifier.fromNamespaceAndPath("chunkvault", "area_hud"),
                AreaHudOverlay::extract
        );
    }

    private static void extract(GuiGraphicsExtractor g, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || mc.gui.hud.isHidden()) {
            return;
        }
        if (!ProjectMap.isOpen() || !AreaPlan.isActive() || !AreaPlan.isHudVisible()) {
            return;
        }

        Font font = mc.font;
        int pcx = mc.player.blockPosition().getX() >> 4;
        int pcz = mc.player.blockPosition().getZ() >> 4;
        AreaPlan.Progress prog = AreaPlan.computeProgress(pcx, pcz);
        boolean done = prog.total() > 0 && prog.remaining() == 0;
        boolean recording = RecordingState.get().isActive();

        String title = done ? Lang.s("hud.area_done") : Lang.s("hud.area_title");
        String recBadge = recording ? "● REC" : "";
        String pctText = String.format(Locale.ROOT, "%.1f%%", prog.percent());
        String statsLine = Lang.s("hud.area_stats", prog.recorded(), prog.total(), pctText, prog.remaining());

        String curDim = mc.level.dimension().identifier().toString();
        boolean sameDim = curDim.equals(AreaPlan.dimension());
        ChunkVaultSettings settings = ChunkVaultSettings.get();
        GhastAutopilot auto = GhastAutopilot.get();
        GhastAutopilot.State st = auto.state();
        ElytraAutopilot elytra = ElytraAutopilot.get();
        ElytraAutopilot.State est = elytra.state();
        RoutePlanner planner = RoutePlanner.get();
        boolean structMode = settings.autopilotRouteMode() == RouteMode.STRUCTURES
                && sameDim && settings.autopilotStructureType().requiredDimension().equals(curDim);

        if (structMode && settings.autopilotStructureSeedSet()) {
            planner.ensureStructureRoute(mc, mc.level, mc.player.getX(), mc.player.getZ(), settings.autopilotTargetY(curDim));
        }

        boolean structHasTargets = structMode && planner.structuresTotal() > 0;
        int sVis = structHasTargets ? planner.structuresVisited() : 0;
        int sTot = structHasTargets ? planner.structuresTotal() : 0;
        boolean structDone = structHasTargets && sVis >= sTot;

        String navLine;
        int navColor;
        if (structHasTargets) {
            BlockPos nextTarget = auto.currentTarget() != null ? auto.currentTarget() : (elytra.currentTarget() != null ? elytra.currentTarget() : planner.peekNextTarget());
            if (structDone || nextTarget == null) {
                navLine = Lang.s("hud.area_all_saved");
                navColor = 0xFF70FF90;
            } else {
                double targetX = nextTarget.getX() + 0.5;
                double targetZ = nextTarget.getZ() + 0.5;
                double dx = targetX - mc.player.getX();
                double dz = targetZ - mc.player.getZ();
                int dist = (int) Math.round(Math.hypot(dx, dz));
                String arrow = relativeArrow(dx, dz, mc.player.getYRot());
                navLine = arrow + " " + Lang.s("hud.area_nearest", dist, nextTarget.getX(), nextTarget.getZ());
                navColor = 0xFFFF88FF;
            }
        } else if (done) {
            navLine = Lang.s("hud.area_all_saved");
            navColor = 0xFF70FF90;
        } else if (!sameDim) {
            navLine = Lang.s("hud.area_wrong_dim", shortDim(AreaPlan.dimension()));
            navColor = 0xFFFFD070;
        } else if (prog.hasMissing()) {
            double targetX = prog.nearestCx() * 16.0 + 8.0;
            double targetZ = prog.nearestCz() * 16.0 + 8.0;
            double dx = targetX - mc.player.getX();
            double dz = targetZ - mc.player.getZ();
            int dist = (int) Math.round(Math.hypot(dx, dz));
            String arrow = relativeArrow(dx, dz, mc.player.getYRot());
            navLine = arrow + " " + Lang.s("hud.area_nearest", dist, (int) Math.floor(targetX), (int) Math.floor(targetZ));
            navColor = 0xFF38D8FF;
        } else {
            navLine = "";
            navColor = 0xFF9AA0B0;
        }

        String etaLine = "";
        int etaColor = 0xFF8C94A6;
        if (structMode && planner.isWaitingForStructures()) {
            String scanStatus = SeedStructureLocator.get().scanStatusText();
            etaLine = Lang.s("autopilot.structures.scanning") + " " + scanStatus;
            etaColor = scanStatus.startsWith("ERR:") ? 0xFFFF6060 : 0xFFFFD070;
        } else if (structHasTargets) {
            double sPct = (sVis * 100.0) / sTot;
            String sPctText = String.format(Locale.ROOT, "%.1f%%", sPct);
            double remDist = planner.remainingStructureDistance(mc.player.getX(), mc.player.getZ());
            String distText = formatDist(remDist);
            double spd = AreaEtaTracker.activeSpeed();
            if (spd < 0.3) {
                spd = auto.isActive() ? auto.smoothedSpeedBps() : elytra.smoothedSpeedBps();
            }
            long sEtaSec = (spd >= 0.3 && remDist > 1.0) ? Math.round(remDist / spd) : -1L;
            String sEtaText = remDist <= 1.0 ? Lang.s("hud.eta_s", 0) : AreaEtaTracker.formatEta(sEtaSec);
            StructureTargetType stType = settings.autopilotStructureType();
            String key = stType == StructureTargetType.STRONGHOLDS
                    ? "hud.structures_eta_strongholds"
                    : (stType == StructureTargetType.END_SHIPS ? "hud.structures_eta" : "hud.structures_eta_cities");
            etaLine = Lang.s(key, sVis, sTot, sPctText, distText, sEtaText);
            if (elytra.isActive() && sEtaSec > 0L) {
                long estRockets = Math.max(1L, Math.round(sEtaSec * elytra.estimatedRocketsPerSecond()));
                etaLine += " • 🚀 " + ElytraAutopilot.formatRocketEstimate(estRockets);
            }
            etaColor = structDone ? 0xFF70FF90 : 0xFFFF88FF;
        } else if (!done && sameDim) {
            long etaSec = AreaEtaTracker.estimateEtaSeconds(prog);
            String etaText = AreaEtaTracker.formatEta(etaSec);
            String speedText = String.format(Locale.ROOT, "%.1f", AreaEtaTracker.smoothedSpeed());
            etaLine = Lang.s("hud.area_eta", etaText, speedText);
            if (elytra.isActive() && etaSec > 0L) {
                long estRockets = Math.max(1L, Math.round(etaSec * elytra.estimatedRocketsPerSecond()));
                etaLine += " • 🚀 " + ElytraAutopilot.formatRocketEstimate(estRockets);
            }
            etaColor = etaSec >= 0L ? 0xFFB8C4D8 : 0xFF8C94A6;
        }

        String autoLine = "";
        int autoColor = 0xFF70FF90;
        if (est == ElytraAutopilot.State.PAUSED_ALERT) {
            autoLine = "ELYTRA PAUSED: " + elytra.alertReason();
            autoColor = 0xFFFF6060;
        } else if (elytra.isActive()) {
            StringBuilder sb = new StringBuilder();
            if (est == ElytraAutopilot.State.EMERGENCY_LAND) {
                sb.append("ELYTRA: LANDING…");
                autoColor = 0xFFFF6060;
            } else if (est == ElytraAutopilot.State.REPAIR_LANDING) {
                sb.append("ELYTRA: DIVE TO REPAIR…");
                autoColor = 0xFFFFD070;
            } else if (est == ElytraAutopilot.State.REPAIR_MINING) {
                sb.append("ELYTRA: MENDING (BARITONE)");
                autoColor = 0xFFFFD070;
            } else if (est == ElytraAutopilot.State.REPAIR_SURFACE) {
                sb.append("ELYTRA: SURFACING…");
                autoColor = 0xFF38D8FF;
            } else if (est == ElytraAutopilot.State.REPAIR_TAKEOFF) {
                sb.append("ELYTRA: TAKEOFF…");
                autoColor = 0xFF70FF90;
            } else if (est == ElytraAutopilot.State.ORBIT_WAIT) {
                sb.append(planner.isWaitingForStructures() ? "ELYTRA: SCANNING…" : "ELYTRA: ORBIT…");
                autoColor = 0xFFFFD070;
            } else {
                String modeName = RoutePlanner.get().activePhase().name();
                int targetY = ChunkVaultSettings.get().autopilotTargetY(curDim);
                sb.append("ELYTRA: ").append(modeName).append(" • Y:").append(targetY);
                autoColor = est == ElytraAutopilot.State.AVOIDING ? 0xFFFFD070 : 0xFF70FF90;
            }
            int elytraPct = ElytraAutopilot.elytraDurabilityPercent(mc.player);
            if (elytraPct >= 0) {
                sb.append(" • ✈ ").append(elytraPct).append("%");
            }
            int rockets = ElytraAutopilot.countSafeRockets(mc.player);
            sb.append(" • 🚀 ").append(rockets);
            autoLine = sb.toString();
        } else if (st == GhastAutopilot.State.PAUSED_ALERT) {
            autoLine = "AUTO PAUSED: " + auto.alertReason();
            autoColor = 0xFFFF6060;
        } else if (auto.isActive()) {
            StringBuilder sb = new StringBuilder();
            if (st == GhastAutopilot.State.LANDING) {
                sb.append("AUTO: LANDING…");
                autoColor = 0xFFFFD070;
            } else if (st == GhastAutopilot.State.WAITING_CHUNK) {
                sb.append(planner.isWaitingForStructures() ? "AUTO: SCANNING…" : "AUTO: WAIT CHUNK");
                autoColor = 0xFFFFD070;
            } else {
                String modeName = RoutePlanner.get().activePhase().name();
                int targetY = ChunkVaultSettings.get().autopilotTargetY(curDim);
                sb.append("AUTO: ").append(modeName).append(" • Y:").append(targetY);
                autoColor = st == GhastAutopilot.State.AVOIDING ? 0xFFFFD070 : 0xFF70FF90;
            }
            HappyGhast ghast = GhastAutopilot.activeGhast(mc.player);
            if (ghast != null) {
                sb.append(" • Ghast ")
                        .append((int) Math.ceil(ghast.getHealth()))
                        .append("/")
                        .append((int) Math.ceil(ghast.getMaxHealth()));
            }
            int swordPct = SafetyMonitor.swordDurabilityPercent(mc.player);
            if (swordPct >= 0) {
                sb.append(" • ⚔ ").append(swordPct).append("%");
            }
            autoLine = sb.toString();
        }

        int titleRowW = font.width(title) + (recBadge.isEmpty() ? 0 : font.width(recBadge) + 12);
        int textMaxW = Math.max(titleRowW, Math.max(font.width(statsLine),
                Math.max(font.width(navLine), Math.max(font.width(etaLine), font.width(autoLine)))));
        int cardW = Math.max(176, textMaxW + 16);
        int cardH = 42;
        if (!navLine.isEmpty()) {
            cardH += 12;
        }
        if (!etaLine.isEmpty()) {
            cardH += 12;
        }
        if (!autoLine.isEmpty()) {
            cardH += 12;
        }

        int screenW = mc.getWindow().getGuiScaledWidth();
        int x0 = Math.max(8, screenW - cardW - 8);
        int y0 = 8;
        int x1 = x0 + cardW;
        int y1 = y0 + cardH;

        g.fill(x0 - 1, y0 - 1, x1 + 1, y1 + 1, 0xFF3A3A48);
        g.fill(x0, y0, x1, y1, 0xD814161C);

        g.text(font, title, x0 + 8, y0 + 6, done ? 0xFF70FF90 : 0xFFFFFFFF, true);
        if (!recBadge.isEmpty()) {
            g.text(font, recBadge, x1 - font.width(recBadge) - 8, y0 + 6, 0xFFFF6060, true);
        }

        int barX0 = x0 + 8;
        int barX1 = x1 - 8;
        int barY0 = y0 + 18;
        int barY1 = barY0 + 5;
        g.fill(barX0, barY0, barX1, barY1, 0xFF0E1015);
        double barRatio = structHasTargets ? ((double) sVis / sTot) : (prog.percent() / 100.0);
        int fillW = (int) Math.round((barX1 - barX0) * Math.max(0.0, Math.min(1.0, barRatio)));
        if (fillW > 0) {
            int barColor = structHasTargets
                    ? (structDone ? 0xFF70FF90 : 0xFFFF66FF)
                    : (done ? 0xFF70FF90 : 0xFF38D8FF);
            g.fill(barX0, barY0, barX0 + fillW, barY1, barColor);
        }

        g.text(font, statsLine, x0 + 8, y0 + 27, 0xFFCCCCCC, true);
        int nextY = y0 + 40;
        if (!navLine.isEmpty()) {
            g.text(font, navLine, x0 + 8, nextY, navColor, true);
            nextY += 12;
        }
        if (!etaLine.isEmpty()) {
            g.text(font, etaLine, x0 + 8, nextY, etaColor, true);
            nextY += 12;
        }
        if (!autoLine.isEmpty()) {
            g.text(font, autoLine, x0 + 8, nextY, autoColor, true);
        }
    }

    private static String relativeArrow(double dx, double dz, float playerYawDeg) {
        double targetAngle = Math.toDegrees(Math.atan2(-dx, dz));
        double rel = (targetAngle - playerYawDeg) % 360.0;
        if (rel < 0) {
            rel += 360.0;
        }
        int sector = (int) Math.round(rel / 45.0) & 7;
        return ARROWS[sector];
    }

    private static String formatDist(double meters) {
        if (meters < 1000.0) {
            return Lang.s("hud.dist_m", Math.round(meters));
        }
        return Lang.s("hud.dist_km", String.format(Locale.ROOT, "%.1f", meters / 1000.0));
    }

    private static String shortDim(String dim) {
        int idx = dim.indexOf(':');
        return idx >= 0 ? dim.substring(idx + 1) : dim;
    }
}

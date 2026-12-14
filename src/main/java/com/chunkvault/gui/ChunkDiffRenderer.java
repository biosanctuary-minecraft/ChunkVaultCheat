package com.chunkvault.gui;

import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.save.ChunkBlockDiffTracker;
import com.chunkvault.save.ChunkBlockDiffTracker.BlockDiff;
import com.chunkvault.save.ChunkBlockDiffTracker.DiffKind;
import com.chunkvault.state.ChunkVaultSettings;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.gizmos.GizmoProperties;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Renders 3D block diff highlights & Nether 3D path route using Minecraft 26.2 Gizmos:
 * - REMOVED (now air): bright RED cube + diagonal 3D X cross
 * - ADDED: GREEN outline & translucent fill
 * - CHANGED: AMBER/YELLOW outline & translucent fill
 * - Nether path waypoints: glowing cyan-orange 3D spline
 */
public final class ChunkDiffRenderer {

    private static final double MAX_RENDER_DIST_SQ = 64.0 * 64.0;
    private static final int MAX_BOXES_PER_FRAME = 1500;

    private static final GizmoStyle REMOVED_STYLE = GizmoStyle.strokeAndFill(0xFFE63946, 2.2f, 0x3CE63946);
    private static final GizmoStyle ADDED_STYLE = GizmoStyle.strokeAndFill(0xFF2ECC71, 2.0f, 0x322ECC71);
    private static final GizmoStyle CHANGED_STYLE = GizmoStyle.strokeAndFill(0xFFF59E0B, 2.0f, 0x36F59E0B);
    private static final int REMOVED_CROSS_COL = 0xFFE63946;
    private static final int ROUTE_LINE_COL = 0xEE38D8FF;

    private static boolean registered;
    private static final List<BlockDiff> FRAME_BUFFER = new ArrayList<>(512);

    private ChunkDiffRenderer() {}

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        LevelRenderEvents.BEFORE_GIZMOS.register(ctx -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level == null || mc.player == null) {
                return;
            }
            ChunkVaultSettings settings = ChunkVaultSettings.get();
            boolean drawDiffs = settings.highlightChunkChanges();
            if (drawDiffs) {
                String dim = mc.level.dimension().identifier().toString();
                ChunkBlockDiffTracker.get().collectDiffsNear(
                        dim,
                        mc.player.getX(),
                        mc.player.getY(),
                        mc.player.getZ(),
                        MAX_RENDER_DIST_SQ,
                        FRAME_BUFFER,
                        MAX_BOXES_PER_FRAME);
            } else {
                FRAME_BUFFER.clear();
            }

            List<Vec3> netherPath = settings.autopilotShowRoute() && ElytraAutopilot.get().isActive()
                    ? ElytraAutopilot.get().netherPathWaypoints()
                    : List.of();
            if (FRAME_BUFFER.isEmpty() && netherPath.size() < 2) {
                return;
            }

            boolean xray = settings.highlightChunkChangesThroughWalls();
            try (Gizmos.TemporaryCollection ignored = ctx.levelRenderer().collectPerFrameRenderThreadGizmos()) {
                for (int i = 0; i < FRAME_BUFFER.size(); i++) {
                    BlockDiff d = FRAME_BUFFER.get(i);
                    int x = d.x();
                    int y = d.y();
                    int z = d.z();
                    if (d.kind() == DiffKind.REMOVED) {
                        AABB box = new AABB(x + 0.02, y + 0.02, z + 0.02, x + 0.98, y + 0.98, z + 0.98);
                        GizmoProperties props = Gizmos.cuboid(box, REMOVED_STYLE);
                        GizmoProperties l1 = Gizmos.line(
                                new Vec3(x + 0.1, y + 0.1, z + 0.1),
                                new Vec3(x + 0.9, y + 0.9, z + 0.9),
                                REMOVED_CROSS_COL, 2.0f);
                        GizmoProperties l2 = Gizmos.line(
                                new Vec3(x + 0.9, y + 0.1, z + 0.1),
                                new Vec3(x + 0.1, y + 0.9, z + 0.9),
                                REMOVED_CROSS_COL, 2.0f);
                        if (xray) {
                            props.setAlwaysOnTop();
                            l1.setAlwaysOnTop();
                            l2.setAlwaysOnTop();
                        }
                    } else {
                        AABB box = new AABB(x - 0.004, y - 0.004, z - 0.004, x + 1.004, y + 1.004, z + 1.004);
                        GizmoStyle style = d.kind() == DiffKind.ADDED ? ADDED_STYLE : CHANGED_STYLE;
                        GizmoProperties props = Gizmos.cuboid(box, style);
                        if (xray) {
                            props.setAlwaysOnTop();
                        }
                    }
                }
                if (netherPath.size() >= 2) {
                    for (int i = 0; i < netherPath.size() - 1; i++) {
                        Gizmos.line(netherPath.get(i), netherPath.get(i + 1), ROUTE_LINE_COL, 2.2f);
                    }
                }
            }
        });
    }
}

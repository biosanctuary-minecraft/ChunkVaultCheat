package com.chunkvault.bot;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Fast bounded 3D local A* pathfinder for short/medium distances (up to 32 blocks).
 * Understands walls, open doors/gates, carpets, pressure plates, buttons/levers,
 * tree trunks, 1-block step-ups (with headroom check), 1..2-block step-downs,
 * and safe diagonal corner clearance.
 */
public final class LocalPathfinder {
    public interface WalkGrid {
        boolean isSolidFloor(int x, int y, int z);
        boolean isPassable(int x, int y, int z);
    }

    private record Node(long packed, double fCost) {}

    private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    private LocalPathfinder() {}

    public static boolean isSafeSolidFloor(ClientLevel level, BlockPos pos) {
        if (level == null || pos == null || !level.hasChunkAt(pos)) return false;
        BlockState st = level.getBlockState(pos);
        if (st.getCollisionShape(level, pos).isEmpty()) return false;
        if (!st.getFluidState().isEmpty()) return false;
        if (st.is(BlockTags.FENCES) || st.is(BlockTags.WALLS) || st.is(BlockTags.FENCE_GATES)) {
            return false;
        }
        return !isHazardBlock(st.getBlock());
    }

    public static boolean isSafePassable(ClientLevel level, BlockPos pos) {
        if (level == null || pos == null || !level.hasChunkAt(pos)) return false;
        BlockState st = level.getBlockState(pos);
        Block b = st.getBlock();
        if (b instanceof DoorBlock && st.getValue(DoorBlock.OPEN)) {
            return true;
        }
        if (b instanceof FenceGateBlock && st.getValue(FenceGateBlock.OPEN)) {
            return true;
        }
        if (b instanceof CarpetBlock
                || b instanceof BasePressurePlateBlock
                || b instanceof ButtonBlock
                || b instanceof LeverBlock) {
            return true;
        }
        if (!st.getCollisionShape(level, pos).isEmpty()) return false;
        if (st.getFluidState().is(FluidTags.LAVA)) return false;
        return !isHazardBlock(b) && b != Blocks.COBWEB;
    }

    private static boolean isHazardBlock(Block b) {
        return b == Blocks.LAVA
            || b == Blocks.FIRE
            || b == Blocks.SOUL_FIRE
            || b == Blocks.MAGMA_BLOCK
            || b == Blocks.CACTUS
            || b == Blocks.CAMPFIRE
            || b == Blocks.SOUL_CAMPFIRE
            || b == Blocks.SWEET_BERRY_BUSH
            || b == Blocks.POWDER_SNOW
            || b == Blocks.WITHER_ROSE;
    }

    public static WalkGrid fromLevel(ClientLevel level) {
        final BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        return new WalkGrid() {
            @Override
            public boolean isSolidFloor(int x, int y, int z) {
                return isSafeSolidFloor(level, m.set(x, y, z));
            }

            @Override
            public boolean isPassable(int x, int y, int z) {
                return isSafePassable(level, m.set(x, y, z));
            }
        };
    }

    public static boolean isStandable(WalkGrid grid, int x, int y, int z) {
        return grid.isSolidFloor(x, y - 1, z)
            && grid.isPassable(x, y, z)
            && grid.isPassable(x, y + 1, z);
    }

    public static List<BlockPos> findPath(
            ClientLevel level,
            BlockPos start,
            BlockPos goal,
            int maxRadius,
            int goalTolerance
    ) {
        if (level == null) return null;
        return findPath(fromLevel(level), start, goal, maxRadius, goalTolerance);
    }

    public static List<BlockPos> findPath(
            WalkGrid grid,
            BlockPos start,
            BlockPos goal,
            int maxRadius,
            int goalTolerance
    ) {
        if (grid == null || start == null || goal == null) return null;
        int radius = Mth.clamp(maxRadius, 4, 32);
        int tol = Math.max(0, goalTolerance);

        BlockPos effectiveStart = snapStart(grid, start);
        if (effectiveStart == null) return null;
        if (isAtGoal(effectiveStart.getX(), effectiveStart.getY(), effectiveStart.getZ(), goal, tol)) {
            return List.of(effectiveStart);
        }

        int startX = effectiveStart.getX();
        int startY = effectiveStart.getY();
        int startZ = effectiveStart.getZ();

        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::fCost));
        Map<Long, Double> gScore = new HashMap<>();
        Map<Long, Long> cameFrom = new HashMap<>();

        long startKey = effectiveStart.asLong();
        gScore.put(startKey, 0.0);
        open.add(new Node(startKey, heuristic(startX, startY, startZ, goal)));

        int expansions = 0;
        final int maxExpansions = radius > 16 ? 2800 : 600;
        while (!open.isEmpty() && expansions < maxExpansions) {
            Node cur = open.poll();
            long curKey = cur.packed();
            double curG = gScore.getOrDefault(curKey, Double.POSITIVE_INFINITY);
            int cx = BlockPos.getX(curKey);
            int cy = BlockPos.getY(curKey);
            int cz = BlockPos.getZ(curKey);

            if (cur.fCost() - heuristic(cx, cy, cz, goal) > curG + 1e-6) {
                continue;
            }
            if (curKey != startKey && isAtGoal(cx, cy, cz, goal, tol)) {
                return reconstructPath(cameFrom, startKey, curKey);
            }
            expansions++;

            for (int[] d : CARDINALS) {
                int nx = cx + d[0];
                int nz = cz + d[1];
                if (Math.abs(nx - startX) > radius || Math.abs(nz - startZ) > radius) continue;

                // Flat step
                if (isStandable(grid, nx, cy, nz)) {
                    relax(cx, cy, cz, curKey, curG, nx, cy, nz, 1.0, goal, gScore, cameFrom, open);
                } else if (cy + 1 <= startY + 6
                        && grid.isPassable(cx, cy + 2, cz)
                        && isStandable(grid, nx, cy + 1, nz)) {
                    // Step up 1 block (headroom checked)
                    relax(cx, cy, cz, curKey, curG, nx, cy + 1, nz, 1.45, goal, gScore, cameFrom, open);
                } else if (grid.isPassable(nx, cy, nz) && grid.isPassable(nx, cy + 1, nz)) {
                    // Step down 1 or 2 blocks safely
                    if (cy - 1 >= startY - 6 && isStandable(grid, nx, cy - 1, nz)) {
                        relax(cx, cy, cz, curKey, curG, nx, cy - 1, nz, 1.15, goal, gScore, cameFrom, open);
                    } else if (cy - 2 >= startY - 6
                            && grid.isPassable(nx, cy - 1, nz)
                            && isStandable(grid, nx, cy - 2, nz)) {
                        relax(cx, cy, cz, curKey, curG, nx, cy - 2, nz, 1.45, goal, gScore, cameFrom, open);
                    }
                }
            }

            // Diagonal flat step (requires both adjacent cardinal corners clear)
            for (int[] d : DIAGONALS) {
                int nx = cx + d[0];
                int nz = cz + d[1];
                if (Math.abs(nx - startX) > radius || Math.abs(nz - startZ) > radius) continue;
                if (!isStandable(grid, nx, cy, nz)) continue;
                if (grid.isPassable(cx + d[0], cy, cz)
                        && grid.isPassable(cx + d[0], cy + 1, cz)
                        && grid.isPassable(cx, cy, cz + d[1])
                        && grid.isPassable(cx, cy + 1, cz + d[1])) {
                    relax(cx, cy, cz, curKey, curG, nx, cy, nz, 1.414, goal, gScore, cameFrom, open);
                }
            }
        }
        return null;
    }

    private static BlockPos snapStart(WalkGrid grid, BlockPos start) {
        int sx = start.getX();
        int sy = start.getY();
        int sz = start.getZ();
        if (isStandable(grid, sx, sy, sz)) return start;
        if (isStandable(grid, sx, sy - 1, sz)) return new BlockPos(sx, sy - 1, sz);
        if (isStandable(grid, sx, sy + 1, sz)) return new BlockPos(sx, sy + 1, sz);
        for (int dy : new int[]{0, -1}) {
            for (int[] d : CARDINALS) {
                if (isStandable(grid, sx + d[0], sy + dy, sz + d[1])) {
                    return new BlockPos(sx + d[0], sy + dy, sz + d[1]);
                }
            }
        }
        return null;
    }

    private static boolean isAtGoal(int cx, int cy, int cz, BlockPos goal, int tol) {
        if (Math.abs(cy - goal.getY()) > 1) return false;
        return Math.max(Math.abs(cx - goal.getX()), Math.abs(cz - goal.getZ())) <= tol;
    }

    private static void relax(
            int cx, int cy, int cz,
            long curKey, double curG,
            int nx, int ny, int nz,
            double stepCost,
            BlockPos goal,
            Map<Long, Double> gScore,
            Map<Long, Long> cameFrom,
            PriorityQueue<Node> open
    ) {
        long nextKey = BlockPos.asLong(nx, ny, nz);
        double tentativeG = curG + stepCost;
        if (tentativeG + 1e-6 < gScore.getOrDefault(nextKey, Double.POSITIVE_INFINITY)) {
            gScore.put(nextKey, tentativeG);
            cameFrom.put(nextKey, curKey);
            open.add(new Node(nextKey, tentativeG + heuristic(nx, ny, nz, goal)));
        }
    }

    private static double heuristic(int x, int y, int z, BlockPos goal) {
        double dx = Math.abs(x - goal.getX());
        double dz = Math.abs(z - goal.getZ());
        double min = Math.min(dx, dz);
        double max = Math.max(dx, dz);
        return (max - min) + 1.414 * min + Math.abs(y - goal.getY()) * 0.5;
    }

    private static List<BlockPos> reconstructPath(Map<Long, Long> cameFrom, long startKey, long goalKey) {
        List<BlockPos> path = new ArrayList<>();
        long cur = goalKey;
        while (cur != startKey) {
            path.add(BlockPos.of(cur));
            Long prev = cameFrom.get(cur);
            if (prev == null) break;
            cur = prev;
        }
        Collections.reverse(path);
        return path;
    }
}

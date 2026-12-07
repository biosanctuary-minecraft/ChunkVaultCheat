package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.save.ContainerContentReader;
import com.chunkvault.save.ContainerDatabase;
import com.chunkvault.state.BaseAreaStore;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Scans loaded chunks inside Base Zones (and nearby Nether portals) to discover beds, chests,
 * gear chests, workstations, and portals — prompting the user via {@link BotApprovalManager}
 * before committing newly discovered base objects.
 */
public final class BaseScanner {
    public record ScanFindings(
            List<BlockPos> beds,
            List<BlockPos> depositChests,
            List<BlockPos> gearChests,
            List<BlockPos> tables,
            List<BlockPos> furnaces,
            List<BlockPos> enderChests,
            List<BlockPos> portals
    ) {
        public int totalNew() {
            return beds.size() + depositChests.size() + gearChests.size()
                    + tables.size() + furnaces.size() + enderChests.size() + portals.size();
        }
    }

    private static int tickCounter;
    private static String lastDim;
    private static BlockPos lastNearPortal;
    private static String suppressedSignature = "";

    private BaseScanner() {}

    public static void clearSession() {
        tickCounter = 0;
        lastDim = null;
        lastNearPortal = null;
        suppressedSignature = "";
    }

    public static void tick(Minecraft mc) {
        if (mc.player == null || mc.level == null) return;
        String curDim = mc.level.dimension().identifier().toString();
        if (lastDim != null && !lastDim.equals(curDim)) {
            tickCounter = 60;
        }

        tickCounter++;
        if (tickCounter < 60) {
            lastDim = curDim;
            return;
        }
        tickCounter = 0;

        scanNearbyPortalsPassive(mc, curDim);
        if (ChunkVaultSettings.get().botAutoScanBase() && !BotApprovalManager.get().hasPending()) {
            scanNow(mc, false);
        }
        lastDim = curDim;
    }

    public static ScanFindings scanNow(Minecraft mc, boolean forcePrompt) {
        if (mc.player == null || mc.level == null) {
            return new ScanFindings(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        }
        if (forcePrompt) suppressedSignature = "";

        ClientLevel level = mc.level;
        String dim = level.dimension().identifier().toString();
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        List<BaseAreaStore.BaseZone> zones = base.zonesForDimension(dim);
        if (zones.isEmpty()) {
            if (forcePrompt) {
                mc.player.sendSystemMessage(Component.literal("§e[ChunkVault] " + Lang.s("bot.scan.no_zones")));
            }
            return new ScanFindings(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        }

        List<BlockPos> rawBeds = new ArrayList<>();
        List<BlockPos> rawPortals = new ArrayList<>();
        List<BlockPos> rawChests = new ArrayList<>();
        List<BlockPos> newGearChests = new ArrayList<>();
        List<BlockPos> newTables = new ArrayList<>();
        List<BlockPos> newFurnaces = new ArrayList<>();
        List<BlockPos> newEnderChests = new ArrayList<>();

        BlockPos playerPos = mc.player.blockPosition();
        int scanR = Math.min(64, Math.max(24, mc.options.getEffectiveRenderDistance() * 16));
        int minY = Math.max(level.getMinY(), playerPos.getY() - 24);
        int maxY = Math.min(level.getMaxY() - 1, playerPos.getY() + 24);
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();

        for (BaseAreaStore.BaseZone zone : zones) {
            if (!zone.enabled()) continue;
            int x0 = Math.max(zone.minX(), playerPos.getX() - scanR);
            int x1 = Math.min(zone.maxX(), playerPos.getX() + scanR);
            int z0 = Math.max(zone.minZ(), playerPos.getZ() - scanR);
            int z1 = Math.min(zone.maxZ(), playerPos.getZ() + scanR);
            int y0 = Math.max(zone.minY(), minY);
            int y1 = Math.min(zone.maxY(), maxY);

            for (int x = x0; x <= x1; x++) {
                for (int z = z0; z <= z1; z++) {
                    if (!level.hasChunkAt(m.set(x, playerPos.getY(), z))) continue;
                    for (int y = y0; y <= y1; y++) {
                        m.set(x, y, z);
                        BlockState st = level.getBlockState(m);
                        if (st.isAir()) continue;

                        if (st.is(BlockTags.BEDS)) {
                            rawBeds.add(m.immutable());
                        } else if (st.is(Blocks.NETHER_PORTAL)) {
                            rawPortals.add(m.immutable());
                        } else if (st.is(Blocks.CRAFTING_TABLE)) {
                            BlockPos p = m.immutable();
                            if (!base.craftingTables.contains(p) && !newTables.contains(p)) newTables.add(p);
                        } else if (st.is(Blocks.FURNACE) || st.is(Blocks.BLAST_FURNACE) || st.is(Blocks.SMOKER)) {
                            BlockPos p = m.immutable();
                            if (!base.furnaces.contains(p) && !newFurnaces.contains(p)) newFurnaces.add(p);
                        } else if (st.is(Blocks.ENDER_CHEST)) {
                            BlockPos p = m.immutable();
                            if (!base.enderChests.contains(p) && !newEnderChests.contains(p)) newEnderChests.add(p);
                        } else if (st.is(Blocks.CHEST) || st.is(Blocks.TRAPPED_CHEST) || st.is(Blocks.BARREL)) {
                            if (y < 50 && Math.abs(y - playerPos.getY()) > 10) continue;
                            if ((st.is(Blocks.CHEST) || st.is(Blocks.TRAPPED_CHEST))
                                    && level.getBlockState(m.above()).isRedstoneConductor(level, m.above())) {
                                continue;
                            }
                            BlockPos p = m.immutable();
                            if (!rawChests.contains(p)) rawChests.add(p);
                        }
                    }
                }
            }
        }

        try {
            for (ContainerDatabase.ContainerEntry entry : ContainerDatabase.inDimension(dim)) {
                if (!entry.opened()) continue;
                BlockPos pos = entry.pos();
                if (!base.isInsideAnyBase(pos, dim)) continue;

                boolean hasGear = false;
                ContainerContentReader.DecodedContainer decoded =
                        ContainerContentReader.decode(entry, level.registryAccess());
                if (decoded != null && decoded.slots() != null) {
                    for (ItemStack s : decoded.slots()) {
                        if (s != null && !s.isEmpty() && (BotInventoryHelper.isHealthyElytra(s, 10)
                                || ElytraAutopilot.isSafeFlightRocket(s)
                                || s.is(ItemTags.AXES))) {
                            hasGear = true;
                            break;
                        }
                    }
                }
                if (hasGear) {
                    if (!base.gearChests.contains(pos) && !newGearChests.contains(pos)) {
                        newGearChests.add(pos.immutable());
                    }
                } else if ("chests".equals(entry.category())) {
                    if (!rawChests.contains(pos)) rawChests.add(pos.immutable());
                }
            }
        } catch (Throwable ignored) {
        }

        List<BlockPos> newBeds = filterNewBeds(rawBeds, base.beds);
        List<BlockPos> newPortals = filterNewPortals(rawPortals, base.portals, dim);
        List<BlockPos> newDepositChests = new ArrayList<>();
        for (BlockPos c : rawChests) {
            if (!base.depositChests.contains(c) && !base.gearChests.contains(c) && !newGearChests.contains(c)) {
                newDepositChests.add(c);
            }
        }

        ScanFindings findings = new ScanFindings(
                newBeds, newDepositChests, newGearChests, newTables, newFurnaces, newEnderChests, newPortals
        );

        if (findings.totalNew() == 0) {
            if (forcePrompt) {
                mc.player.sendSystemMessage(Component.literal("§7[ChunkVault] " + Lang.s("bot.scan.nothing_new")));
            }
            return findings;
        }

        String sig = dim + ":" + findings.beds().size() + ":" + findings.depositChests().size()
                + ":" + findings.gearChests().size() + ":" + findings.tables().size()
                + ":" + findings.furnaces().size() + ":" + findings.enderChests().size()
                + ":" + findings.portals().size();
        if (!forcePrompt && sig.equals(suppressedSignature)) {
            return findings;
        }

        String details = Lang.s("bot.scan.summary",
                findings.beds().size(),
                findings.depositChests().size(),
                findings.gearChests().size(),
                findings.portals().size(),
                findings.tables().size() + findings.furnaces().size() + findings.enderChests().size()
        );

        BotApprovalManager.get().request(
                BotApprovalManager.ActionType.REMEMBER_BASE_OBJECTS,
                Lang.s("bot.approval.remember_base"),
                details,
                () -> {
                    suppressedSignature = "";
                    applyFindings(dim, findings);
                    if (mc.player != null) {
                        mc.player.sendSystemMessage(Component.literal("§a[ChunkVault] " + Lang.s("bot.scan.saved", details)));
                    }
                },
                () -> suppressedSignature = sig
        );

        return findings;
    }

    private static void applyFindings(String dim, ScanFindings f) {
        BaseAreaStore.BaseState base = BaseAreaStore.state();
        for (BlockPos p : f.beds()) base.addBed(p, dim);
        for (BlockPos p : f.depositChests()) base.addDepositChest(p, dim);
        for (BlockPos p : f.gearChests()) base.addGearChest(p, dim);
        for (BlockPos p : f.tables()) base.addCraftingTable(p, dim);
        for (BlockPos p : f.furnaces()) base.addFurnace(p, dim);
        for (BlockPos p : f.enderChests()) base.addEnderChest(p, dim);
        long now = System.currentTimeMillis();
        for (BlockPos p : f.portals()) {
            base.addOrUpdatePortal(new BaseAreaStore.PortalEntry(
                    base.nextAutoPortalName(dim), dim, p, null, true, now
            ));
        }
    }

    private static void scanNearbyPortalsPassive(Minecraft mc, String curDim) {
        ClientLevel level = mc.level;
        BlockPos playerPos = mc.player.blockPosition();
        int r = 24;
        int minY = Math.max(level.getMinY(), playerPos.getY() - 12);
        int maxY = Math.min(level.getMaxY() - 1, playerPos.getY() + 12);
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        List<BlockPos> found = new ArrayList<>();
        for (int dx = -r; dx <= r; dx += 2) {
            for (int dz = -r; dz <= r; dz += 2) {
                int x = playerPos.getX() + dx;
                int z = playerPos.getZ() + dz;
                if (!level.hasChunkAt(m.set(x, playerPos.getY(), z))) continue;
                for (int y = minY; y <= maxY; y += 2) {
                    m.set(x, y, z);
                    if (level.getBlockState(m).is(Blocks.NETHER_PORTAL)) {
                        found.add(m.immutable());
                    }
                }
            }
        }
        if (found.isEmpty()) return;

        BaseAreaStore.BaseState base = BaseAreaStore.state();
        Set<BlockPos> visited = new HashSet<>();
        long now = System.currentTimeMillis();
        for (BlockPos seed : found) {
            if (visited.contains(seed)) continue;
            BlockPos bestBottom = seed;
            for (BlockPos other : found) {
                if (seed.distSqr(other) <= 100.0) {
                    visited.add(other);
                    if (other.getY() < bestBottom.getY()) bestBottom = other;
                }
            }

            BlockPos linked = (lastNearPortal != null && lastDim != null && !lastDim.equals(curDim)
                    && playerPos.distSqr(bestBottom) <= 144.0) ? lastNearPortal : null;

            boolean created = base.addOrUpdatePortal(new BaseAreaStore.PortalEntry(
                    base.nextAutoPortalName(curDim), curDim, bestBottom, linked, true, now
            ));
            if (created) {
                mc.player.sendSystemMessage(Component.literal("§d[ChunkVault] "
                        + Lang.s("bot.portal.remembered", bestBottom.toShortString())));
            }
            if (linked != null) {
                BaseAreaStore.PortalEntry prev = base.findNearestPortal(linked, lastDim, 12);
                if (prev != null && prev.linkedPos() == null) {
                    base.addOrUpdatePortal(new BaseAreaStore.PortalEntry(
                            prev.name(), prev.dimension(), prev.pos(), bestBottom, prev.autoDetected(), now
                    ));
                }
            }
            if (playerPos.distSqr(bestBottom) <= 144.0) {
                lastNearPortal = bestBottom;
            }
        }
    }

    private static List<BlockPos> filterNewBeds(List<BlockPos> raw, List<BlockPos> existing) {
        List<BlockPos> out = new ArrayList<>();
        for (BlockPos p : raw) {
            boolean known = false;
            for (BlockPos e : existing) {
                if (e.distSqr(p) <= 4.0) {
                    known = true;
                    break;
                }
            }
            for (BlockPos a : out) {
                if (a.distSqr(p) <= 4.0) {
                    known = true;
                    break;
                }
            }
            if (!known) out.add(p);
        }
        return out;
    }

    private static List<BlockPos> filterNewPortals(List<BlockPos> raw, List<BaseAreaStore.PortalEntry> existing, String dim) {
        List<BlockPos> out = new ArrayList<>();
        for (BlockPos p : raw) {
            boolean known = false;
            for (BaseAreaStore.PortalEntry e : existing) {
                if (dim.equals(e.dimension()) && e.pos().distSqr(p) <= 100.0) {
                    known = true;
                    break;
                }
            }
            for (BlockPos a : out) {
                if (a.distSqr(p) <= 100.0) {
                    known = true;
                    break;
                }
            }
            if (!known) out.add(p);
        }
        return out;
    }

    public static BlockPos lookTargetOrPlayer(Minecraft mc) {
        if (mc == null || mc.player == null) return null;
        if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
            return bhr.getBlockPos().immutable();
        }
        return mc.player.blockPosition();
    }
}

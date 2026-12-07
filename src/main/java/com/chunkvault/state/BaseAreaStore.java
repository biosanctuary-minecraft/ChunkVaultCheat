package com.chunkvault.state;

import com.chunkvault.Lang;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Persistent storage for ChunkVault Base Zones, remembered base objects (beds, chests, workstations, portals),
 * and portal-building safety policies. Saves per-project (`chunkvault_base.properties`) with global fallback.
 */
public final class BaseAreaStore {
    public record BaseZone(
            String id,
            String name,
            String dimension,
            int minX,
            int minY,
            int minZ,
            int maxX,
            int maxY,
            int maxZ,
            boolean protectBreak,
            boolean enabled
    ) {
        public BaseZone normalized() {
            return new BaseZone(
                    id, name, dimension,
                    Math.min(minX, maxX), Math.min(minY, maxY), Math.min(minZ, maxZ),
                    Math.max(minX, maxX), Math.max(minY, maxY), Math.max(minZ, maxZ),
                    protectBreak, enabled
            );
        }

        public boolean contains(BlockPos pos, String dim) {
            return containsWithMargin(pos, dim, 0);
        }

        public boolean containsWithMargin(BlockPos pos, String dim, int margin) {
            if (!enabled || pos == null || dim == null || !dim.equals(dimension)) return false;
            int m = Math.max(0, margin);
            return pos.getX() >= minX - m && pos.getX() <= maxX + m
                    && pos.getY() >= minY - m && pos.getY() <= maxY + m
                    && pos.getZ() >= minZ - m && pos.getZ() <= maxZ + m;
        }

        public boolean containsXZWithMargin(int x, int z, String dim, int margin) {
            if (!enabled || dim == null || !dim.equals(dimension)) return false;
            int m = Math.max(0, margin);
            return x >= minX - m && x <= maxX + m && z >= minZ - m && z <= maxZ + m;
        }
    }

    public record PortalEntry(
            String name,
            String dimension,
            BlockPos pos,
            BlockPos linkedPos,
            boolean autoDetected,
            long lastSeenMs
    ) {
        public BlockPos expectedOppositePos() {
            if ("minecraft:overworld".equals(dimension)) {
                return new BlockPos(Math.floorDiv(pos.getX(), 8), pos.getY(), Math.floorDiv(pos.getZ(), 8));
            }
            if ("minecraft:the_nether".equals(dimension)) {
                return new BlockPos(pos.getX() * 8, pos.getY(), pos.getZ() * 8);
            }
            return pos;
        }
    }

    public enum PortalNoBuildMode {
        ANCHOR_OR_START,
        OTHER_PLAYERS,
        BOTH;

        public PortalNoBuildMode next() {
            return switch (this) {
                case ANCHOR_OR_START -> OTHER_PLAYERS;
                case OTHER_PLAYERS -> BOTH;
                case BOTH -> ANCHOR_OR_START;
            };
        }
    }

    public record PortalBuildCheck(boolean allowed, String reason) {}

    /**
     * Pure Fabric-independent state holder used both by {@link BaseAreaStore} and headless unit tests.
     */
    public static final class BaseState {
        private final Runnable onMutate;

        public final List<BaseZone> zones = new ArrayList<>();
        public boolean baseProtectBreak = true;
        public boolean showBaseOnMap = true;
        public String baseDimension = "minecraft:overworld";

        public final List<BlockPos> beds = new ArrayList<>();
        public BlockPos manualBedPos;
        public final List<BlockPos> depositChests = new ArrayList<>();
        public final List<BlockPos> bufferChests = new ArrayList<>();
        public final List<BlockPos> gearChests = new ArrayList<>();
        public final List<BlockPos> craftingTables = new ArrayList<>();
        public final List<BlockPos> furnaces = new ArrayList<>();
        public final List<BlockPos> smithingTables = new ArrayList<>();
        public final List<BlockPos> enderChests = new ArrayList<>();
        public final List<PortalEntry> portals = new ArrayList<>();
        public BlockPos manualForestPos;

        public boolean forbidPortalNearPlayer = false;
        public int noPortalPlayerRadius = 128;
        public PortalNoBuildMode noPortalMode = PortalNoBuildMode.BOTH;
        public boolean blockPortalIgnite = true;

        public boolean pinnedNoPortalEnabled = false;
        public BlockPos pinnedNoPortalCenter;
        public String pinnedNoPortalDim = "minecraft:overworld";
        public int pinnedNoPortalRadius = 128;

        public BaseState(Runnable onMutate) {
            this.onMutate = onMutate != null ? onMutate : () -> {};
        }

        private void dirty() {
            onMutate.run();
        }

        public synchronized void reset() {
            zones.clear();
            baseProtectBreak = true;
            showBaseOnMap = true;
            baseDimension = "minecraft:overworld";
            beds.clear();
            manualBedPos = null;
            depositChests.clear();
            bufferChests.clear();
            gearChests.clear();
            craftingTables.clear();
            furnaces.clear();
            smithingTables.clear();
            enderChests.clear();
            portals.clear();
            manualForestPos = null;
            forbidPortalNearPlayer = false;
            noPortalPlayerRadius = 128;
            noPortalMode = PortalNoBuildMode.BOTH;
            blockPortalIgnite = true;
            pinnedNoPortalEnabled = false;
            pinnedNoPortalCenter = null;
            pinnedNoPortalDim = "minecraft:overworld";
            pinnedNoPortalRadius = 128;
        }

        public synchronized List<BaseZone> getZones() {
            return new ArrayList<>(zones);
        }

        public synchronized List<BaseZone> zonesForDimension(String dim) {
            if (dim == null || zones.isEmpty()) return List.of();
            List<BaseZone> out = new ArrayList<>();
            for (BaseZone z : zones) {
                if (dim.equals(z.dimension())) out.add(z);
            }
            return out;
        }

        public synchronized BaseZone addZone(BaseZone zone) {
            if (zone == null) return null;
            BaseZone norm = zone.normalized();
            zones.removeIf(z -> z.id().equals(norm.id()) || (z.name().equalsIgnoreCase(norm.name()) && z.dimension().equals(norm.dimension())));
            zones.add(norm);
            dirty();
            return norm;
        }

        public synchronized boolean removeZone(String idOrName) {
            if (idOrName == null) return false;
            String q = idOrName.trim();
            boolean removed = zones.removeIf(z -> z.id().equals(q) || z.name().equalsIgnoreCase(q));
            if (removed) dirty();
            return removed;
        }

        public synchronized boolean toggleZoneEnabled(String id) {
            for (int i = 0; i < zones.size(); i++) {
                BaseZone z = zones.get(i);
                if (z.id().equals(id)) {
                    zones.set(i, new BaseZone(z.id(), z.name(), z.dimension(), z.minX(), z.minY(), z.minZ(),
                            z.maxX(), z.maxY(), z.maxZ(), z.protectBreak(), !z.enabled()));
                    dirty();
                    return true;
                }
            }
            return false;
        }

        public synchronized boolean toggleZoneProtect(String id) {
            for (int i = 0; i < zones.size(); i++) {
                BaseZone z = zones.get(i);
                if (z.id().equals(id)) {
                    zones.set(i, new BaseZone(z.id(), z.name(), z.dimension(), z.minX(), z.minY(), z.minZ(),
                            z.maxX(), z.maxY(), z.maxZ(), !z.protectBreak(), z.enabled()));
                    dirty();
                    return true;
                }
            }
            return false;
        }

        public synchronized void clearZonesForDimension(String dim) {
            boolean removed = dim == null ? !zones.isEmpty() : zones.removeIf(z -> dim.equals(z.dimension()));
            if (dim == null) zones.clear();
            if (removed) dirty();
        }

        public synchronized String nextZoneName(String basePrefix, String dim) {
            int n = 1;
            while (true) {
                String candidate = n == 1 ? basePrefix : basePrefix + " " + n;
                boolean exists = false;
                for (BaseZone z : zones) {
                    if (z.dimension().equals(dim) && z.name().equalsIgnoreCase(candidate)) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) return candidate;
                n++;
            }
        }

        public synchronized boolean isProtected(BlockPos pos, String dim) {
            return isProtectedWithMargin(pos, dim, 0);
        }

        public synchronized boolean isProtectedWithMargin(BlockPos pos, String dim, int margin) {
            if (!baseProtectBreak || pos == null || dim == null) return false;
            for (BaseZone z : zones) {
                if (z.enabled() && z.protectBreak() && z.containsWithMargin(pos, dim, margin)) {
                    return true;
                }
            }
            return false;
        }

        public synchronized boolean isProtectedXZWithMargin(int x, int z, String dim, int margin) {
            if (!baseProtectBreak || dim == null) return false;
            for (BaseZone zone : zones) {
                if (zone.enabled() && zone.protectBreak() && zone.containsXZWithMargin(x, z, dim, margin)) {
                    return true;
                }
            }
            return false;
        }

        public synchronized boolean isInsideAnyBase(BlockPos pos, String dim) {
            if (pos == null || dim == null) return false;
            for (BaseZone z : zones) {
                if (z.enabled() && z.contains(pos, dim)) return true;
            }
            return false;
        }

        public synchronized boolean addBed(BlockPos pos, String dim) {
            if (pos == null) return false;
            if (dim != null) baseDimension = dim;
            for (BlockPos b : beds) {
                if (b.distSqr(pos) <= 4.0) return false;
            }
            beds.add(pos.immutable());
            dirty();
            return true;
        }

        public synchronized void setManualBedPos(BlockPos pos, String dim) {
            if (dim != null && pos != null) baseDimension = dim;
            manualBedPos = pos != null ? pos.immutable() : null;
            dirty();
        }

        public synchronized BlockPos effectiveBedPos() {
            if (manualBedPos != null) return manualBedPos;
            return beds.isEmpty() ? null : beds.get(0);
        }

        public synchronized void clearBeds() {
            boolean ch = !beds.isEmpty() || manualBedPos != null;
            beds.clear();
            manualBedPos = null;
            if (ch) dirty();
        }

        public synchronized boolean addDepositChest(BlockPos pos, String dim) {
            return addUniquePos(depositChests, pos, dim);
        }

        public synchronized boolean removeDepositChest(BlockPos pos) {
            boolean rem = pos != null && depositChests.remove(pos);
            if (rem) dirty();
            return rem;
        }

        public synchronized void clearDepositChests() {
            if (!depositChests.isEmpty()) {
                depositChests.clear();
                dirty();
            }
        }

        public synchronized boolean addBufferChest(BlockPos pos, String dim) {
            return addUniquePos(bufferChests, pos, dim);
        }

        public synchronized boolean removeBufferChest(BlockPos pos) {
            boolean rem = pos != null && bufferChests.remove(pos);
            if (rem) dirty();
            return rem;
        }

        public synchronized void clearBufferChests() {
            if (!bufferChests.isEmpty()) {
                bufferChests.clear();
                dirty();
            }
        }

        public synchronized boolean isBufferChest(BlockPos pos, BlockPos otherHalf) {
            return (pos != null && bufferChests.contains(pos))
                    || (otherHalf != null && bufferChests.contains(otherHalf));
        }

        public synchronized boolean toggleBufferChest(BlockPos pos, BlockPos otherHalf, String dim) {
            if (pos == null) return false;
            if (isBufferChest(pos, otherHalf)) {
                boolean rem = bufferChests.remove(pos);
                if (otherHalf != null) {
                    rem |= bufferChests.remove(otherHalf);
                }
                if (rem) dirty();
                return false;
            }
            addBufferChest(pos, dim);
            return true;
        }

        public synchronized boolean addGearChest(BlockPos pos, String dim) {
            return addUniquePos(gearChests, pos, dim);
        }

        public synchronized boolean removeGearChest(BlockPos pos) {
            boolean rem = pos != null && gearChests.remove(pos);
            if (rem) dirty();
            return rem;
        }

        public synchronized void clearGearChests() {
            if (!gearChests.isEmpty()) {
                gearChests.clear();
                dirty();
            }
        }

        public synchronized boolean addCraftingTable(BlockPos pos, String dim) {
            return addUniquePos(craftingTables, pos, dim);
        }

        public synchronized boolean addFurnace(BlockPos pos, String dim) {
            return addUniquePos(furnaces, pos, dim);
        }

        public synchronized boolean addSmithingTable(BlockPos pos, String dim) {
            return addUniquePos(smithingTables, pos, dim);
        }

        public synchronized boolean addEnderChest(BlockPos pos, String dim) {
            return addUniquePos(enderChests, pos, dim);
        }

        private boolean addUniquePos(List<BlockPos> list, BlockPos pos, String dim) {
            if (pos == null) return false;
            boolean hasAnyBaseObj = !beds.isEmpty() || manualBedPos != null
                        || !depositChests.isEmpty() || !bufferChests.isEmpty() || !gearChests.isEmpty()
                    || !craftingTables.isEmpty() || !furnaces.isEmpty()
                    || !smithingTables.isEmpty() || !enderChests.isEmpty();
            if (dim != null) {
                if (!hasAnyBaseObj || baseDimension == null || baseDimension.isEmpty()) {
                    baseDimension = dim;
                } else if (!dim.equals(baseDimension)) {
                    return false;
                }
            }
            BlockPos imm = pos.immutable();
            if (list.contains(imm)) return false;
            list.add(imm);
            dirty();
            return true;
        }

        public synchronized boolean addOrUpdatePortal(PortalEntry incoming) {
            if (incoming == null) return false;
            for (int i = 0; i < portals.size(); i++) {
                PortalEntry existing = portals.get(i);
                if (existing.dimension().equals(incoming.dimension()) && existing.pos().distSqr(incoming.pos()) <= 100.0) {
                    BlockPos linked = incoming.linkedPos() != null ? incoming.linkedPos() : existing.linkedPos();
                    boolean auto = existing.autoDetected() && incoming.autoDetected();
                    long seen = Math.max(existing.lastSeenMs(), incoming.lastSeenMs());
                    portals.set(i, new PortalEntry(existing.name(), existing.dimension(), existing.pos(), linked, auto, seen));
                    dirty();
                    return false;
                }
            }
            portals.removeIf(p -> p.name().equalsIgnoreCase(incoming.name()));
            portals.add(incoming);
            dirty();
            return true;
        }

        public synchronized boolean removePortal(String name) {
            if (name == null) return false;
            boolean rem = portals.removeIf(p -> p.name().equalsIgnoreCase(name.trim()));
            if (rem) dirty();
            return rem;
        }

        public synchronized void clearPortals() {
            if (!portals.isEmpty()) {
                portals.clear();
                dirty();
            }
        }

        public synchronized PortalEntry findNearestPortal(BlockPos from, String dim, double maxDist) {
            if (from == null || dim == null) return null;
            double maxDistSq = maxDist > 0 ? maxDist * maxDist : Double.MAX_VALUE;
            PortalEntry best = null;
            double bestDistSq = Double.MAX_VALUE;
            for (PortalEntry p : portals) {
                if (!dim.equals(p.dimension())) continue;
                double d = p.pos().distSqr(from);
                if (d <= maxDistSq && d < bestDistSq) {
                    bestDistSq = d;
                    best = p;
                }
            }
            return best;
        }

        public synchronized String nextAutoPortalName(String dim) {
            String prefix = "minecraft:the_nether".equals(dim) ? "nether_portal_"
                    : ("minecraft:the_end".equals(dim) ? "end_portal_" : "ow_portal_");
            int idx = 1;
            while (true) {
                String candidate = prefix + idx;
                boolean exists = false;
                for (PortalEntry p : portals) {
                    if (p.name().equalsIgnoreCase(candidate)) {
                        exists = true;
                        break;
                    }
                }
                if (!exists) return candidate;
                idx++;
            }
        }

        public synchronized void setPinnedNoPortalAnchor(BlockPos center, String dim, int radius) {
            pinnedNoPortalCenter = center != null ? center.immutable() : null;
            pinnedNoPortalDim = dim != null ? dim : "minecraft:overworld";
            pinnedNoPortalRadius = Math.max(8, radius);
            pinnedNoPortalEnabled = pinnedNoPortalCenter != null;
            dirty();
        }

        public synchronized void clearPinnedNoPortalAnchor() {
            pinnedNoPortalEnabled = false;
            pinnedNoPortalCenter = null;
            dirty();
        }

        public synchronized void setManualForestPos(BlockPos pos) {
            manualForestPos = pos != null ? pos.immutable() : null;
            dirty();
        }

        public synchronized void setBaseProtectBreak(boolean v) {
            baseProtectBreak = v;
            dirty();
        }

        public synchronized void setShowBaseOnMap(boolean v) {
            showBaseOnMap = v;
            dirty();
        }

        public synchronized void setForbidPortalNearPlayer(boolean v) {
            forbidPortalNearPlayer = v;
            dirty();
        }

        public synchronized void setNoPortalPlayerRadius(int r) {
            noPortalPlayerRadius = Math.max(8, Math.min(2048, r));
            dirty();
        }

        public synchronized void setNoPortalMode(PortalNoBuildMode mode) {
            noPortalMode = mode != null ? mode : PortalNoBuildMode.BOTH;
            dirty();
        }

        public synchronized void setBlockPortalIgnite(boolean v) {
            blockPortalIgnite = v;
            dirty();
        }

        public synchronized PortalBuildCheck canBuildPortalAt(
                BlockPos candidate,
                String dim,
                BlockPos anchorOrPlayerPos,
                Collection<BlockPos> otherPlayers
        ) {
            if (candidate == null || dim == null) {
                return new PortalBuildCheck(false, "Invalid coordinates or dimension");
            }
            if (isProtected(candidate, dim)) {
                return new PortalBuildCheck(false, "Inside protected Base Zone");
            }
            if (pinnedNoPortalEnabled && pinnedNoPortalCenter != null && dim.equals(pinnedNoPortalDim)) {
                if (horizDistSq(candidate, pinnedNoPortalCenter) <= (long) pinnedNoPortalRadius * pinnedNoPortalRadius) {
                    return new PortalBuildCheck(false, "Within pinned no-portal radius (" + pinnedNoPortalRadius + "m)");
                }
            }
            if (forbidPortalNearPlayer && noPortalPlayerRadius > 0) {
                long rSq = (long) noPortalPlayerRadius * noPortalPlayerRadius;
                PortalNoBuildMode mode = noPortalMode != null ? noPortalMode : PortalNoBuildMode.BOTH;
                if ((mode == PortalNoBuildMode.ANCHOR_OR_START || mode == PortalNoBuildMode.BOTH)
                        && anchorOrPlayerPos != null
                        && horizDistSq(candidate, anchorOrPlayerPos) <= rSq) {
                    return new PortalBuildCheck(false, "Within " + noPortalPlayerRadius + "m of player/anchor");
                }
                if ((mode == PortalNoBuildMode.OTHER_PLAYERS || mode == PortalNoBuildMode.BOTH) && otherPlayers != null) {
                    for (BlockPos other : otherPlayers) {
                        if (other != null && horizDistSq(candidate, other) <= rSq) {
                            return new PortalBuildCheck(false, "Within " + noPortalPlayerRadius + "m of another player");
                        }
                    }
                }
            }
            return new PortalBuildCheck(true, "");
        }

        private static long horizDistSq(BlockPos a, BlockPos b) {
            long dx = (long) a.getX() - b.getX();
            long dz = (long) a.getZ() - b.getZ();
            return dx * dx + dz * dz;
        }

        public synchronized Properties toProperties() {
            Properties p = new Properties();
            p.setProperty("baseProtectBreak", Boolean.toString(baseProtectBreak));
            p.setProperty("showBaseOnMap", Boolean.toString(showBaseOnMap));
            p.setProperty("baseDimension", baseDimension);
            p.setProperty("forbidPortalNearPlayer", Boolean.toString(forbidPortalNearPlayer));
            p.setProperty("noPortalPlayerRadius", Integer.toString(noPortalPlayerRadius));
            p.setProperty("noPortalMode", noPortalMode.name());
            p.setProperty("blockPortalIgnite", Boolean.toString(blockPortalIgnite));

            p.setProperty("pinnedNoPortalEnabled", Boolean.toString(pinnedNoPortalEnabled));
            p.setProperty("pinnedNoPortalDim", pinnedNoPortalDim);
            p.setProperty("pinnedNoPortalRadius", Integer.toString(pinnedNoPortalRadius));
            if (pinnedNoPortalCenter != null) p.setProperty("pinnedNoPortalCenter", fmtPos(pinnedNoPortalCenter));
            if (manualBedPos != null) p.setProperty("manualBedPos", fmtPos(manualBedPos));
            if (manualForestPos != null) p.setProperty("manualForestPos", fmtPos(manualForestPos));

            p.setProperty("zoneCount", Integer.toString(zones.size()));
            for (int i = 0; i < zones.size(); i++) {
                BaseZone z = zones.get(i);
                p.setProperty("zone." + i + ".id", z.id());
                p.setProperty("zone." + i + ".name", z.name());
                p.setProperty("zone." + i + ".dim", z.dimension());
                p.setProperty("zone." + i + ".bounds",
                        z.minX() + "," + z.minY() + "," + z.minZ() + "," + z.maxX() + "," + z.maxY() + "," + z.maxZ());
                p.setProperty("zone." + i + ".protect", Boolean.toString(z.protectBreak()));
                p.setProperty("zone." + i + ".enabled", Boolean.toString(z.enabled()));
            }

            writePosList(p, "bed", beds);
            writePosList(p, "depositChest", depositChests);
            writePosList(p, "bufferChest", bufferChests);
            writePosList(p, "gearChest", gearChests);
            writePosList(p, "table", craftingTables);
            writePosList(p, "furnace", furnaces);
            writePosList(p, "smithingTable", smithingTables);
            writePosList(p, "enderChest", enderChests);

            p.setProperty("portalCount", Integer.toString(portals.size()));
            for (int i = 0; i < portals.size(); i++) {
                PortalEntry pe = portals.get(i);
                p.setProperty("portal." + i + ".name", pe.name());
                p.setProperty("portal." + i + ".dim", pe.dimension());
                p.setProperty("portal." + i + ".pos", fmtPos(pe.pos()));
                if (pe.linkedPos() != null) p.setProperty("portal." + i + ".linked", fmtPos(pe.linkedPos()));
                p.setProperty("portal." + i + ".auto", Boolean.toString(pe.autoDetected()));
                p.setProperty("portal." + i + ".seen", Long.toString(pe.lastSeenMs()));
            }
            return p;
        }

        public synchronized void fromProperties(Properties p) {
            reset();
            if (p == null) return;
            baseProtectBreak = Boolean.parseBoolean(p.getProperty("baseProtectBreak", "true"));
            showBaseOnMap = Boolean.parseBoolean(p.getProperty("showBaseOnMap", "true"));
            baseDimension = p.getProperty("baseDimension", "minecraft:overworld");
            forbidPortalNearPlayer = Boolean.parseBoolean(p.getProperty("forbidPortalNearPlayer", "false"));
            noPortalPlayerRadius = Math.max(8, Math.min(2048, parseInt(p.getProperty("noPortalPlayerRadius"), 128)));
            try {
                noPortalMode = PortalNoBuildMode.valueOf(p.getProperty("noPortalMode", PortalNoBuildMode.BOTH.name()));
            } catch (IllegalArgumentException ignored) {
                noPortalMode = PortalNoBuildMode.BOTH;
            }
            blockPortalIgnite = Boolean.parseBoolean(p.getProperty("blockPortalIgnite", "true"));

            pinnedNoPortalEnabled = Boolean.parseBoolean(p.getProperty("pinnedNoPortalEnabled", "false"));
            pinnedNoPortalDim = p.getProperty("pinnedNoPortalDim", "minecraft:overworld");
            pinnedNoPortalRadius = Math.max(8, parseInt(p.getProperty("pinnedNoPortalRadius"), 128));
            pinnedNoPortalCenter = parsePos(p.getProperty("pinnedNoPortalCenter"));
            manualBedPos = parsePos(p.getProperty("manualBedPos"));
            manualForestPos = parsePos(p.getProperty("manualForestPos"));

            int zc = Math.max(0, parseInt(p.getProperty("zoneCount"), 0));
            for (int i = 0; i < zc; i++) {
                String name = p.getProperty("zone." + i + ".name", "").trim();
                String dim = p.getProperty("zone." + i + ".dim", "minecraft:overworld").trim();
                String bounds = p.getProperty("zone." + i + ".bounds", "");
                String[] parts = bounds.split(",");
                if (name.isEmpty() || parts.length != 6) continue;
                try {
                    String id = p.getProperty("zone." + i + ".id", UUID.randomUUID().toString());
                    int x1 = Integer.parseInt(parts[0].trim());
                    int y1 = Integer.parseInt(parts[1].trim());
                    int z1 = Integer.parseInt(parts[2].trim());
                    int x2 = Integer.parseInt(parts[3].trim());
                    int y2 = Integer.parseInt(parts[4].trim());
                    int z2 = Integer.parseInt(parts[5].trim());
                    boolean prot = Boolean.parseBoolean(p.getProperty("zone." + i + ".protect", "true"));
                    boolean en = Boolean.parseBoolean(p.getProperty("zone." + i + ".enabled", "true"));
                    zones.add(new BaseZone(id, name, dim, x1, y1, z1, x2, y2, z2, prot, en).normalized());
                } catch (NumberFormatException ignored) {
                }
            }

            readPosList(p, "bed", beds);
            readPosList(p, "depositChest", depositChests);
            readPosList(p, "bufferChest", bufferChests);
            readPosList(p, "gearChest", gearChests);
            readPosList(p, "table", craftingTables);
            readPosList(p, "furnace", furnaces);
            readPosList(p, "smithingTable", smithingTables);
            readPosList(p, "enderChest", enderChests);
            if ("minecraft:the_nether".equals(baseDimension) && (!beds.isEmpty() || manualBedPos != null)) {
                baseDimension = "minecraft:overworld";
            }

            int pc = Math.max(0, parseInt(p.getProperty("portalCount"), 0));
            for (int i = 0; i < pc; i++) {
                String name = p.getProperty("portal." + i + ".name", "").trim();
                String dim = p.getProperty("portal." + i + ".dim", "minecraft:overworld").trim();
                BlockPos pos = parsePos(p.getProperty("portal." + i + ".pos"));
                if (name.isEmpty() || pos == null) continue;
                BlockPos linked = parsePos(p.getProperty("portal." + i + ".linked"));
                boolean auto = Boolean.parseBoolean(p.getProperty("portal." + i + ".auto", "true"));
                long seen = parseLong(p.getProperty("portal." + i + ".seen"), 0L);
                portals.add(new PortalEntry(name, dim, pos, linked, auto, seen));
            }
        }

        private static void writePosList(Properties p, String key, List<BlockPos> list) {
            p.setProperty(key + "Count", Integer.toString(list.size()));
            for (int i = 0; i < list.size(); i++) {
                p.setProperty(key + "." + i, fmtPos(list.get(i)));
            }
        }

        private static void readPosList(Properties p, String key, List<BlockPos> out) {
            int count = Math.max(0, parseInt(p.getProperty(key + "Count"), 0));
            for (int i = 0; i < count; i++) {
                BlockPos pos = parsePos(p.getProperty(key + "." + i));
                if (pos != null && !out.contains(pos)) out.add(pos);
            }
        }

        private static String fmtPos(BlockPos pos) {
            return pos.getX() + "," + pos.getY() + "," + pos.getZ();
        }

        private static BlockPos parsePos(String raw) {
            if (raw == null || raw.isBlank()) return null;
            String[] parts = raw.trim().split(",");
            if (parts.length != 3) return null;
            try {
                return new BlockPos(
                        Integer.parseInt(parts[0].trim()),
                        Integer.parseInt(parts[1].trim()),
                        Integer.parseInt(parts[2].trim())
                );
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        private static int parseInt(String raw, int def) {
            if (raw == null) return def;
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }

        private static long parseLong(String raw, long def) {
            if (raw == null) return def;
            try {
                return Long.parseLong(raw.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
    }

    private static final String FILE_NAME = "chunkvault_base.properties";
    private static final long SAVE_DEBOUNCE_MS = 1_500L;

    private static final Object WRITE_LOCK = new Object();
    private static final AtomicInteger REVISION = new AtomicInteger();
    private static final AtomicBoolean SAVE_SCHEDULED = new AtomicBoolean();
    private static final ScheduledExecutorService IO = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "chunkvault-base-io");
        t.setDaemon(true);
        return t;
    });

    private static final BaseState STATE = new BaseState(BaseAreaStore::markDirty);

    private static volatile Path activeProjectDir;
    private static volatile Path activeFile = globalFile();
    private static volatile boolean dirty;

    // Transient UI/runtime anchors
    public static volatile BlockPos sessionPortalAnchor;
    public static volatile BlockPos activeForestTarget;
    private static volatile BlockPos tempShulkerBreakPos;
    private static volatile long lastPortalWarnMs;

    static {
        loadGlobalFallback();
    }

    private BaseAreaStore() {}

    public static BaseState state() {
        return STATE;
    }

    private static Path globalFile() {
        return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
    }

    private static boolean samePath(Path a, Path b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
    }

    public static int revision() {
        return REVISION.get();
    }

    public static void loadGlobalFallback() {
        Path gf = globalFile();
        Properties p = readProperties(gf);
        synchronized (STATE) {
            if (activeProjectDir == null) {
                STATE.fromProperties(p);
                activeFile = gf;
                dirty = false;
                REVISION.incrementAndGet();
            }
        }
    }

    public static void loadForProject(Path projectDir) {
        if (projectDir == null) {
            clear();
            return;
        }
        flushNow();
        Path file = projectDir.resolve(FILE_NAME);
        Properties p = readProperties(file);
        synchronized (STATE) {
            STATE.fromProperties(p);
            activeProjectDir = projectDir;
            activeFile = file;
            dirty = false;
            REVISION.incrementAndGet();
        }
    }

    public static void clear() {
        flushNow();
        Path gf = globalFile();
        Properties p = readProperties(gf);
        synchronized (STATE) {
            STATE.fromProperties(p);
            activeProjectDir = null;
            activeFile = gf;
            dirty = false;
            REVISION.incrementAndGet();
        }
    }

    public static void clearIfProject(Path projectDir) {
        if (projectDir == null || !samePath(projectDir, activeProjectDir)) {
            return;
        }
        flushNow();
        clear();
    }

    private static void markDirty() {
        dirty = true;
        REVISION.incrementAndGet();
        if (SAVE_SCHEDULED.compareAndSet(false, true)) {
            IO.schedule(() -> {
                SAVE_SCHEDULED.set(false);
                flushNow();
            }, SAVE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    public static void flushNow() {
        Path target;
        Properties props;
        synchronized (STATE) {
            if (!dirty) return;
            target = activeFile;
            props = STATE.toProperties();
            dirty = false;
        }
        writeProperties(target, props);
    }

    private static Properties readProperties(Path file) {
        Properties p = new Properties();
        if (file == null || !Files.isRegularFile(file)) return p;
        try (var in = Files.newInputStream(file)) {
            p.load(in);
        } catch (Exception e) {
            System.err.println("[ChunkVault] Failed to load " + file + ": " + e);
        }
        return p;
    }

    private static void writeProperties(Path file, Properties props) {
        if (file == null) return;
        synchronized (WRITE_LOCK) {
            try {
                Files.createDirectories(file.getParent());
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                try (var out = Files.newOutputStream(tmp)) {
                    props.store(out, "ChunkVault Base Zones & Objects");
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                System.err.println("[ChunkVault] Failed to save " + file + ": " + e);
            }
        }
    }

    // --- Convenience delegates ---

    public static List<BaseZone> zones() {
        return STATE.getZones();
    }

    public static List<BaseZone> zonesForDimension(String dim) {
        return STATE.zonesForDimension(dim);
    }

    public static BaseZone addZoneFromBlocks(String dim, String name, int x1, int z1, int x2, int z2) {
        String resolvedName = (name == null || name.isBlank()) ? STATE.nextZoneName("База", dim) : name.trim();
        return STATE.addZone(new BaseZone(
                UUID.randomUUID().toString(), resolvedName, dim,
                x1, -64, z1, x2, 319, z2, true, true
        ));
    }

    public static BaseZone addZoneRadius(String dim, String name, int cx, int cz, int radiusBlocks) {
        int r = Math.max(8, radiusBlocks);
        String resolvedName = (name == null || name.isBlank()) ? STATE.nextZoneName("База", dim) : name.trim();
        return STATE.addZone(new BaseZone(
                UUID.randomUUID().toString(), resolvedName, dim,
                cx - r, -64, cz - r, cx + r, 319, cz + r, true, true
        ));
    }

    public static boolean isProtected(BlockPos pos, String dim) {
        return STATE.isProtected(pos, dim);
    }

    public static boolean isProtectedWithMargin(BlockPos pos, String dim, int margin) {
        return STATE.isProtectedWithMargin(pos, dim, margin);
    }

    public static boolean isProtectedXZWithMargin(int x, int z, String dim, int margin) {
        return STATE.isProtectedXZWithMargin(x, z, dim, margin);
    }

    public static void setTempShulkerBreakPos(BlockPos pos) {
        tempShulkerBreakPos = pos != null ? pos.immutable() : null;
    }

    public static boolean shouldBlockBreak(BlockPos pos) {
        if (pos == null) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return false;
        if (tempShulkerBreakPos != null && tempShulkerBreakPos.equals(pos)
                && mc.level.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock) {
            return false;
        }
        return STATE.isProtected(pos, mc.level.dimension().identifier().toString());
    }

    public static PortalBuildCheck checkPortalBuildAllowed(BlockPos candidate) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return new PortalBuildCheck(true, "");
        }
        String dim = mc.level.dimension().identifier().toString();
        BlockPos anchor = sessionPortalAnchor != null ? sessionPortalAnchor : mc.player.blockPosition();
        List<BlockPos> others = new ArrayList<>();
        for (AbstractClientPlayer other : mc.level.players()) {
            if (other != mc.player && !other.isRemoved() && other.isAlive()) {
                others.add(other.blockPosition());
            }
        }
        return STATE.canBuildPortalAt(candidate, dim, anchor, others);
    }

    public static boolean shouldBlockPortalIgnite(LocalPlayer player, InteractionHand hand, BlockHitResult hit) {
        if (player == null || hand == null || hit == null || !STATE.blockPortalIgnite) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return false;

        ItemStack held = player.getItemInHand(hand);
        if (!held.is(Items.FLINT_AND_STEEL) && !held.is(Items.FIRE_CHARGE)) return false;

        BlockPos hitPos = hit.getBlockPos();
        BlockPos firePos = hitPos.relative(hit.getDirection());
        boolean obsidianFrame = mc.level.getBlockState(hitPos).is(Blocks.OBSIDIAN);
        if (!obsidianFrame) {
            for (Direction dir : Direction.values()) {
                if (mc.level.getBlockState(firePos.relative(dir)).is(Blocks.OBSIDIAN)) {
                    obsidianFrame = true;
                    break;
                }
            }
        }
        if (!obsidianFrame) return false;

        PortalBuildCheck check = checkPortalBuildAllowed(firePos);
        if (!check.allowed()) {
            long now = System.currentTimeMillis();
            if (now - lastPortalWarnMs > 1500L) {
                lastPortalWarnMs = now;
                player.sendSystemMessage(Component.literal("§c[ChunkVault] " + Lang.s("bot.portal.blocked", check.reason())));
            }
            return true;
        }
        return false;
    }
}

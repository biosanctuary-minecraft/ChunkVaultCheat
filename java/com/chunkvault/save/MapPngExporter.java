package com.chunkvault.save;

import com.chunkvault.Lang;
import com.chunkvault.gui.MapCache;
import com.chunkvault.gui.ProjectMap;
import com.chunkvault.state.AreaPlan;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

public final class MapPngExporter {

    private static final int MAX_DIM_PX = 4096;
    private static final AtomicBoolean EXPORTING = new AtomicBoolean();

    private MapPngExporter() {}

    public static boolean isExporting() {
        return EXPORTING.get();
    }

    public static boolean exportCurrentDimensionAsync(String dimensionId, Consumer<String> onStatus) {
        if (!ProjectMap.isOpen()) {
            if (onStatus != null) {
                onStatus.accept(Lang.s("db.no_project"));
            }
            return false;
        }
        if (!EXPORTING.compareAndSet(false, true)) {
            if (onStatus != null) {
                onStatus.accept(Lang.s("export.busy"));
            }
            return false;
        }

        String projectName = ProjectMap.name();
        Path projectDir = ProjectMap.root().resolve(projectName);
        boolean useArea = AreaPlan.isActive() && dimensionId.equals(AreaPlan.dimension());
        int areaMinCx = AreaPlan.minCx();
        int areaMaxCx = AreaPlan.maxCx();
        int areaMinCz = AreaPlan.minCz();
        int areaMaxCz = AreaPlan.maxCz();

        if (onStatus != null) {
            onStatus.accept(Lang.s("export.started"));
        }

        Thread t = new Thread(() -> {
            try {
                int[] bounds = useArea
                        ? new int[]{areaMinCx, areaMaxCx, areaMinCz, areaMaxCz}
                        : ProjectMap.getBounds(dimensionId);
                if (bounds == null || ProjectMap.chunkCount(dimensionId) == 0) {
                    notifyUser(onStatus, Lang.s("export.empty"), false);
                    return;
                }
                int minCx = bounds[0];
                int maxCx = bounds[1];
                int minCz = bounds[2];
                int maxCz = bounds[3];

                long chunksW = (long) maxCx - minCx + 1L;
                long chunksH = (long) maxCz - minCz + 1L;
                long maxChunksSide = Math.max(chunksW, chunksH);
                int ppc = 16;
                if (maxChunksSide * 16 > MAX_DIM_PX) ppc = 8;
                if (maxChunksSide * 8 > MAX_DIM_PX) ppc = 4;
                if (maxChunksSide * 4 > MAX_DIM_PX) ppc = 2;
                if (maxChunksSide * 2 > MAX_DIM_PX) ppc = 1;

                int stepChunks = 1;
                if (maxChunksSide > MAX_DIM_PX) {
                    stepChunks = (int) Math.ceil((double) maxChunksSide / MAX_DIM_PX);
                }

                int width = (int) Math.max(1, ((chunksW + stepChunks - 1) / stepChunks) * ppc);
                int height = (int) Math.max(1, ((chunksH + stepChunks - 1) / stepChunks) * ppc);
                byte[] rgb = new byte[width * height * 3];
                for (int i = 0; i < rgb.length; i += 3) {
                    rgb[i] = 11;
                    rgb[i + 1] = 11;
                    rgb[i + 2] = 15;
                }

                int rMinX = minCx >> 4;
                int rMaxX = maxCx >> 4;
                int rMinZ = minCz >> 4;
                int rMaxZ = maxCz >> 4;
                List<Long> regionList = new ArrayList<>(ProjectMap.regionKeys(dimensionId));
                int factor = ppc > 1 ? (16 / ppc) : 16;

                for (long rKey : regionList) {
                    int rx = MapCache.keyX(rKey);
                    int rz = MapCache.keyZ(rKey);
                    if (rx < rMinX || rx > rMaxX || rz < rMinZ || rz > rMaxZ) {
                        continue;
                    }
                    int[][] chunks = ProjectMap.readRegionForExport(dimensionId, rx, rz);
                    if (chunks == null) {
                        continue;
                    }
                    int baseCx = rx << 4;
                    int baseCz = rz << 4;
                    for (int i = 0; i < 256; i++) {
                        int[] px = chunks[i];
                        if (px == null) {
                            continue;
                        }
                        int cx = baseCx + (i & 15);
                        int cz = baseCz + (i >>> 4);
                        if (cx < minCx || cx > maxCx || cz < minCz || cz > maxCz) {
                            continue;
                        }
                        int gx = (cx - minCx) / stepChunks;
                        int gz = (cz - minCz) / stepChunks;
                        int baseX = gx * ppc;
                        int baseY = gz * ppc;
                        if (ppc == 1) {
                            putPixel(rgb, width, height, baseX, baseY, MapCache.averageColor(px));
                        } else if (ppc == 16) {
                            for (int py = 0; py < 16; py++) {
                                int row = py << 4;
                                for (int lx = 0; lx < 16; lx++) {
                                    putPixel(rgb, width, height, baseX + lx, baseY + py, px[row + lx]);
                                }
                            }
                        } else {
                            for (int py = 0; py < ppc; py++) {
                                for (int lx = 0; lx < ppc; lx++) {
                                    putPixel(rgb, width, height, baseX + lx, baseY + py,
                                            MapCache.downsampleBlock(px, lx, py, factor));
                                }
                            }
                        }
                    }
                }

                String dimClean = dimensionId.replace(':', '_');
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
                Path outDir = projectDir.resolve("exports");
                Files.createDirectories(outDir);
                String fileName = projectName + "_" + dimClean + "_" + ts + ".png";
                Path outFile = outDir.resolve(fileName);
                Path tmp = outDir.resolve(fileName + ".tmp");
                writeRgbPng(tmp, width, height, rgb);
                Files.move(tmp, outFile, StandardCopyOption.REPLACE_EXISTING);

                notifyUser(onStatus, Lang.s("export.done", fileName, width, height), true);
            } catch (Exception e) {
                notifyUser(onStatus, Lang.s("export.failed", String.valueOf(e.getMessage())), false);
            } finally {
                EXPORTING.set(false);
            }
        }, "chunkvault-png-export");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static void notifyUser(Consumer<String> onStatus, String msg, boolean ok) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (onStatus != null) {
                onStatus.accept(msg);
            }
            if (mc.player != null) {
                mc.player.sendSystemMessage(Component.literal((ok ? "§a" : "§c") + "[ChunkVault] " + msg));
            }
        });
    }

    private static void putPixel(byte[] rgb, int w, int h, int x, int y, int argb) {
        if (argb == 0 || x < 0 || x >= w || y < 0 || y >= h) {
            return;
        }
        int idx = (y * w + x) * 3;
        rgb[idx] = (byte) ((argb >> 16) & 0xFF);
        rgb[idx + 1] = (byte) ((argb >> 8) & 0xFF);
        rgb[idx + 2] = (byte) (argb & 0xFF);
    }

    private static void writeRgbPng(Path file, int width, int height, byte[] rgb) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(height * (width * 3 + 1));
        int stride = width * 3;
        for (int y = 0; y < height; y++) {
            raw.write(0);
            raw.write(rgb, y * stride, stride);
        }
        ByteArrayOutputStream idatBytes = new ByteArrayOutputStream();
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(idatBytes, deflater)) {
            dos.write(raw.toByteArray());
        } finally {
            deflater.end();
        }

        ByteArrayOutputStream png = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(png);
        out.write(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10});

        ByteArrayOutputStream ihdr = new ByteArrayOutputStream(13);
        DataOutputStream ihdrOut = new DataOutputStream(ihdr);
        ihdrOut.writeInt(width);
        ihdrOut.writeInt(height);
        ihdrOut.writeByte(8);
        ihdrOut.writeByte(2);
        ihdrOut.writeByte(0);
        ihdrOut.writeByte(0);
        ihdrOut.writeByte(0);
        writeChunk(out, "IHDR", ihdr.toByteArray());
        writeChunk(out, "IDAT", idatBytes.toByteArray());
        writeChunk(out, "IEND", new byte[0]);
        Files.write(file, png.toByteArray());
    }

    private static void writeChunk(DataOutputStream out, String type, byte[] data) throws IOException {
        byte[] typeBytes = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.writeInt(data.length);
        out.write(typeBytes);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        out.writeInt((int) crc.getValue());
    }
}

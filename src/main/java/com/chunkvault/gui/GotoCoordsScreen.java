package com.chunkvault.gui;

import com.chunkvault.ChunkVaultClient;
import com.chunkvault.Lang;
import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.GhastAutopilot;
import com.chunkvault.state.ChunkVaultSettings;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Quick coordinate input dialog for {@code /cv} Elytra autopilot flight.
 */
public class GotoCoordsScreen extends Screen {

    private static final int CARD_W = 310;
    private static final int CARD_H = 216;
    private static final Pattern INT_PATTERN = Pattern.compile("-?\\d+");

    private static String lastValX = "";
    private static String lastValZ = "";
    private static String lastValY = "";
    private static boolean lastLand = true;

    private final Screen parent;
    private final long openedAtMs = System.currentTimeMillis();

    private String valX = lastValX;
    private String valZ = lastValZ;
    private String valY = lastValY;
    private boolean landOnArrival = lastLand;
    private String error;
    private boolean suppressingPaste;

    private EditBox boxX;
    private EditBox boxZ;
    private EditBox boxY;

    private int landX0;
    private int landX1;
    private int landY0;
    private int landY1;

    private int seedBadgeX0;
    private int seedBadgeX1;
    private int seedBadgeY0;
    private int seedBadgeY1;

    private int btnY0;
    private int btnY1;
    private int flyX0;
    private int flyX1;
    private int stopX0;
    private int stopX1;
    private int cancelX0;
    private int cancelX1;

    public GotoCoordsScreen(Screen parent) {
        super(Lang.c("goto.input.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        super.init();
        int x0 = (this.width - CARD_W) / 2;
        int y0 = (this.height - CARD_H) / 2;
        int innerX = x0 + 14;
        int innerW = CARD_W - 28;
        int halfW = (innerW - 8) / 2;

        Minecraft mc = Minecraft.getInstance();
        String dim = mc.level != null ? mc.level.dimension().identifier().toString() : "minecraft:overworld";
        int defaultY = ChunkVaultSettings.get().autopilotTargetY(dim);

        boxX = new EditBox(this.font, innerX, y0 + 42, halfW, 20, Component.literal("X"));
        boxX.setMaxLength(32);
        boxX.setValue(valX);
        boxX.setHint(Component.literal("0"));
        boxX.setResponder(this::onXChanged);
        this.addRenderableWidget(boxX);

        boxZ = new EditBox(this.font, innerX + halfW + 8, y0 + 42, halfW, 20, Component.literal("Z"));
        boxZ.setMaxLength(16);
        boxZ.setValue(valZ);
        boxZ.setHint(Component.literal("0"));
        boxZ.setResponder(s -> {
            valZ = s;
            error = null;
        });
        this.addRenderableWidget(boxZ);

        boxY = new EditBox(this.font, innerX, y0 + 82, halfW, 20, Component.literal("Y"));
        boxY.setMaxLength(8);
        boxY.setValue(valY);
        boxY.setHint(Component.literal("Y=" + defaultY));
        boxY.setResponder(s -> {
            valY = s;
            error = null;
        });
        this.addRenderableWidget(boxY);

        landX0 = innerX + halfW + 8;
        landX1 = innerX + innerW;
        landY0 = y0 + 82;
        landY1 = landY0 + 20;

        seedBadgeX0 = innerX;
        seedBadgeX1 = innerX + innerW;
        seedBadgeY0 = y0 + 132;
        seedBadgeY1 = seedBadgeY0 + 18;

        boolean hasActive = ElytraAutopilot.get().isActive() || GhastAutopilot.get().isActive();
        btnY0 = y0 + CARD_H - 32;
        btnY1 = btnY0 + 22;
        if (hasActive) {
            int third = (innerW - 12) / 3;
            flyX0 = innerX;
            flyX1 = flyX0 + third;
            stopX0 = flyX1 + 6;
            stopX1 = stopX0 + third;
            cancelX0 = stopX1 + 6;
            cancelX1 = innerX + innerW;
        } else {
            flyX0 = innerX;
            flyX1 = innerX + halfW;
            stopX0 = 0;
            stopX1 = 0;
            cancelX0 = flyX1 + 8;
            cancelX1 = innerX + innerW;
        }

        this.setInitialFocus(boxX);
    }

    private void onXChanged(String raw) {
        valX = raw;
        error = null;
        if (suppressingPaste || raw == null) return;
        Matcher m = INT_PATTERN.matcher(raw);
        List<String> nums = new ArrayList<>();
        while (m.find()) {
            nums.add(m.group());
        }
        if (nums.size() >= 2) {
            suppressingPaste = true;
            try {
                if (nums.size() == 2) {
                    valX = nums.get(0);
                    valZ = nums.get(1);
                } else {
                    valX = nums.get(0);
                    valY = nums.get(1);
                    valZ = nums.get(2);
                }
                if (boxX != null) boxX.setValue(valX);
                if (boxY != null) boxY.setValue(valY);
                if (boxZ != null) boxZ.setValue(valZ);
            } finally {
                suppressingPaste = false;
            }
        }
    }

    private void tryLaunch() {
        try {
            int x = Integer.parseInt(valX.trim());
            int z = Integer.parseInt(valZ.trim());
            Integer optY = null;
            String yStr = valY != null ? valY.trim() : "";
            if (!yStr.isEmpty()) {
                optY = Integer.parseInt(yStr);
            }
            lastValX = Integer.toString(x);
            lastValZ = Integer.toString(z);
            lastValY = optY != null ? Integer.toString(optY) : "";
            lastLand = landOnArrival;

            if (ElytraAutopilot.get().startGoto(x, optY, z, landOnArrival)) {
                Minecraft.getInstance().setScreenAndShow(null);
            } else {
                error = Lang.s("autopilot.elytra.need_elytra");
            }
        } catch (NumberFormatException ex) {
            error = Lang.s("goto.input.err_number");
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        g.fill(0, 0, this.width, this.height, 0xD0080A10);

        int x0 = (this.width - CARD_W) / 2;
        int y0 = (this.height - CARD_H) / 2;
        int x1 = x0 + CARD_W;
        int y1 = y0 + CARD_H;
        int innerX = x0 + 14;
        int innerW = CARD_W - 28;
        int halfW = (innerW - 8) / 2;

        g.fill(x0 - 1, y0 - 1, x1 + 1, y1 + 1, 0xFF3A3A48);
        g.fill(x0, y0, x1, y1, 0xF514161C);
        g.fill(x0, y0, x1, y0 + 2, 0xFF38D8FF);

        g.centeredText(this.font, Lang.s("goto.input.title"), this.width / 2, y0 + 10, 0xFFFFFFFF);

        g.text(this.font, Lang.s("goto.input.x"), innerX, y0 + 30, 0xFF9AA4B8, true);
        g.text(this.font, Lang.s("goto.input.z"), innerX + halfW + 8, y0 + 30, 0xFF9AA4B8, true);
        g.text(this.font, Lang.s("goto.input.y_opt"), innerX, y0 + 70, 0xFF9AA4B8, true);

        boolean landHov = mouseX >= landX0 && mouseX < landX1 && mouseY >= landY0 && mouseY < landY1;
        g.fill(landX0, landY0, landX1, landY1, landHov ? 0xFFFFFFFF : (landOnArrival ? 0xFF38D8FF : 0xFF4A5064));
        g.fill(landX0 + 1, landY0 + 1, landX1 - 1, landY1 - 1,
                landOnArrival ? (landHov ? 0xFF20485C : 0xFF163242) : (landHov ? 0xFF343A4A : 0xFF1E222C));
        String landTxt = Lang.s("goto.input.land", landOnArrival ? Lang.s("common.on") : Lang.s("common.off"));
        g.centeredText(this.font, landTxt, (landX0 + landX1) / 2, landY0 + 6, landOnArrival ? 0xFFE0F8FF : 0xFFB0B8C8);

        int infoY = y0 + 112;
        if (error != null) {
            g.centeredText(this.font, error, this.width / 2, infoY, 0xFFFF6B6B);
        } else {
            String preview = buildDistancePreview();
            if (preview != null) {
                g.centeredText(this.font, preview, this.width / 2, infoY, 0xFF70FF90);
            }
        }

        Minecraft mc = Minecraft.getInstance();
        boolean inNether = mc.level != null && Level.NETHER.equals(mc.level.dimension());
        if (inNether) {
            boolean hasSeed = ChunkVaultSettings.get().hasEffectiveNetherSeed();
            boolean sHov = mouseX >= seedBadgeX0 && mouseX < seedBadgeX1 && mouseY >= seedBadgeY0 && mouseY < seedBadgeY1;
            int sBorder = sHov ? 0xFFFFFFFF : (hasSeed ? 0xFF2E8B57 : 0xFFB88628);
            int sBg = hasSeed ? (sHov ? 0xFF1E4A32 : 0xFF143222) : (sHov ? 0xFF4A3818 : 0xFF2E2210);
            g.fill(seedBadgeX0, seedBadgeY0, seedBadgeX1, seedBadgeY1, sBorder);
            g.fill(seedBadgeX0 + 1, seedBadgeY0 + 1, seedBadgeX1 - 1, seedBadgeY1 - 1, sBg);
            String sLbl = Lang.s(hasSeed ? "goto.input.nether_seed_ok" : "goto.input.nether_seed_none");
            g.centeredText(this.font, sLbl, (seedBadgeX0 + seedBadgeX1) / 2, seedBadgeY0 + 5,
                    hasSeed ? 0xFF7CE8A8 : 0xFFFFD070);
        }

        drawBtn(g, flyX0, flyX1, btnY0, btnY1, Lang.s("goto.input.fly"), mouseX, mouseY,
                0xFF50C878, 0xFF1F5236, 0xFF2D6B48, 0xFF90FFB0);
        if (stopX1 > stopX0) {
            drawBtn(g, stopX0, stopX1, btnY0, btnY1, Lang.s("goto.input.stop"), mouseX, mouseY,
                    0xFFD85050, 0xFF5A1D1D, 0xFF7A2828, 0xFFFFD0D0);
        }
        drawBtn(g, cancelX0, cancelX1, btnY0, btnY1, Lang.s("common.cancel"), mouseX, mouseY,
                0xFF4A5064, 0xFF1E222C, 0xFF343A4A, 0xFFFFFFFF);

        super.extractRenderState(g, mouseX, mouseY, partialTick);
    }

    private String buildDistancePreview() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return null;
        try {
            int x = Integer.parseInt(valX.trim());
            int z = Integer.parseInt(valZ.trim());
            double dx = x + 0.5 - mc.player.getX();
            double dz = z + 0.5 - mc.player.getZ();
            double dist = Math.hypot(dx, dz);
            String distStr = dist < 1000.0
                    ? Lang.s("hud.dist_m", Math.round(dist))
                    : Lang.s("hud.dist_km", String.format(Locale.ROOT, "%.1f", dist / 1000.0));
            return Lang.s("goto.input.dist", distStr, cardinalDir(dx, dz));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String cardinalDir(double dx, double dz) {
        if (Math.hypot(dx, dz) < 1.0) return "•";
        double ang = Math.toDegrees(Math.atan2(-dx, dz));
        String[] dirs = {"S", "SW", "W", "NW", "N", "NE", "E", "SE"};
        int idx = ((int) Math.round(ang / 45.0)) & 7;
        return dirs[idx];
    }

    private void drawBtn(GuiGraphicsExtractor g, int x0, int x1, int y0, int y1,
                         String label, int mx, int my, int border, int bg, int bgHover, int textColor) {
        boolean hov = mx >= x0 && mx < x1 && my >= y0 && my < y1;
        g.fill(x0, y0, x1, y1, hov ? 0xFFFFFFFF : border);
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, hov ? bgHover : bg);
        g.centeredText(this.font, label, (x0 + x1) / 2, y0 + 7, textColor);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            double mx = event.x();
            double my = event.y();
            if (mx >= landX0 && mx < landX1 && my >= landY0 && my < landY1) {
                UiSound.click();
                landOnArrival = !landOnArrival;
                return true;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null && Level.NETHER.equals(mc.level.dimension())
                    && mx >= seedBadgeX0 && mx < seedBadgeX1 && my >= seedBadgeY0 && my < seedBadgeY1) {
                UiSound.click();
                mc.setScreenAndShow(new SettingsScreen(this, SettingsScreen.TAB_AUTOPILOT));
                return true;
            }
            if (my >= btnY0 && my < btnY1) {
                if (mx >= flyX0 && mx < flyX1) {
                    UiSound.click();
                    tryLaunch();
                    return true;
                }
                if (stopX1 > stopX0 && mx >= stopX0 && mx < stopX1) {
                    UiSound.click();
                    ChunkVaultClient.stopAutopilot();
                    this.onClose();
                    return true;
                }
                if (mx >= cancelX0 && mx < cancelX1) {
                    UiSound.click();
                    this.onClose();
                    return true;
                }
            }
        }
        return super.mouseClicked(event, isDoubleClick);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.key() == InputConstants.KEY_TAB) {
            if (boxX != null && boxX.isFocused()) {
                this.setFocused(boxZ);
                return true;
            }
            if (boxZ != null && boxZ.isFocused()) {
                this.setFocused(boxY);
                return true;
            }
            if (boxY != null && boxY.isFocused()) {
                this.setFocused(boxX);
                return true;
            }
        }
        if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
            UiSound.click();
            tryLaunch();
            return true;
        }
        if (System.currentTimeMillis() - openedAtMs >= 180L
                && !(this.getFocused() instanceof EditBox eb && eb.canConsumeInput())
                && ChunkVaultClient.matchesCvGoto(event)) {
            this.onClose();
            return true;
        }
        if (event.key() == InputConstants.KEY_ESCAPE) {
            this.onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreenAndShow(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}

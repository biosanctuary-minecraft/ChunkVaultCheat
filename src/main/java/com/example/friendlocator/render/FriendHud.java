package com.example.friendlocator.render;

import com.example.friendlocator.FriendLocatorClient;
import com.example.friendlocator.config.FriendConfig;
import com.example.friendlocator.gui.FriendListScreen;
import com.example.friendlocator.gui.HudLayoutScreen;
import com.example.friendlocator.net.PositionSync;
import com.example.friendlocator.sync.DimUtil;
import com.example.friendlocator.sync.FriendStates;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** HUD: метки над друзьями и панель(и) со списком (координаты, HP, расстояние). */
public class FriendHud {

    // ------------------------------------------------------------------ цвета
    private static final int COLOR_OVER = 0x5AA7FF;   // синий — овер
    private static final int COLOR_NETHER = 0xFF5A1E; // огненно-рыжий/лавовый — незер
    private static final int COLOR_END = 0xB266FF;    // пурпурный — энд
    private static final int COLOR_UNKNOWN_DIM = 0xCCCCCC;
    private static final int COLOR_SEP = 0x909090;
    private static final int COLOR_HP = 0xFF5C5C;
    private static final int COLOR_HP_UNKNOWN = 0x777777;
    private static final int COLOR_NAME_OFFLINE = 0x777777;
    private static final int COLOR_HEADER = 0xFFFFFF;
    private static final int COLOR_EMPTY = 0x909090;

    private record Seg(String text, int color, int heartsFull, int heartsHalf, int heartsEmpty, boolean isHearts) {
        static Seg text(String t, int c) { return new Seg(t, c, 0, 0, 0, false); }
        static Seg hearts(int full, int half, int empty) { return new Seg("", 0, full, half, empty, true); }
        int width() {
            if (!isHearts) return 0; // текстовые — считаются через Font, см. Row.width
            int count = heartsFull + heartsHalf + heartsEmpty;
            return count <= 0 ? 0 : count * HEART_STEP - HEART_GAP;
        }
    }
    private record Row(List<Seg> segs) {
        static Row of(Seg... segs) {
            List<Seg> l = new ArrayList<>();
            Collections.addAll(l, segs);
            return new Row(l);
        }
        int width(Font f) {
            int w = 0;
            for (Seg s : segs) w += s.isHearts() ? s.width() : f.width(s.text());
            return w;
        }
    }

    // ------------------------------------------------------------------ пиксель-арт сердечки (как у игрока в HUD)
    private static final String[] HEART_SHAPE = {
            "  BBBB  ",
            " BLLRRB ",
            "BLPLRRRB",
            "BLLLRRRB",
            " BDLRRB ",
            "  BDRB  ",
            "   BB   ",
    };
    private static final int HEART_W = 8;
    private static final int HEART_H = 7;
    private static final int HEART_PX = 1;
    private static final int HEART_GAP = 1;
    private static final int HEART_STEP = HEART_W * HEART_PX + HEART_GAP;

    private static final int HEART_OUTLINE = 0xFF000000;
    private static final int HEART_RED = 0xFFEE0000;
    private static final int HEART_HILITE = 0xFFFFC7C6;
    private static final int HEART_SHADOW = 0xFFAE1216;
    private static final int HEART_EMPTY = 0xFF2B2B2B;

    private enum HeartKind { FULL, HALF, EMPTY }

    /** Рисует одно сердце нужного вида в позиции (x,y) — верхний левый угол. */
    private static void drawHeart(GuiGraphicsExtractor g, int x, int y, HeartKind kind) {
        for (int r = 0; r < HEART_H; r++) {
            String row = HEART_SHAPE[r];
            for (int c = 0; c < HEART_W; c++) {
                char ch = row.charAt(c);
                if (ch == ' ') continue;
                int color;
                switch (ch) {
                    case 'B' -> color = HEART_OUTLINE;
                    case 'P' -> color = kind == HeartKind.EMPTY ? HEART_EMPTY : HEART_HILITE;
                    case 'D' -> color = kind == HeartKind.EMPTY ? HEART_EMPTY : HEART_SHADOW;
                    case 'L' -> color = kind == HeartKind.EMPTY ? HEART_EMPTY : HEART_RED;
                    case 'R' -> color = kind == HeartKind.FULL ? HEART_RED : HEART_EMPTY;
                    default -> color = 0;
                }
                int px0 = x + c * HEART_PX;
                int py0 = y + r * HEART_PX;
                g.fill(px0, py0, px0 + HEART_PX, py0 + HEART_PX, color);
            }
        }
    }

    /** Рисует ряд сердец (full+half+empty) начиная с (x,y), возвращает занятую ширину. */
    private static int drawHeartsRow(GuiGraphicsExtractor g, int x, int y, Seg seg) {
        int xx = x;
        for (int i = 0; i < seg.heartsFull(); i++) { drawHeart(g, xx, y, HeartKind.FULL); xx += HEART_STEP; }
        for (int i = 0; i < seg.heartsHalf(); i++) { drawHeart(g, xx, y, HeartKind.HALF); xx += HEART_STEP; }
        for (int i = 0; i < seg.heartsEmpty(); i++) { drawHeart(g, xx, y, HeartKind.EMPTY); xx += HEART_STEP; }
        return Math.max(0, xx - x - HEART_GAP);
    }

    /** Что должен содержать модуль при построении строк. */
    private enum Content { COMBINED, COORDS_ONLY, HP_ONLY }

    private static final class Bounds {
        int x, y, w, h;
        boolean contains(double mx, double my) {
            return w > 0 && mx >= x && mx <= x + w && my >= y && my <= y + h;
        }
    }

    /** Границы главной панели (координаты, либо всё вместе) — для перетаскивания. */
    private static final Bounds mainBounds = new Bounds();
    /** Границы отдельного модуля HP (используется только при layout = separate). */
    private static final Bounds hpBounds = new Bounds();

    public static boolean mainContains(double mx, double my) { return mainBounds.contains(mx, my); }
    public static int mainPanelX() { return mainBounds.x + 2; }
    public static int mainPanelY() { return mainBounds.y + 2; }

    public static boolean hpPanelVisible() { return hpBounds.w > 0; }
    public static boolean hpContains(double mx, double my) { return hpBounds.contains(mx, my); }
    public static int hpPanelX() { return hpBounds.x + 2; }
    public static int hpPanelY() { return hpBounds.y + 2; }

    public static void clearHpBounds() { hpBounds.w = 0; }

    /** Совместимость: используется старым кодом как «главная панель». */
    public static boolean contains(double mx, double my) { return mainContains(mx, my); }
    public static int panelX() { return mainPanelX(); }
    public static int panelY() { return mainPanelY(); }

    /** Вызывается игрой каждый кадр (регистрируется через HudElementRegistry). */
    public static void render(GuiGraphicsExtractor graphics, DeltaTracker tickCounter) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) {
            mainBounds.w = 0;
            hpBounds.w = 0;
            return;
        }
        if (client.gui.hud.isHidden()) return;

        if (FriendLocatorClient.config.showWorldMarkers) {
            FriendMarkerRenderer.render(graphics, client);
        }
        // пока открыто меню мода или редактор позиции HUD — панели не дублируем поверх них
        if (client.gui.screen() instanceof FriendListScreen || client.gui.screen() instanceof HudLayoutScreen) {
            return;
        }

        FriendConfig cfg = FriendLocatorClient.config;
        if (cfg.showHud) {
            drawMain(graphics, client, false);
            if (isSeparate(cfg) && cfg.showHp) {
                drawHp(graphics, client, false);
            } else {
                hpBounds.w = 0;
            }
        } else {
            mainBounds.w = 0;
            hpBounds.w = 0;
        }
    }

    private static boolean isSeparate(FriendConfig cfg) {
        return FriendConfig.LAYOUT_SEPARATE.equals(cfg.layout);
    }

    /** Рисует главную панель («Друзья»: координаты, и HP тоже, если не включён отдельный модуль). */
    public static void drawMain(GuiGraphicsExtractor graphics, Minecraft client, boolean edit) {
        if (client == null || client.player == null || client.level == null) {
            mainBounds.w = 0;
            return;
        }
        FriendConfig cfg = FriendLocatorClient.config;
        Content content = isSeparate(cfg) ? Content.COORDS_ONLY : Content.COMBINED;
        List<Row> rows = buildRows(client, content);
        drawRows(graphics, client, rows, cfg.hudX, cfg.hudY, edit, mainBounds);
    }

    /** Рисует отдельный модуль HP (только когда layout = separate). */
    public static void drawHp(GuiGraphicsExtractor graphics, Minecraft client, boolean edit) {
        if (client == null || client.player == null || client.level == null) {
            hpBounds.w = 0;
            return;
        }
        FriendConfig cfg = FriendLocatorClient.config;
        List<Row> rows = buildRows(client, Content.HP_ONLY);
        drawRows(graphics, client, rows, cfg.hpX, cfg.hpY, edit, hpBounds);
    }

    /** Совместимость со старым вызовом (главная панель). */
    public static void drawPanel(GuiGraphicsExtractor graphics, Minecraft client, boolean edit) {
        drawMain(graphics, client, edit);
    }

    private static void drawRows(GuiGraphicsExtractor graphics, Minecraft client, List<Row> rows,
                                  int cfgX, int cfgY, boolean edit, Bounds bounds) {
        FriendConfig cfg = FriendLocatorClient.config;
        Font tr = client.font;

        float s = Math.max(0.5f, Math.min(3.0f, cfg.hudScale));
        int w = 0;
        for (Row r : rows) w = Math.max(w, r.width(tr));
        int h = rows.size() * 10;
        int scaledW = (int) Math.ceil(w * s);
        int scaledH = (int) Math.ceil(h * s);

        int sw = client.getWindow().getGuiScaledWidth();
        int sh = client.getWindow().getGuiScaledHeight();
        int x = Math.max(0, Math.min(cfgX, sw - scaledW));
        int y = Math.max(0, Math.min(cfgY, sh - scaledH));

        bounds.x = x - 2;
        bounds.y = y - 2;
        bounds.w = scaledW + 4;
        bounds.h = scaledH + 4;

        if (edit) { // подсветка и рамка — видно, что модуль можно двигать
            graphics.fill(bounds.x, bounds.y, bounds.x + bounds.w, bounds.y + bounds.h, 0x30FFFFFF);
            int c = 0xFFFFD75A;
            graphics.fill(bounds.x, bounds.y, bounds.x + bounds.w, bounds.y + 1, c);
            graphics.fill(bounds.x, bounds.y + bounds.h - 1, bounds.x + bounds.w, bounds.y + bounds.h, c);
            graphics.fill(bounds.x, bounds.y, bounds.x + 1, bounds.y + bounds.h, c);
            graphics.fill(bounds.x + bounds.w - 1, bounds.y, bounds.x + bounds.w, bounds.y + bounds.h, c);
        }

        // без фоновой подложки — только текст с тенью (и сердечки, если включён режим "сердечками")
        Gfx.pushScaled(graphics, x, y, s);
        int yy = 0;
        for (Row r : rows) {
            int xx = 0;
            for (Seg seg : r.segs()) {
                if (seg.isHearts()) {
                    xx += drawHeartsRow(graphics, xx, yy + (10 - HEART_H * HEART_PX) / 2, seg);
                } else {
                    graphics.text(tr, seg.text(), xx, yy, 0xFF000000 | seg.color(), true);
                    xx += tr.width(seg.text());
                }
            }
            yy += 10;
        }
        Gfx.pop(graphics);
    }

    // ------------------------------------------------------------------ построение строк

    private static List<Row> buildRows(Minecraft client, Content content) {
        FriendConfig cfg = FriendLocatorClient.config;
        long nowNanos = System.nanoTime();
        String myDim = client.level.dimension().identifier().toString();

        List<Row> rows = new ArrayList<>();
        rows.add(Row.of(Seg.text(content == Content.HP_ONLY ? "HP" : "Друзья", COLOR_HEADER)));

        List<String> friends = cfg.friends;
        if (friends.isEmpty()) {
            rows.add(Row.of(Seg.text("пусто — нажми K, введи код комнаты", COLOR_EMPTY)));
        }
        for (String name : friends) {
            FriendStates.FriendState st = FriendLocatorClient.states.get(name);
            int nameColor = FriendStates.colorFor(name);

            if (!PositionSync.isOnline(client, name)) {
                rows.add(Row.of(Seg.text(name + " — не в сети", COLOR_NAME_OFFLINE)));
                continue;
            }
            if (!st.hasData()) {
                rows.add(Row.of(Seg.text(name + " — ожидание данных", nameColor)));
                continue;
            }

            Vec3 p = st.getInterpolatedPos(nowNanos);

            // сегменты измерений (координаты) — каждый со своим цветом
            List<Seg> dimSegs = buildDimSegs(cfg, st.dim, p);

            // расстояние (пересчитанное в наше измерение, если возможно)
            String dist = "";
            Vec3 conv = DimUtil.convert(p, st.dim, myDim);
            if (conv != null) {
                dist = FriendMarkerRenderer.formatDistance(client.player.position().distanceTo(conv));
            }

            // сегмент(ы) HP — либо текст (числа/проценты), либо ряд пиксельных сердечек
            List<Seg> hpSegs = (content != Content.COORDS_ONLY && cfg.showHp)
                    ? buildHpSegs(cfg, st) : List.of();

            Seg nameSeg = Seg.text(name, nameColor);
            Seg distSeg = dist.isEmpty() ? null : Seg.text("  " + dist, COLOR_SEP);

            if (content == Content.HP_ONLY) {
                List<Seg> segs = new ArrayList<>();
                segs.add(nameSeg);
                if (!hpSegs.isEmpty()) {
                    segs.add(Seg.text("  ", COLOR_SEP));
                    segs.addAll(hpSegs);
                }
                rows.add(new Row(segs));
                continue;
            }

            if (FriendConfig.LAYOUT_VERTICAL.equals(cfg.layout)) {
                List<Seg> nameRow = new ArrayList<>();
                nameRow.add(nameSeg);
                if (distSeg != null) nameRow.add(distSeg);
                rows.add(new Row(nameRow));

                List<Row> coordRows = new ArrayList<>();
                for (Seg seg : dimSegs) coordRows.add(Row.of(seg));

                if (!hpSegs.isEmpty() && cfg.hpBeforeCoords) rows.add(new Row(hpSegs));
                rows.addAll(coordRows);
                if (!hpSegs.isEmpty() && !cfg.hpBeforeCoords) rows.add(new Row(hpSegs));
            } else {
                List<Seg> line = new ArrayList<>();
                line.add(nameSeg);
                line.add(Seg.text("  ", COLOR_SEP));

                List<Seg> block = new ArrayList<>();
                for (int i = 0; i < dimSegs.size(); i++) {
                    if (i > 0) block.add(Seg.text(" | ", COLOR_SEP));
                    block.add(dimSegs.get(i));
                }

                if (!hpSegs.isEmpty() && cfg.hpBeforeCoords) {
                    line.addAll(hpSegs);
                    if (!block.isEmpty()) line.add(Seg.text("   ", COLOR_SEP));
                    line.addAll(block);
                } else {
                    line.addAll(block);
                    if (!hpSegs.isEmpty()) {
                        if (!block.isEmpty()) line.add(Seg.text("   ", COLOR_SEP));
                        line.addAll(hpSegs);
                    }
                }
                if (distSeg != null) line.add(distSeg);
                rows.add(new Row(line));
            }
        }
        return rows;
    }

    /** Координаты друга (и, если включено, пересчитанные во второе измерение) — в порядке настройки. */
    private static List<Seg> buildDimSegs(FriendConfig cfg, String dim, Vec3 p) {
        Seg primary;
        Seg secondary = null;
        if (dim.equals(DimUtil.OVER)) {
            primary = Seg.text("Овер: " + fmt(p), COLOR_OVER);
            if (cfg.showSecondDim) {
                Vec3 conv = DimUtil.convert(p, DimUtil.OVER, DimUtil.NETHER);
                secondary = Seg.text("Незер: " + fmt(conv), COLOR_NETHER);
            }
        } else if (dim.equals(DimUtil.NETHER)) {
            primary = Seg.text("Незер: " + fmt(p), COLOR_NETHER);
            if (cfg.showSecondDim) {
                Vec3 conv = DimUtil.convert(p, DimUtil.NETHER, DimUtil.OVER);
                secondary = Seg.text("Овер: " + fmt(conv), COLOR_OVER);
            }
        } else {
            int color = dim.equals(DimUtil.END) ? COLOR_END : COLOR_UNKNOWN_DIM;
            primary = Seg.text(DimUtil.shortName(dim) + ": " + fmt(p), color);
        }

        List<Seg> segs = new ArrayList<>();
        segs.add(primary);
        if (secondary != null) segs.add(secondary);
        if (segs.size() == 2) {
            boolean firstIsNether = segs.get(0).color() == COLOR_NETHER;
            if (firstIsNether != cfg.netherBeforeOverworld) Collections.reverse(segs);
        }
        return segs;
    }

    /** Строит сегмент(ы) HP: пиксельные сердечки (как у игрока в HUD) для режима «сердечками», иначе — текст. */
    private static List<Seg> buildHpSegs(FriendConfig cfg, FriendStates.FriendState st) {
        if (st.hp < 0) {
            return List.of(Seg.text("HP: ?", COLOR_HP_UNKNOWN));
        }
        if (FriendConfig.HP_MODE_HEARTS.equals(cfg.hpMode)) {
            int containers = Math.max(1, (int) Math.ceil(st.maxHp / 2.0));
            int full = Math.max(0, (int) Math.floor(st.hp / 2.0));
            boolean half = (st.hp - full * 2f) >= 1f;
            full = Math.min(full, containers);
            int used = full + (half ? 1 : 0);
            int empty = Math.max(0, containers - used);
            return List.of(Seg.hearts(full, half ? 1 : 0, empty));
        }
        return List.of(Seg.text("HP: " + formatHpValue(cfg.hpMode, st.hp, st.maxHp), COLOR_HP));
    }

    private static String fmt(Vec3 v) {
        return String.format(Locale.US, "%d, %d, %d",
                (int) Math.floor(v.x), (int) Math.floor(v.y), (int) Math.floor(v.z));
    }

    private static String formatHpValue(String mode, float hp, float maxHp) {
        if (FriendConfig.HP_MODE_PERCENT.equals(mode)) {
            float base = maxHp > 0 ? maxHp : 20f;
            return Math.round(Math.max(0f, Math.min(100f, hp / base * 100f))) + "%";
        }
        return formatHpNumber(hp);
    }

    private static String formatHpNumber(float hp) {
        if (Math.abs(hp - Math.round(hp)) < 0.01f) return String.valueOf(Math.round(hp));
        return String.format(Locale.US, "%.1f", hp);
    }
}

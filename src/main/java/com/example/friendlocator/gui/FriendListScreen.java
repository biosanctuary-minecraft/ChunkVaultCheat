package com.example.friendlocator.gui;

import com.example.friendlocator.FriendLocatorClient;
import com.example.friendlocator.config.FriendConfig;
import com.example.friendlocator.net.Direct;
import com.example.friendlocator.net.PositionSync;
import com.example.friendlocator.net.Relay;
import com.example.friendlocator.render.FriendMarkerRenderer;
import com.example.friendlocator.sync.DimUtil;
import com.example.friendlocator.sync.FriendStates;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Locale;

/**
 * Меню MateSync в тёмном минималистичном стиле ChunkVault:
 * вкладки «Друзья», «Настройки» и «Прямое соединение», плавный скролл и кастомный скроллбар.
 */
public class FriendListScreen extends Screen {

    private static final int TAB_FRIENDS = 0;
    private static final int TAB_SETTINGS = 1;
    private static final int TAB_DIRECT = 2;
    private static final int TAB_COUNT = 3;

    private static final String[] TAB_LABELS = {
            "Друзья",
            "Настройки",
            "Прямое соединение"
    };

    private static final int[] TAB_ACCENTS = {
            0xFF3FB365, // изумрудный
            0xFF38D8FF, // голубой
            0xFFFFB830  // янтарный
    };

    private static final int PANEL_MAX_W = 460;
    private static final int ROW_H = 28;
    private static final int BADGE_W = 108;
    private static final int STEP_BTN_W = 18;
    private static final int SCROLLBAR_W = 8;

    private static final int FRIENDS_HEADER_H = 48;
    private static final int COPY_BTN_W = 76;
    private static final int DEL_BTN_W = 60;
    private static final int CONNECT_BTN_W = 94;
    private static final int PORT_BOX_W = 110;
    private static final int ADDR_BOX_W = 168;

    private static final int SETTINGS_ROWS = 11;
    private static final int DIRECT_ROWS = 4;
    private static final int DIRECT_DIAG_H = 92;

    private static final long STALE_MS = 20_000L;

    private static int lastTab = TAB_FRIENDS;

    private int activeTab = lastTab;

    // Текстовые поля (единственные ванильные виджеты)
    private EditBox roomBox;
    private String roomText;
    private EditBox portBox;
    private String portText;
    private EditBox addrBox;
    private String addrText;

    // Геометрия панели
    private int listX0, listX1;
    private int tabY0, tabY1;
    private int listY0, listY1;
    private int doneY0, doneY1;
    private int hudToggleX0, hudToggleX1;
    private int doneX0, doneX1;

    // Координаты кнопки «Подключиться» на вкладке «Друзья»
    private int connectX0, connectX1, connectY0, connectY1;

    // Скролл
    private int scroll;
    private boolean draggingScrollbar;
    private double scrollDragOffset;

    // Внутренний тост-уведомление
    private String toastText = "";
    private boolean toastError = false;
    private long toastUntilMs = 0L;

    public FriendListScreen() {
        super(Component.literal("MateSync"));
        FriendConfig cfg = FriendLocatorClient.config;
        this.roomText = cfg.roomCode == null ? "" : cfg.roomCode;
        this.portText = Integer.toString(cfg.directPort);
        this.addrText = cfg.directAddress == null ? "" : cfg.directAddress;
    }

    @Override
    protected void init() {
        super.init();
        int panelW = Math.min(PANEL_MAX_W, this.width - 32);
        listX0 = (this.width - panelW) / 2;
        listX1 = listX0 + panelW;
        tabY0 = 38;
        tabY1 = 58;
        listY0 = tabY1 + 2;
        listY1 = this.height - 44;

        doneY0 = this.height - 32;
        doneY1 = doneY0 + 22;
        int half = (panelW - 8) / 2;
        hudToggleX0 = listX0;
        hudToggleX1 = listX0 + half;
        doneX0 = hudToggleX1 + 8;
        doneX1 = listX1;

        clampScroll();

        // Поле кода комнаты (вкладка «Друзья»)
        roomBox = new EditBox(this.font, listX0 + 82, listY0 + 6, 160, 19, Component.literal("Код комнаты"));
        roomBox.setMaxLength(64);
        roomBox.setValue(roomText == null ? "" : roomText);
        roomBox.setHint(Component.literal("от 8 символов..."));
        roomBox.setResponder(s -> roomText = s);
        addRenderableWidget(roomBox);

        // Поле порта (вкладка «Прямое соединение»)
        portBox = new EditBox(this.font, listX1 - 6 - PORT_BOX_W, listY0 + ROW_H + 4, PORT_BOX_W, 19,
                Component.literal("Порт"));
        portBox.setMaxLength(5);
        portBox.setValue(portText == null ? "7777" : portText);
        portBox.setHint(Component.literal("7777"));
        portBox.setResponder(s -> portText = s);
        addRenderableWidget(portBox);

        // Поле адреса хоста (вкладка «Прямое соединение»)
        addrBox = new EditBox(this.font, listX1 - 6 - ADDR_BOX_W, listY0 + 2 * ROW_H + 4, ADDR_BOX_W, 19,
                Component.literal("IP:порт"));
        addrBox.setMaxLength(100);
        addrBox.setValue(addrText == null ? "" : addrText);
        addrBox.setHint(Component.literal("1.2.3.4:7777"));
        addrBox.setResponder(s -> addrText = s);
        addRenderableWidget(addrBox);

        syncEditBoxes();
    }

    // ------------------------------------------------------------------ скролл и вкладки

    private int scrollAreaY0() {
        return activeTab == TAB_FRIENDS ? listY0 + FRIENDS_HEADER_H : listY0;
    }

    private int totalContentHeight() {
        return switch (activeTab) {
            case TAB_FRIENDS -> FriendLocatorClient.config.friends.size() * ROW_H;
            case TAB_SETTINGS -> SETTINGS_ROWS * ROW_H;
            case TAB_DIRECT -> DIRECT_ROWS * ROW_H + 8 + DIRECT_DIAG_H + 6;
            default -> 0;
        };
    }

    private int maxScroll() {
        int viewH = Math.max(1, listY1 - scrollAreaY0());
        return Math.max(0, totalContentHeight() - viewH);
    }

    private void clampScroll() {
        scroll = Math.max(0, Math.min(maxScroll(), scroll));
    }

    private int thumbHeight() {
        int trackH = Math.max(1, listY1 - scrollAreaY0());
        int totalH = Math.max(1, totalContentHeight());
        return Math.max(22, (int) ((long) trackH * trackH / totalH));
    }

    private int thumbY() {
        int y0 = scrollAreaY0();
        int maxS = maxScroll();
        if (maxS <= 0) return y0;
        int trackH = listY1 - y0;
        int thumbH = thumbHeight();
        return y0 + (int) ((long) (trackH - thumbH) * scroll / maxS);
    }

    private void setScrollFromThumbY(double targetThumbY) {
        int maxS = maxScroll();
        if (maxS <= 0) {
            scroll = 0;
            return;
        }
        int y0 = scrollAreaY0();
        int travel = Math.max(1, (listY1 - y0) - thumbHeight());
        double ratio = (targetThumbY - y0) / travel;
        scroll = (int) Math.round(Math.max(0.0, Math.min(1.0, ratio)) * maxS);
        clampScroll();
        syncEditBoxes();
    }

    private void selectTab(int tab) {
        if (tab == activeTab || tab < 0 || tab >= TAB_COUNT) return;
        activeTab = tab;
        lastTab = tab;
        scroll = 0;
        draggingScrollbar = false;
        if (roomBox != null) roomBox.setFocused(false);
        if (portBox != null) portBox.setFocused(false);
        if (addrBox != null) addrBox.setFocused(false);
        this.setFocused(null);
        syncEditBoxes();
    }

    /** Синхронизирует координаты, видимость, active и фокус всех EditBox при скролле или смене вкладки. */
    private void syncEditBoxes() {
        int maxS = maxScroll();
        int contentRight = maxS > 0 ? listX1 - SCROLLBAR_W - 2 : listX1;

        if (roomBox != null) {
            boolean vis = activeTab == TAB_FRIENDS;
            if (vis) {
                int labelW = this.font.width("Код комнаты:");
                int bx0 = listX0 + 10 + labelW + 6;
                connectX1 = listX1 - 8;
                connectX0 = connectX1 - CONNECT_BTN_W;
                connectY0 = listY0 + 6;
                connectY1 = connectY0 + 19;
                int bw = Math.max(60, connectX0 - 6 - bx0);
                roomBox.setX(bx0);
                roomBox.setY(connectY0);
                roomBox.setWidth(bw);
            } else if (roomBox.isFocused()) {
                roomBox.setFocused(false);
                if (this.getFocused() == roomBox) this.setFocused(null);
            }
            roomBox.setVisible(vis);
            roomBox.active = vis;
        }

        if (portBox != null) {
            boolean vis = false;
            if (activeTab == TAB_DIRECT) {
                int py = listY0 + 1 * ROW_H - scroll + 4;
                vis = py >= listY0 && py + 19 <= listY1;
                portBox.setX(contentRight - 6 - PORT_BOX_W);
                portBox.setY(py);
                portBox.setWidth(PORT_BOX_W);
            }
            if (!vis && portBox.isFocused()) {
                portBox.setFocused(false);
                if (this.getFocused() == portBox) this.setFocused(null);
            }
            portBox.setVisible(vis);
            portBox.active = vis;
        }

        if (addrBox != null) {
            boolean vis = false;
            if (activeTab == TAB_DIRECT) {
                int ay = listY0 + 2 * ROW_H - scroll + 4;
                vis = ay >= listY0 && ay + 19 <= listY1;
                addrBox.setX(contentRight - 6 - ADDR_BOX_W);
                addrBox.setY(ay);
                addrBox.setWidth(ADDR_BOX_W);
            }
            if (!vis && addrBox.isFocused()) {
                addrBox.setFocused(false);
                if (this.getFocused() == addrBox) this.setFocused(null);
            }
            addrBox.setVisible(vis);
            addrBox.active = vis;
        }
    }

    private void showToast(String msg, boolean error) {
        this.toastText = msg;
        this.toastError = error;
        this.toastUntilMs = System.currentTimeMillis() + 3500L;
    }

    // ------------------------------------------------------------------ действия

    private void connect() {
        String code = roomBox != null ? roomBox.getValue().trim() : (roomText == null ? "" : roomText.trim());
        roomText = code;
        if (!code.isEmpty() && code.length() < 8) {
            showToast("Код слишком короткий: минимум 8 символов.", true);
            return;
        }
        FriendLocatorClient.config.roomCode = code;
        FriendLocatorClient.config.save();
        Relay.restart();
        showToast(code.isEmpty() ? "Отключено от комнаты." : "Подключение к комнате...", false);
    }

    private void copyCoords(String name) {
        FriendStates.FriendState st = FriendLocatorClient.states.get(name);
        if (!st.hasData()) {
            showToast("Пока нет координат " + name + ".", true);
            return;
        }
        Vec3 p = st.getLatestPos();
        String text = (int) Math.floor(p.x) + " " + (int) Math.floor(p.y) + " " + (int) Math.floor(p.z);
        this.minecraft.keyboardHandler.setClipboard(text);
        showToast("Скопировано: " + text + " (" + DimUtil.shortName(st.dim) + ")", false);
    }

    private void applyDirect() {
        FriendConfig cfg = FriendLocatorClient.config;
        String rawPort = portBox != null ? portBox.getValue().trim() : (portText == null ? "" : portText.trim());
        int port;
        try {
            port = Integer.parseInt(rawPort);
        } catch (NumberFormatException e) {
            showToast("Порт должен быть числом от 1 до 65535.", true);
            return;
        }
        if (port < 1 || port > 65535) {
            showToast("Порт должен быть числом от 1 до 65535.", true);
            return;
        }
        String addr = addrBox != null ? addrBox.getValue().trim() : (addrText == null ? "" : addrText.trim());
        if (!addr.isEmpty() && Direct.parseAddress(addr) == null) {
            showToast("Неверный адрес. Формат: IP:порт (например 1.2.3.4:7777).", true);
            return;
        }
        cfg.directPort = port;
        cfg.directAddress = addr;
        cfg.save();
        portText = Integer.toString(port);
        addrText = addr;
        if (cfg.roomCode == null || cfg.roomCode.trim().isEmpty()) {
            showToast("Сохранено. Введите код комнаты во вкладке «Друзья».", true);
            return;
        }
        Relay.restart();
        showToast("Настройки прямого соединения применены.", false);
    }

    private static float snapScale(float v) {
        return Math.max(0.5f, Math.min(3.0f, Math.round(v * 4.0f) / 4.0f));
    }

    private static String layoutLabel(String layout) {
        return switch (layout) {
            case FriendConfig.LAYOUT_VERTICAL -> "Вертикально";
            case FriendConfig.LAYOUT_SEPARATE -> "Отдельно";
            default -> "Горизонтально";
        };
    }

    private static String cycleLayout(String layout, int dir) {
        String[] all = { FriendConfig.LAYOUT_HORIZONTAL, FriendConfig.LAYOUT_VERTICAL, FriendConfig.LAYOUT_SEPARATE };
        int idx = 0;
        for (int i = 0; i < all.length; i++) {
            if (all[i].equals(layout)) { idx = i; break; }
        }
        return all[Math.floorMod(idx + dir, all.length)];
    }

    private static String hpModeLabel(String mode) {
        return switch (mode) {
            case FriendConfig.HP_MODE_HEARTS -> "Сердечками";
            case FriendConfig.HP_MODE_PERCENT -> "Процентами";
            default -> "Числом";
        };
    }

    private static String cycleHpMode(String mode, int dir) {
        String[] all = { FriendConfig.HP_MODE_NUMBER, FriendConfig.HP_MODE_HEARTS, FriendConfig.HP_MODE_PERCENT };
        int idx = 0;
        for (int i = 0; i < all.length; i++) {
            if (all[i].equals(mode)) { idx = i; break; }
        }
        return all[Math.floorMod(idx + dir, all.length)];
    }

    // ------------------------------------------------------------------ отрисовка

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        clampScroll();
        syncEditBoxes();

        // Тёмная полупрозрачная подложка
        g.fill(0, 0, this.width, this.height, 0xF0101018);

        // Заголовок и подзаголовок
        g.centeredText(this.font, "MateSync", this.width / 2, 10, 0xFFFFFFFF);
        String subtitle = switch (activeTab) {
            case TAB_SETTINGS -> "Настройки HUD и меток • ПКМ по строке уменьшает масштаб";
            case TAB_DIRECT -> "Прямое TCP-соединение без задержек и лимитов ntfy.sh";
            default -> "Комната и список друзей • Клик по другу копирует координаты";
        };
        g.centeredText(this.font, subtitle, this.width / 2, 23, 0xFF9AA0B0);

        drawTabs(g, mouseX, mouseY);

        // Основная панель
        g.fill(listX0 - 1, listY0 - 1, listX1 + 1, listY1 + 1, 0xFF3A3A48);
        g.fill(listX0, listY0, listX1, listY1, 0xFF14161C);

        int maxS = maxScroll();
        int contentRight = maxS > 0 ? listX1 - SCROLLBAR_W - 2 : listX1;

        if (activeTab == TAB_FRIENDS) {
            drawFriendsHeader(g, mouseX, mouseY);
        }

        int clipY0 = scrollAreaY0();
        g.enableScissor(listX0, clipY0, listX1, listY1);
        switch (activeTab) {
            case TAB_FRIENDS -> drawFriendsList(g, clipY0, contentRight, mouseX, mouseY);
            case TAB_SETTINGS -> drawSettingsTab(g, contentRight, mouseX, mouseY);
            case TAB_DIRECT -> drawDirectTab(g, contentRight, mouseX, mouseY);
            default -> {}
        }
        g.disableScissor();

        // Скроллбар
        if (maxS > 0) {
            int trackX0 = listX1 - SCROLLBAR_W;
            g.fill(trackX0, clipY0, listX1, listY1, 0xFF0E1015);
            int thumbH = thumbHeight();
            int thumbTop = thumbY();
            boolean overThumb = mouseX >= trackX0 && mouseX < listX1
                    && mouseY >= thumbTop && mouseY < thumbTop + thumbH;
            int thumbCol = draggingScrollbar ? 0xFFB0BCD4 : (overThumb ? 0xFF8A96B0 : 0xFF5A6074);
            g.fill(trackX0 + 1, thumbTop, listX1 - 1, thumbTop + thumbH, thumbCol);
        }

        drawFooter(g, mouseX, mouseY);

        // Рисуем видимые EditBox поверх панели
        super.extractRenderState(g, mouseX, mouseY, partialTick);

        // Тост поверх всего
        drawToast(g);
    }

    private void drawTabs(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        int panelW = listX1 - listX0;
        int gap = 3;
        int tabW = (panelW - gap * (TAB_COUNT - 1)) / TAB_COUNT;
        for (int i = 0; i < TAB_COUNT; i++) {
            int tx0 = listX0 + i * (tabW + gap);
            int tx1 = (i == TAB_COUNT - 1) ? listX1 : tx0 + tabW;
            boolean active = i == activeTab;
            boolean hover = mouseX >= tx0 && mouseX < tx1 && mouseY >= tabY0 && mouseY < tabY1;
            int border = active ? TAB_ACCENTS[i] : (hover ? 0xFF7A8298 : 0xFF2E3240);
            int bg = active ? 0xFF1E232E : (hover ? 0xFF1B1F2A : 0xFF12141B);
            g.fill(tx0, tabY0, tx1, tabY1, border);
            g.fill(tx0 + 1, tabY0 + (active ? 2 : 1), tx1 - 1, tabY1 - 1, bg);
            int textCol = active ? 0xFFFFFFFF : (hover ? 0xFFD8DEE9 : 0xFF8C94A6);
            g.centeredText(this.font, TAB_LABELS[i], (tx0 + tx1) / 2, tabY0 + 6, textCol);
        }
    }

    private void drawFriendsHeader(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        int hy1 = listY0 + FRIENDS_HEADER_H;
        g.fill(listX0, listY0, listX1, hy1 - 1, 0xFF171A22);
        g.fill(listX0, hy1 - 1, listX1, hy1, 0xFF2A2E3A);

        g.text(this.font, "Код комнаты:", listX0 + 10, listY0 + 11, 0xFFD0D6E4, true);

        boolean cHover = mouseX >= connectX0 && mouseX < connectX1
                && mouseY >= connectY0 && mouseY < connectY1;
        g.fill(connectX0, connectY0, connectX1, connectY1, cHover ? 0xFFFFFFFF : 0xFF4A6FA5);
        g.fill(connectX0 + 1, connectY0 + 1, connectX1 - 1, connectY1 - 1, cHover ? 0xFF365585 : 0xFF243858);
        g.centeredText(this.font, "Подключиться", (connectX0 + connectX1) / 2, connectY0 + 5, 0xFFFFFFFF);

        String st = Relay.status();
        int dotColor = statusColor(st);
        g.text(this.font, "●", listX0 + 10, listY0 + 32, dotColor, false);
        String line = "Связь: " + st;
        int maxW = (listX1 - 10) - (listX0 + 21);
        line = truncate(line, maxW);
        g.text(this.font, line, listX0 + 21, listY0 + 32, 0xFFB8C0D0, false);
    }

    private void drawFriendsList(GuiGraphicsExtractor g, int clipY0, int contentRight, int mouseX, int mouseY) {
        FriendConfig cfg = FriendLocatorClient.config;
        List<String> friends = cfg.friends;

        if (friends.isEmpty()) {
            int cy = clipY0 + (listY1 - clipY0) / 2;
            g.centeredText(this.font, "Список друзей пуст", (listX0 + contentRight) / 2, cy - 10, 0xFF9AA0B0);
            g.centeredText(this.font, "Введите общий код комнаты выше (минимум 8 символов)",
                    (listX0 + contentRight) / 2, cy + 4, 0xFF6B7280);
            return;
        }

        long nowMs = System.currentTimeMillis();
        long nowNanos = System.nanoTime();
        String myDim = this.minecraft != null && this.minecraft.level != null
                ? this.minecraft.level.dimension().identifier().toString() : "";

        for (int i = 0; i < friends.size(); i++) {
            int ry0 = clipY0 + i * ROW_H - scroll;
            int ry1 = ry0 + ROW_H;
            if (ry1 <= clipY0 || ry0 >= listY1) continue;

            String name = friends.get(i);
            boolean online = PositionSync.isOnline(this.minecraft, name);
            FriendStates.FriendState st = FriendLocatorClient.states.get(name);
            boolean hasData = st.hasData();
            boolean stale = hasData && st.ageMs(nowMs) > STALE_MS;

            boolean rowHover = mouseX >= listX0 && mouseX < contentRight
                    && mouseY >= Math.max(clipY0, ry0) && mouseY < Math.min(listY1, ry1);
            int rowBg = rowHover ? 0xFF262A34 : ((i & 1) == 0 ? 0xFF1C1F27 : 0xFF181B22);
            int accent = online ? (0xFF000000 | FriendStates.colorFor(name)) : 0xFF555B6A;

            g.fill(listX0, ry0, contentRight, ry1 - 1, rowBg);
            g.fill(listX0, ry0, listX0 + 3, ry1 - 1, accent);

            int delX1 = contentRight - 6;
            int delX0 = delX1 - DEL_BTN_W;
            int copyX1 = delX0 - 4;
            int copyX0 = copyX1 - COPY_BTN_W;
            int by0 = ry0 + 4;
            int by1 = ry1 - 5;

            // Первая строка: точка статуса + ник
            String dot = online ? "● " : "○ ";
            int dotCol = !online ? 0xFF6B7280 : (hasData && !stale ? 0xFF50C878 : 0xFFFFB830);
            g.text(this.font, dot, listX0 + 11, ry0 + 5, dotCol, false);
            int dotW = this.font.width(dot);
            g.text(this.font, name, listX0 + 11 + dotW, ry0 + 5, online ? 0xFFFFFFFF : 0xFF8890A2, true);

            // Вторая строка: измерение, координаты и дистанция
            String desc;
            if (!online) {
                desc = "не в сети";
            } else if (!hasData) {
                desc = "ожидание данных...";
            } else {
                Vec3 p = st.getInterpolatedPos(nowNanos);
                StringBuilder sb = new StringBuilder();
                sb.append(DimUtil.shortName(st.dim)).append(": ")
                        .append((int) Math.floor(p.x)).append(", ")
                        .append((int) Math.floor(p.y)).append(", ")
                        .append((int) Math.floor(p.z));
                if (this.minecraft != null && this.minecraft.player != null && !myDim.isEmpty()) {
                    Vec3 conv = DimUtil.convert(p, st.dim, myDim);
                    if (conv != null) {
                        sb.append(" • ").append(FriendMarkerRenderer.formatDistance(
                                this.minecraft.player.position().distanceTo(conv)));
                    }
                }
                desc = sb.toString();
            }
            int maxDescW = copyX0 - (listX0 + 16);
            if (maxDescW > 20) {
                g.text(this.font, truncate(desc, maxDescW), listX0 + 11, ry0 + 16,
                        online ? 0xFF8890A2 : 0xFF555B6A, false);
            }

            // Кнопка «Копировать»
            boolean inBtnY = mouseY >= Math.max(clipY0, by0) && mouseY < Math.min(listY1, by1);
            boolean copyHover = hasData && inBtnY && mouseX >= copyX0 && mouseX < copyX1;
            g.fill(copyX0, by0, copyX1, by1, !hasData ? 0xFF282C36 : (copyHover ? 0xFFFFFFFF : 0xFF4A6FA5));
            g.fill(copyX0 + 1, by0 + 1, copyX1 - 1, by1 - 1,
                    !hasData ? 0xFF181A22 : (copyHover ? 0xFF365585 : 0xFF243858));
            g.centeredText(this.font, "Копировать", (copyX0 + copyX1) / 2, by0 + 5,
                    hasData ? 0xFFFFFFFF : 0xFF555B6A);

            // Красная кнопка «Удалить»
            boolean delHover = inBtnY && mouseX >= delX0 && mouseX < delX1;
            g.fill(delX0, by0, delX1, by1, delHover ? 0xFFFFFFFF : 0xFF9A3838);
            g.fill(delX0 + 1, by0 + 1, delX1 - 1, by1 - 1, delHover ? 0xFF6B2C2C : 0xFF4A2020);
            g.centeredText(this.font, "Удалить", (delX0 + delX1) / 2, by0 + 5, 0xFFFFB0B0);
        }
    }

    private void drawSettingsTab(GuiGraphicsExtractor g, int contentRight, int mouseX, int mouseY) {
        FriendConfig cfg = FriendLocatorClient.config;
        boolean hpOrderEnabled = cfg.showHp && !FriendConfig.LAYOUT_SEPARATE.equals(cfg.layout);

        drawToggleRow(g, 0, contentRight, mouseX, mouseY, 0xFF3FB365,
                "Показывать панель HUD", "Список друзей с координатами и расстоянием на экране",
                cfg.showHud ? "ВКЛ" : "ВЫКЛ", cfg.showHud, true);

        drawToggleRow(g, 1, contentRight, mouseX, mouseY, 0xFF38D8FF,
                "Метки над друзьями в мире", "Маркеры с ником и дистанцией, прилипают к краям экрана",
                cfg.showWorldMarkers ? "ВКЛ" : "ВЫКЛ", cfg.showWorldMarkers, true);

        drawToggleRow(g, 2, contentRight, mouseX, mouseY, 0xFFFF9040,
                "Показывать второе измерение", "Автопересчёт координат между Овером и Незером (×8 / ÷8)",
                cfg.showSecondDim ? "ВКЛ" : "ВЫКЛ", cfg.showSecondDim, true);

        drawToggleRow(g, 3, contentRight, mouseX, mouseY, cfg.showSecondDim ? 0xFFFFB830 : 0xFF3E4454,
                "Порядок измерений", "Какое измерение выводить первым в строке координат",
                cfg.netherBeforeOverworld ? "Незер → Овер" : "Овер → Незер",
                cfg.netherBeforeOverworld, cfg.showSecondDim);

        drawToggleRow(g, 4, contentRight, mouseX, mouseY, 0xFFA870FF,
                "Раскладка панели", "Горизонтально, вертикально или отдельный блок HP (ЛКМ/ПКМ)",
                layoutLabel(cfg.layout), true, true);

        drawToggleRow(g, 5, contentRight, mouseX, mouseY, 0xFFFF6060,
                "Показывать HP", "Отображать здоровье друзей на панели HUD",
                cfg.showHp ? "ВКЛ" : "ВЫКЛ", cfg.showHp, true);

        drawToggleRow(g, 6, contentRight, mouseX, mouseY, cfg.showHp ? 0xFFFF6060 : 0xFF3E4454,
                "Формат HP", "Числом, пиксельными сердечками или в процентах (ЛКМ/ПКМ)",
                hpModeLabel(cfg.hpMode), true, cfg.showHp);

        drawToggleRow(g, 7, contentRight, mouseX, mouseY, hpOrderEnabled ? 0xFFFF6060 : 0xFF3E4454,
                "Порядок HP и координат", "Что выводить раньше в общей панели HUD",
                cfg.hpBeforeCoords ? "HP → Коорд." : "Коорд. → HP",
                cfg.hpBeforeCoords, hpOrderEnabled);

        drawStepperRow(g, 8, contentRight, mouseX, mouseY, 0xFF38D8FF,
                "Масштаб текста панели", "Размер шрифта HUD (клик по центру — сброс к 1.00x)",
                String.format(Locale.US, "%.2fx", cfg.hudScale),
                true, cfg.hudScale > 0.501f, cfg.hudScale < 2.999f);

        drawStepperRow(g, 9, contentRight, mouseX, mouseY, 0xFF38D8FF,
                "Масштаб меток в мире", "Размер маркеров друзей (клик по центру — сброс к 1.00x)",
                String.format(Locale.US, "%.2fx", cfg.markerScale),
                true, cfg.markerScale > 0.501f, cfg.markerScale < 2.999f);

        drawActionRow(g, 10, contentRight, mouseX, mouseY, 0xFF50C878,
                "Позиция панелей HUD", "Перетаскивание главной панели и блока HP поверх игры",
                "Настроить…", true, false);
    }

    private void drawDirectTab(GuiGraphicsExtractor g, int contentRight, int mouseX, int mouseY) {
        FriendConfig cfg = FriendLocatorClient.config;

        drawToggleRow(g, 0, contentRight, mouseX, mouseY, 0xFFFFB830,
                "Я хост", "Слушать входящие TCP-подключения на указанном порту",
                cfg.directHostMode ? "ВКЛ" : "ВЫКЛ", cfg.directHostMode, true);

        drawInputRow(g, 1, contentRight, mouseX, mouseY, 0xFF38D8FF,
                "Порт для приёма", "TCP-порт хоста (1–65535, по умолчанию 7777)", PORT_BOX_W);

        drawInputRow(g, 2, contentRight, mouseX, mouseY, 0xFF38D8FF,
                "Адрес друга-хоста", "Формат IP:порт, если хост — друг (например 1.2.3.4:7777)", ADDR_BOX_W);

        drawActionRow(g, 3, contentRight, mouseX, mouseY, 0xFF50C878,
                "Применить настройки", "Сохранить порт/адрес и перезапустить соединение",
                "Применить", true, true);

        // Блок диагностики
        int diagX0 = listX0 + 8;
        int diagX1 = contentRight - 8;
        int diagY0 = listY0 + DIRECT_ROWS * ROW_H + 8 - scroll;
        int diagY1 = diagY0 + DIRECT_DIAG_H;
        if (diagY1 > listY0 && diagY0 < listY1) {
            g.fill(diagX0, diagY0, diagX1, diagY1, 0xFF2E3240);
            g.fill(diagX0 + 1, diagY0 + 1, diagX1 - 1, diagY1 - 1, 0xFF101218);
            g.fill(diagX0 + 1, diagY0 + 1, diagX0 + 4, diagY1 - 1, 0xFFFFB830);

            int tx = diagX0 + 11;
            int maxW = diagX1 - 8 - tx;
            g.text(this.font, "Диагностика соединения", tx, diagY0 + 7, 0xFFFFFFFF, true);

            String directSt = Direct.status();
            drawDiagLine(g, tx, diagY0 + 22, "Прямой канал: ", directSt, statusColor(directSt), maxW);

            String relaySt = Relay.relayStatus();
            drawDiagLine(g, tx, diagY0 + 36, "Relay (ntfy): ", relaySt, statusColor(relaySt), maxW);

            String rx = truncate("Последний пакет: " + Relay.rxNote(), maxW);
            g.text(this.font, rx, tx, diagY0 + 50, 0xFF9AA0B0, false);

            String note1 = truncate("Код комнаты должен совпадать у всех участников.", maxW);
            String note2 = truncate("Все пакеты шифруются ключом комнаты (AES-GCM).", maxW);
            g.text(this.font, note1, tx, diagY0 + 66, 0xFF6E768A, false);
            g.text(this.font, note2, tx, diagY0 + 77, 0xFF6E768A, false);
        }
    }

    private void drawDiagLine(GuiGraphicsExtractor g, int x, int y, String label, String value, int valueColor, int maxW) {
        g.text(this.font, label, x, y, 0xFF8890A2, false);
        int lw = this.font.width(label);
        String v = truncate(value, Math.max(20, maxW - lw));
        g.text(this.font, v, x + lw, y, valueColor, false);
    }

    private void drawFooter(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        FriendConfig cfg = FriendLocatorClient.config;

        boolean hHover = mouseX >= hudToggleX0 && mouseX < hudToggleX1 && mouseY >= doneY0 && mouseY < doneY1;
        boolean hudOn = cfg.showHud;
        int hBorder = hHover ? 0xFFFFFFFF : (hudOn ? 0xFF50C878 : 0xFF4A5064);
        int hBg = hudOn ? (hHover ? 0xFF2D6B48 : 0xFF1F5236) : (hHover ? 0xFF343A4A : 0xFF1E222C);
        int hCol = hudOn ? 0xFF90FFB0 : 0xFFCCCCCC;
        g.fill(hudToggleX0, doneY0, hudToggleX1, doneY1, hBorder);
        g.fill(hudToggleX0 + 1, doneY0 + 1, hudToggleX1 - 1, doneY1 - 1, hBg);
        g.centeredText(this.font, hudOn ? "HUD: ВКЛ" : "HUD: ВЫКЛ",
                (hudToggleX0 + hudToggleX1) / 2, doneY0 + 7, hCol);

        boolean dHover = mouseX >= doneX0 && mouseX < doneX1 && mouseY >= doneY0 && mouseY < doneY1;
        g.fill(doneX0, doneY0, doneX1, doneY1, dHover ? 0xFFFFFFFF : 0xFF50C878);
        g.fill(doneX0 + 1, doneY0 + 1, doneX1 - 1, doneY1 - 1, dHover ? 0xFF2D6B48 : 0xFF1F5236);
        g.centeredText(this.font, "Готово", (doneX0 + doneX1) / 2, doneY0 + 7, 0xFF90FFB0);
    }

    private void drawToast(GuiGraphicsExtractor g) {
        if (toastText.isEmpty() || System.currentTimeMillis() > toastUntilMs) return;
        int padX = 12;
        int maxW = Math.max(80, (listX1 - listX0) - 24);
        String txt = truncate(toastText, maxW - padX * 2);
        int tw = this.font.width(txt) + padX * 2;
        int tx0 = (this.width - tw) / 2;
        int tx1 = tx0 + tw;
        int ty1 = listY1 - 6;
        int ty0 = ty1 - 20;
        g.fill(tx0 - 1, ty0 - 1, tx1 + 1, ty1 + 1, toastError ? 0xFF9A3838 : 0xFF3A6A4C);
        g.fill(tx0, ty0, tx1, ty1, 0xE0101015);
        g.centeredText(this.font, txt, (tx0 + tx1) / 2, ty0 + 6, toastError ? 0xFFFF7070 : 0xFF70FF90);
    }

    // ------------------------------------------------------------------ хелперы строк и контролов

    private void drawRowBase(GuiGraphicsExtractor g, int idx, int contentRight, int mouseX, int mouseY,
                             int accent, String title, String desc, int textLimitX, boolean enabled) {
        int ry0 = listY0 + idx * ROW_H - scroll;
        int ry1 = ry0 + ROW_H;
        boolean hover = enabled && mouseX >= listX0 && mouseX < contentRight
                && mouseY >= Math.max(listY0, ry0) && mouseY < Math.min(listY1, ry1);
        int bg = hover ? 0xFF262A34 : ((idx & 1) == 0 ? 0xFF1C1F27 : 0xFF181B22);
        g.fill(listX0, ry0, contentRight, ry1 - 1, bg);
        g.fill(listX0, ry0, listX0 + 3, ry1 - 1, accent);

        g.text(this.font, title, listX0 + 11, ry0 + 5, enabled ? 0xFFFFFFFF : 0xFF6B7280, true);
        int maxDescW = textLimitX - (listX0 + 16);
        if (maxDescW > 20) {
            g.text(this.font, truncate(desc, maxDescW), listX0 + 11, ry0 + 16,
                    enabled ? 0xFF8890A2 : 0xFF555B6A, false);
        }
    }

    private void drawPill(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1,
                          String text, boolean activeState, boolean enabled, boolean hover) {
        int border = !enabled ? 0xFF282C36 : (hover ? 0xFFFFFFFF : (activeState ? 0xFF50C878 : 0xFF4A5064));
        int bg = !enabled ? 0xFF181A22 : (activeState
                ? (hover ? 0xFF2D6B48 : 0xFF1F5236)
                : (hover ? 0xFF343A4A : 0xFF1E222C));
        int col = !enabled ? 0xFF555B6A : (activeState ? 0xFF90FFB0 : 0xFFCCCCCC);
        g.fill(x0, y0, x1, y1, border);
        g.fill(x0 + 1, y0 + 1, x1 - 1, y1 - 1, bg);
        g.centeredText(this.font, text, (x0 + x1) / 2, y0 + 5, col);
    }

    private void drawToggleRow(GuiGraphicsExtractor g, int idx, int contentRight, int mouseX, int mouseY,
                               int accent, String title, String desc, String value, boolean on, boolean enabled) {
        int ry0 = listY0 + idx * ROW_H - scroll;
        int ry1 = ry0 + ROW_H;
        if (ry1 <= listY0 || ry0 >= listY1) return;
        int bx1 = contentRight - 6;
        int bx0 = bx1 - BADGE_W;
        drawRowBase(g, idx, contentRight, mouseX, mouseY, accent, title, desc, bx0, enabled);
        int by0 = ry0 + 4;
        int by1 = ry1 - 5;
        boolean hover = enabled && mouseX >= bx0 && mouseX < bx1
                && mouseY >= Math.max(listY0, by0) && mouseY < Math.min(listY1, by1);
        drawPill(g, bx0, by0, bx1, by1, value, on, enabled, hover);
    }

    private void drawStepperRow(GuiGraphicsExtractor g, int idx, int contentRight, int mouseX, int mouseY,
                                int accent, String title, String desc, String value,
                                boolean enabled, boolean canMinus, boolean canPlus) {
        int ry0 = listY0 + idx * ROW_H - scroll;
        int ry1 = ry0 + ROW_H;
        if (ry1 <= listY0 || ry0 >= listY1) return;
        int bx1 = contentRight - 6;
        int bx0 = bx1 - BADGE_W;
        drawRowBase(g, idx, contentRight, mouseX, mouseY, enabled ? accent : 0xFF3E4454, title, desc, bx0, enabled);
        int by0 = ry0 + 4;
        int by1 = ry1 - 5;
        boolean inY = mouseY >= Math.max(listY0, by0) && mouseY < Math.min(listY1, by1);

        int mX0 = bx0;
        int mX1 = bx0 + STEP_BTN_W;
        int pX1 = bx1;
        int pX0 = bx1 - STEP_BTN_W;
        int vX0 = mX1 + 2;
        int vX1 = pX0 - 2;

        boolean mEnabled = enabled && canMinus;
        boolean pEnabled = enabled && canPlus;
        boolean mHover = mEnabled && inY && mouseX >= mX0 && mouseX < mX1;
        boolean vHover = enabled && inY && mouseX >= vX0 && mouseX < vX1;
        boolean pHover = pEnabled && inY && mouseX >= pX0 && mouseX < pX1;

        g.fill(mX0, by0, mX1, by1, !mEnabled ? 0xFF282C36 : (mHover ? 0xFFFFFFFF : 0xFF3B6E80));
        g.fill(mX0 + 1, by0 + 1, mX1 - 1, by1 - 1, !mEnabled ? 0xFF181A22 : (mHover ? 0xFF284858 : 0xFF1A2E3A));
        g.centeredText(this.font, "-", (mX0 + mX1) / 2, by0 + 5, mEnabled ? 0xFFFFFFFF : 0xFF555B6A);

        g.fill(vX0, by0, vX1, by1, !enabled ? 0xFF282C36 : (vHover ? 0xFFFFFFFF : 0xFF3A3E4C));
        g.fill(vX0 + 1, by0 + 1, vX1 - 1, by1 - 1, 0xFF141720);
        g.centeredText(this.font, value, (vX0 + vX1) / 2, by0 + 5, enabled ? 0xFFE0F4FF : 0xFF555B6A);

        g.fill(pX0, by0, pX1, by1, !pEnabled ? 0xFF282C36 : (pHover ? 0xFFFFFFFF : 0xFF3B6E80));
        g.fill(pX0 + 1, by0 + 1, pX1 - 1, by1 - 1, !pEnabled ? 0xFF181A22 : (pHover ? 0xFF284858 : 0xFF1A2E3A));
        g.centeredText(this.font, "+", (pX0 + pX1) / 2, by0 + 5, pEnabled ? 0xFFFFFFFF : 0xFF555B6A);
    }

    private void drawActionRow(GuiGraphicsExtractor g, int idx, int contentRight, int mouseX, int mouseY,
                               int accent, String title, String desc, String btnText,
                               boolean enabled, boolean green) {
        int ry0 = listY0 + idx * ROW_H - scroll;
        int ry1 = ry0 + ROW_H;
        if (ry1 <= listY0 || ry0 >= listY1) return;
        int bx1 = contentRight - 6;
        int bx0 = bx1 - BADGE_W;
        drawRowBase(g, idx, contentRight, mouseX, mouseY, accent, title, desc, bx0, enabled);
        int by0 = ry0 + 4;
        int by1 = ry1 - 5;
        boolean hover = enabled && mouseX >= bx0 && mouseX < bx1
                && mouseY >= Math.max(listY0, by0) && mouseY < Math.min(listY1, by1);
        int border = !enabled ? 0xFF282C36 : (hover ? 0xFFFFFFFF : (green ? 0xFF50C878 : 0xFF4A6FA5));
        int bg = !enabled ? 0xFF181A22 : (green
                ? (hover ? 0xFF2D6B48 : 0xFF1F5236)
                : (hover ? 0xFF365585 : 0xFF243858));
        int textCol = !enabled ? 0xFF555B6A : (green ? 0xFF90FFB0 : 0xFFFFFFFF);
        g.fill(bx0, by0, bx1, by1, border);
        g.fill(bx0 + 1, by0 + 1, bx1 - 1, by1 - 1, bg);
        g.centeredText(this.font, btnText, (bx0 + bx1) / 2, by0 + 5, textCol);
    }

    private void drawInputRow(GuiGraphicsExtractor g, int idx, int contentRight, int mouseX, int mouseY,
                              int accent, String title, String desc, int boxW) {
        int ry0 = listY0 + idx * ROW_H - scroll;
        int ry1 = ry0 + ROW_H;
        if (ry1 <= listY0 || ry0 >= listY1) return;
        int limitX = contentRight - 6 - boxW;
        drawRowBase(g, idx, contentRight, mouseX, mouseY, accent, title, desc, limitX, true);
    }

    private String truncate(String s, int maxW) {
        if (s == null || maxW <= 0) return "";
        if (this.font.width(s) <= maxW) return s;
        return this.font.plainSubstrByWidth(s, Math.max(8, maxW - 8)) + "…";
    }

    private static int statusColor(String s) {
        if (s == null) return 0xFF6B7280;
        String low = s.toLowerCase(Locale.ROOT);
        if (low.contains("ошибка") || low.contains("занят") || low.contains("нет связи")) return 0xFFFF6060;
        if (low.contains("подключено")) return 0xFF50C878;
        if (low.contains("подключаюсь") || low.contains("подключение") || low.contains("жду") || low.contains("пауза")) {
            return 0xFFFFB830;
        }
        return 0xFF8890A2;
    }

    // ------------------------------------------------------------------ ввод (мышь / клавиатура)

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        double mx = event.x();
        double my = event.y();
        int btn = event.button();

        // Вкладки
        if (btn == InputConstants.MOUSE_BUTTON_LEFT && my >= tabY0 && my < tabY1 && mx >= listX0 && mx < listX1) {
            int panelW = listX1 - listX0;
            int gap = 3;
            int tabW = (panelW - gap * (TAB_COUNT - 1)) / TAB_COUNT;
            for (int i = 0; i < TAB_COUNT; i++) {
                int tx0 = listX0 + i * (tabW + gap);
                int tx1 = (i == TAB_COUNT - 1) ? listX1 : tx0 + tabW;
                if (mx >= tx0 && mx < tx1) {
                    if (i != activeTab) {
                        UiSound.click();
                        selectTab(i);
                    }
                    return true;
                }
            }
        }

        // Футер: HUD ВКЛ/ВЫКЛ и Готово
        if (btn == InputConstants.MOUSE_BUTTON_LEFT && my >= doneY0 && my < doneY1) {
            if (mx >= hudToggleX0 && mx < hudToggleX1) {
                UiSound.click();
                FriendConfig cfg = FriendLocatorClient.config;
                cfg.showHud = !cfg.showHud;
                cfg.save();
                return true;
            }
            if (mx >= doneX0 && mx < doneX1) {
                UiSound.click();
                this.onClose();
                return true;
            }
        }

        // Кнопка «Подключиться» на вкладке «Друзья»
        if (activeTab == TAB_FRIENDS && btn == InputConstants.MOUSE_BUTTON_LEFT
                && mx >= connectX0 && mx < connectX1 && my >= connectY0 && my < connectY1) {
            UiSound.click();
            connect();
            return true;
        }

        int clipY0 = scrollAreaY0();
        int maxS = maxScroll();
        int contentRight = maxS > 0 ? listX1 - SCROLLBAR_W - 2 : listX1;

        // Скроллбар
        if (btn == InputConstants.MOUSE_BUTTON_LEFT && maxS > 0
                && mx >= listX1 - SCROLLBAR_W - 2 && mx <= listX1 + 2 && my >= clipY0 && my < listY1) {
            int tY = thumbY();
            int tH = thumbHeight();
            if (my >= tY && my < tY + tH) {
                scrollDragOffset = my - tY;
            } else {
                scrollDragOffset = tH / 2.0;
                setScrollFromThumbY(my - scrollDragOffset);
            }
            draggingScrollbar = true;
            return true;
        }

        // Сначала даём EditBox обработать клик по себе (если клик пришёлся в видимое текстовое поле)
        if (super.mouseClicked(event, isDoubleClick)) {
            return true;
        }

        // Клики по строкам контента
        if ((btn == InputConstants.MOUSE_BUTTON_LEFT || btn == InputConstants.MOUSE_BUTTON_RIGHT)
                && mx >= listX0 && mx < contentRight && my >= clipY0 && my < listY1) {
            int idx = (int) ((my - clipY0 + scroll) / ROW_H);
            switch (activeTab) {
                case TAB_FRIENDS -> {
                    return handleFriendsClick(idx, mx, btn, contentRight);
                }
                case TAB_SETTINGS -> {
                    return handleSettingsClick(idx, mx, btn, contentRight);
                }
                case TAB_DIRECT -> {
                    return handleDirectClick(idx, btn);
                }
                default -> {}
            }
        }

        return false;
    }

    private boolean handleFriendsClick(int idx, double mx, int btn, int contentRight) {
        if (btn != InputConstants.MOUSE_BUTTON_LEFT) return false;
        List<String> friends = FriendLocatorClient.config.friends;
        if (idx < 0 || idx >= friends.size()) return false;

        String name = friends.get(idx);
        int delX1 = contentRight - 6;
        int delX0 = delX1 - DEL_BTN_W;

        if (mx >= delX0 && mx < delX1) {
            UiSound.click();
            FriendLocatorClient.config.removeFriend(name);
            FriendLocatorClient.states.remove(name);
            Relay.forget(name);
            clampScroll();
            showToast("Удалён: " + name, false);
            return true;
        }

        UiSound.click();
        copyCoords(name);
        return true;
    }

    private boolean handleSettingsClick(int idx, double mx, int btn, int contentRight) {
        if (idx < 0 || idx >= SETTINGS_ROWS) return false;
        FriendConfig cfg = FriendLocatorClient.config;
        boolean left = btn == InputConstants.MOUSE_BUTTON_LEFT;
        boolean right = btn == InputConstants.MOUSE_BUTTON_RIGHT;

        // Степперы масштаба (строки 8 и 9)
        if (idx == 8 || idx == 9) {
            int bx1 = contentRight - 6;
            int bx0 = bx1 - BADGE_W;
            int mX1 = bx0 + STEP_BTN_W;
            int pX0 = bx1 - STEP_BTN_W;
            float cur = idx == 8 ? cfg.hudScale : cfg.markerScale;
            float next;
            if (right) {
                next = snapScale(cur - 0.25f);
            } else if (mx >= bx0 && mx < mX1) {
                next = snapScale(cur - 0.25f);
            } else if (mx >= mX1 && mx < pX0) {
                next = 1.0f; // клик по центру — сброс к 1.00x
            } else {
                next = snapScale(cur + 0.25f);
            }
            UiSound.click();
            if (idx == 8) cfg.hudScale = next;
            else cfg.markerScale = next;
            cfg.save();
            return true;
        }

        // Циклические переключатели (ЛКМ вперёд, ПКМ назад)
        if (idx == 4) {
            UiSound.click();
            cfg.layout = cycleLayout(cfg.layout, right ? -1 : 1);
            cfg.save();
            return true;
        }
        if (idx == 6) {
            if (!cfg.showHp) return true;
            UiSound.click();
            cfg.hpMode = cycleHpMode(cfg.hpMode, right ? -1 : 1);
            cfg.save();
            return true;
        }

        if (!left) return false;

        switch (idx) {
            case 0 -> { UiSound.click(); cfg.showHud = !cfg.showHud; cfg.save(); return true; }
            case 1 -> { UiSound.click(); cfg.showWorldMarkers = !cfg.showWorldMarkers; cfg.save(); return true; }
            case 2 -> { UiSound.click(); cfg.showSecondDim = !cfg.showSecondDim; cfg.save(); return true; }
            case 3 -> {
                if (cfg.showSecondDim) {
                    UiSound.click();
                    cfg.netherBeforeOverworld = !cfg.netherBeforeOverworld;
                    cfg.save();
                }
                return true;
            }
            case 5 -> { UiSound.click(); cfg.showHp = !cfg.showHp; cfg.save(); return true; }
            case 7 -> {
                if (cfg.showHp && !FriendConfig.LAYOUT_SEPARATE.equals(cfg.layout)) {
                    UiSound.click();
                    cfg.hpBeforeCoords = !cfg.hpBeforeCoords;
                    cfg.save();
                }
                return true;
            }
            case 10 -> {
                UiSound.click();
                Minecraft mc = this.minecraft != null ? this.minecraft : Minecraft.getInstance();
                mc.gui.setScreen(new HudLayoutScreen(this));
                return true;
            }
            default -> { return false; }
        }
    }

    private boolean handleDirectClick(int idx, int btn) {
        if (btn != InputConstants.MOUSE_BUTTON_LEFT) return false;
        FriendConfig cfg = FriendLocatorClient.config;
        if (idx == 0) {
            UiSound.click();
            cfg.directHostMode = !cfg.directHostMode;
            cfg.save();
            return true;
        }
        if (idx == 3) {
            UiSound.click();
            applyDirect();
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingScrollbar) {
            setScrollFromThumbY(event.y() - scrollDragOffset);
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

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (maxScroll() > 0 && scrollY != 0) {
            scroll -= (int) Math.round(scrollY * 22);
            clampScroll();
            syncEditBoxes();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        int key = event.key();
        if (key == InputConstants.KEY_RETURN || key == InputConstants.KEY_NUMPADENTER) {
            if (activeTab == TAB_FRIENDS && roomBox != null && roomBox.isFocused()) {
                UiSound.click();
                connect();
                return true;
            }
            if (activeTab == TAB_DIRECT && ((portBox != null && portBox.isFocused())
                    || (addrBox != null && addrBox.isFocused()))) {
                UiSound.click();
                applyDirect();
                return true;
            }
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}

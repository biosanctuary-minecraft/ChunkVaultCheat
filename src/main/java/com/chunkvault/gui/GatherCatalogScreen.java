package com.chunkvault.gui;

import com.chunkvault.Lang;
import com.chunkvault.bot.BotInventoryHelper;
import com.chunkvault.bot.GatherRequest;
import com.chunkvault.bot.GathererBot;
import com.chunkvault.bot.VanillaRecipeCatalog;
import com.chunkvault.bot.VanillaRecipeCatalog.CatalogCategory;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dedicated Creative-style modal selector for «Добытчик»:
 * category tabs + scrollable item icon grid on the left, empty-by-default Order Basket
 * with per-item left icons on the right, and a bold green checkmark confirm button in the bottom-right corner.
 */
public class GatherCatalogScreen extends Screen {

    private static final int SLOT_SIZE = 20;
    private static final int BASKET_ROW_H = 24;
    private static final int SCROLLBAR_W = 6;

    private final Screen parent;
    private final Map<String, Integer> basket = new LinkedHashMap<>();
    private final Map<String, ItemStack> iconCache = new LinkedHashMap<>();

    private CatalogCategory activeCategory = CatalogCategory.ALL;
    private List<String> filteredItems = List.of();
    private String searchText = "";
    private EditBox searchBox;

    private int gridScroll;
    private int basketScroll;
    private boolean draggingGridScroll;

    private int panelX0, panelY0, panelX1, panelY1;
    private int tabsY0, tabsY1;
    private int[] tabX0 = new int[CatalogCategory.values().length];
    private int[] tabX1 = new int[CatalogCategory.values().length];
    private int clearSearchX0, clearSearchX1, closeX0, closeX1, headerBtnY0, headerBtnY1;
    private int gridX0, gridY0, gridX1, gridY1;
    private int basketX0, basketY0, basketX1, basketY1;
    private int basketHeaderY0, basketHeaderY1, clearBasketX0, clearBasketX1;
    private int okX0, okY0, okX1, okY1;
    private int cols = 8;

    public GatherCatalogScreen(Screen parent) {
        super(Lang.c("bot.catalog.title"));
        this.parent = parent;
        for (GatherRequest req : GathererBot.get().queue()) {
            String itemId = req.toItemId();
            if (itemId != null && !itemId.isEmpty()) {
                int qty = req.targetCount() <= 0 ? 64 : req.targetCount();
                basket.merge(itemId, qty, Integer::sum);
            }
        }
    }

    @Override
    protected void init() {
        super.init();
        int panelW = Math.min(460, this.width - 16);
        int panelH = Math.min(290, this.height - 16);
        panelX0 = (this.width - panelW) / 2;
        panelY0 = (this.height - panelH) / 2;
        panelX1 = panelX0 + panelW;
        panelY1 = panelY0 + panelH;

        headerBtnY0 = panelY0 + 7;
        headerBtnY1 = headerBtnY0 + 16;
        closeX1 = panelX1 - 8;
        closeX0 = closeX1 - 18;
        clearSearchX1 = closeX0 - 4;
        clearSearchX0 = clearSearchX1 - 16;

        int searchW = Math.min(150, Math.max(90, panelW / 3));
        int searchX = clearSearchX0 - 3 - searchW;
        searchBox = addRenderableWidget(new EditBox(this.font, searchX, headerBtnY0, searchW, 16, Component.literal("catalog_search")));
        searchBox.setMaxLength(48);
        searchBox.setHint(Lang.c("bot.gather.search_hint"));
        searchBox.setValue(searchText);
        searchBox.setResponder(val -> {
            if (!val.equals(searchText)) {
                searchText = val;
                refreshItems();
            }
        });

        tabsY0 = panelY0 + 28;
        tabsY1 = tabsY0 + 22;
        CatalogCategory[] cats = CatalogCategory.values();
        int tabGap = 3;
        int totalTabW = panelW - 16;
        int tabW = (totalTabW - tabGap * (cats.length - 1)) / cats.length;
        for (int i = 0; i < cats.length; i++) {
            tabX0[i] = panelX0 + 8 + i * (tabW + tabGap);
            tabX1[i] = (i == cats.length - 1) ? panelX1 - 8 : tabX0[i] + tabW;
        }

        int bodyY0 = tabsY1 + 5;
        int leftW = Math.max(160, (panelW - 22) * 56 / 100);
        gridX0 = panelX0 + 8;
        gridY0 = bodyY0;
        gridX1 = gridX0 + leftW;
        gridY1 = panelY1 - 10;
        cols = Math.max(6, (leftW - SCROLLBAR_W - 6) / SLOT_SIZE);

        basketX0 = gridX1 + 6;
        basketX1 = panelX1 - 8;
        basketHeaderY0 = bodyY0;
        basketHeaderY1 = bodyY0 + 18;
        clearBasketX1 = basketX1 - 4;
        clearBasketX0 = clearBasketX1 - 54;

        okX1 = panelX1 - 8;
        okX0 = okX1 - 52;
        okY1 = panelY1 - 8;
        okY0 = okY1 - 28;

        basketY0 = basketHeaderY1 + 2;
        basketY1 = okY0 - 6;

        refreshItems();
    }

    private void refreshItems() {
        filteredItems = VanillaRecipeCatalog.get().itemsInCategory(activeCategory, searchText);
        gridScroll = 0;
        clampScrolls();
    }

    private int maxGridScroll() {
        int rows = (filteredItems.size() + cols - 1) / cols;
        int contentH = rows * SLOT_SIZE + 4;
        return Math.max(0, contentH - (gridY1 - gridY0));
    }

    private int maxBasketScroll() {
        int contentH = basket.size() * BASKET_ROW_H + 4;
        return Math.max(0, contentH - (basketY1 - basketY0));
    }

    private void clampScrolls() {
        gridScroll = Math.max(0, Math.min(maxGridScroll(), gridScroll));
        basketScroll = Math.max(0, Math.min(maxBasketScroll(), basketScroll));
    }

    private ItemStack iconOf(String itemId) {
        return iconCache.computeIfAbsent(itemId, id -> {
            Item item = BotInventoryHelper.itemById(id);
            return item != null ? new ItemStack(item) : new ItemStack(Items.BARRIER);
        });
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        g.fill(0, 0, this.width, this.height, 0xB80A0D14);

        // Outer modal window frame
        g.fill(panelX0 - 1, panelY0 - 1, panelX1 + 1, panelY1 + 1, 0xFF3E4B63);
        g.fill(panelX0, panelY0, panelX1, panelY1, 0xFF151923);

        // Title
        g.text(this.font, Lang.s("bot.catalog.title"), panelX0 + 10, headerBtnY0 + 4, 0xFFFFFFFF, true);

        // Clear search & close X buttons
        drawBtn(g, clearSearchX0, headerBtnY0, clearSearchX1, headerBtnY1, "✕", 0xFF3C2830, mouseX, mouseY);
        drawBtn(g, closeX0, headerBtnY0, closeX1, headerBtnY1, "✕", 0xFF7A2D36, mouseX, mouseY);

        // Category tabs strip
        CatalogCategory[] cats = CatalogCategory.values();
        String hoveredCatTooltip = null;
        for (int i = 0; i < cats.length; i++) {
            CatalogCategory cat = cats[i];
            boolean active = cat == activeCategory;
            boolean hov = mouseX >= tabX0[i] && mouseX < tabX1[i] && mouseY >= tabsY0 && mouseY < tabsY1;
            int bg = active ? 0xFF222E3D : (hov ? 0xFF1E2432 : 0xFF10141D);
            g.fill(tabX0[i], tabsY0, tabX1[i], tabsY1, bg);
            if (active) {
                g.fill(tabX0[i], tabsY1 - 2, tabX1[i], tabsY1, 0xFF50E088);
            }
            int iconX = (tabX0[i] + tabX1[i]) / 2 - 8;
            int iconY = tabsY0 + 2;
            g.fakeItem(iconOf(cat.iconItemId()), iconX, iconY);
            if (hov) {
                hoveredCatTooltip = Lang.s(cat.langKey());
            }
        }

        // Left pane: Creative-style item icon grid
        g.fill(gridX0 - 1, gridY0 - 1, gridX1 + 1, gridY1 + 1, 0xFF2B3446);
        g.fill(gridX0, gridY0, gridX1, gridY1, 0xFF10131C);

        int gridContentRight = maxGridScroll() > 0 ? gridX1 - SCROLLBAR_W - 2 : gridX1 - 2;
        int gridInnerX0 = gridX0 + 4;
        int gridInnerY0 = gridY0 + 4;

        String hoveredItemId = null;
        g.enableScissor(gridX0, gridY0, gridContentRight, gridY1);
        for (int idx = 0; idx < filteredItems.size(); idx++) {
            int col = idx % cols;
            int row = idx / cols;
            int sx = gridInnerX0 + col * SLOT_SIZE;
            int sy = gridInnerY0 + row * SLOT_SIZE - gridScroll;
            if (sy + SLOT_SIZE < gridY0 || sy > gridY1) continue;

            String itemId = filteredItems.get(idx);
            boolean inBasket = basket.containsKey(itemId);
            boolean hov = mouseX >= sx && mouseX < sx + SLOT_SIZE - 1
                    && mouseY >= sy && mouseY < sy + SLOT_SIZE - 1
                    && mouseY >= gridY0 && mouseY < gridY1
                    && mouseX >= gridX0 && mouseX < gridContentRight;

            int slotBorder = inBasket ? 0xFF50E088 : 0xFF262D3D;
            g.fill(sx, sy, sx + SLOT_SIZE - 1, sy + SLOT_SIZE - 1, slotBorder);
            g.fill(sx + 1, sy + 1, sx + SLOT_SIZE - 2, sy + SLOT_SIZE - 2, inBasket ? 0xFF172C22 : 0xFF181D29);
            g.fakeItem(iconOf(itemId), sx + 2, sy + 2);
            if (hov) {
                g.fill(sx + 1, sy + 1, sx + SLOT_SIZE - 2, sy + SLOT_SIZE - 2, 0x44FFFFFF);
                hoveredItemId = itemId;
            }
        }
        g.disableScissor();

        int maxGs = maxGridScroll();
        if (maxGs > 0) {
            int trackX0 = gridX1 - SCROLLBAR_W;
            g.fill(trackX0, gridY0, gridX1, gridY1, 0xFF0C0F16);
            int viewH = gridY1 - gridY0;
            int totalH = ((filteredItems.size() + cols - 1) / cols) * SLOT_SIZE + 4;
            int thumbH = Math.max(16, (int) ((double) viewH * viewH / Math.max(1, totalH)));
            int thumbY = gridY0 + (int) ((double) gridScroll / maxGs * (viewH - thumbH));
            g.fill(trackX0 + 1, thumbY, gridX1 - 1, thumbY + thumbH, 0xFF4B5D78);
        }

        // Right pane: Empty-by-default Order Basket with left-side item icons
        g.fill(basketX0 - 1, basketHeaderY0 - 1, basketX1 + 1, basketY1 + 1, 0xFF2B3446);
        g.fill(basketX0, basketHeaderY0, basketX1, basketY1, 0xFF10131C);
        g.fill(basketX0, basketHeaderY0, basketX1, basketHeaderY1, 0xFF1B212E);
        g.text(this.font, Lang.s("bot.catalog.basket", basket.size()), basketX0 + 6, basketHeaderY0 + 5, 0xFFE8EEF8, false);
        drawBtn(g, clearBasketX0, basketHeaderY0 + 2, clearBasketX1, basketHeaderY1 - 2, Lang.s("bot.btn.clear"), 0xFF5A3338, mouseX, mouseY);

        if (basket.isEmpty()) {
            int cy = (basketY0 + basketY1) / 2;
            g.centeredText(this.font, Lang.s("bot.catalog.empty_1"), (basketX0 + basketX1) / 2, cy - 10, 0xFF98A4B8);
            g.centeredText(this.font, Lang.s("bot.catalog.empty_2"), (basketX0 + basketX1) / 2, cy + 4, 0xFF6B778D);
        } else {
            g.enableScissor(basketX0, basketY0, basketX1, basketY1);
            int ry = basketY0 + 2 - basketScroll;
            for (Map.Entry<String, Integer> entry : basket.entrySet()) {
                if (ry + BASKET_ROW_H >= basketY0 && ry <= basketY1) {
                    String itemId = entry.getKey();
                    int qty = entry.getValue();
                    g.fill(basketX0 + 3, ry + 1, basketX1 - 3, ry + BASKET_ROW_H - 1, 0xFF171D29);
                    // Left item icon
                    g.fakeItem(iconOf(itemId), basketX0 + 6, ry + 4);
                    // Middle item name
                    int nameMaxW = Math.max(36, (basketX1 - basketX0) - 108);
                    String label = this.font.plainSubstrByWidth(VanillaRecipeCatalog.get().displayName(itemId), nameMaxW);
                    g.text(this.font, label, basketX0 + 26, ry + 8, 0xFFE8EEF8, false);

                    // Right controls: [-] [xN] [+] [x]
                    int by0 = ry + 4;
                    int by1 = ry + BASKET_ROW_H - 4;
                    int remX1 = basketX1 - 5;
                    int remX0 = remX1 - 14;
                    int plusX1 = remX0 - 3;
                    int plusX0 = plusX1 - 14;
                    int qtyCenterX = plusX0 - 15;
                    int minusX1 = plusX0 - 30;
                    int minusX0 = minusX1 - 14;

                    drawBtn(g, minusX0, by0, minusX1, by1, "-", 0xFF333C4D, mouseX, mouseY);
                    g.centeredText(this.font, "×" + qty, qtyCenterX, ry + 8, 0xFF50E088);
                    drawBtn(g, plusX0, by0, plusX1, by1, "+", 0xFF28557A, mouseX, mouseY);
                    drawBtn(g, remX0, by0, remX1, by1, "✕", 0xFF7A2D36, mouseX, mouseY);
                }
                ry += BASKET_ROW_H;
            }
            g.disableScissor();
        }

        // Bottom-right bold green checkmark button
        boolean okHov = mouseX >= okX0 && mouseX < okX1 && mouseY >= okY0 && mouseY < okY1;
        g.fill(okX0, okY0, okX1, okY1, 0xFF66FFAA);
        g.fill(okX0 + 1, okY0 + 1, okX1 - 1, okY1 - 1, okHov ? 0xFF28C268 : 0xFF1F9D53);
        drawBoldCheckmark(g, (okX0 + okX1) / 2, (okY0 + okY1) / 2);

        super.extractRenderState(g, mouseX, mouseY, partialTick);

        if (okHov) {
            g.setComponentTooltipForNextFrame(this.font, List.of(Lang.c("bot.catalog.confirm_tip")), mouseX, mouseY);
        } else if (hoveredItemId != null) {
            g.setComponentTooltipForNextFrame(
                    this.font,
                    List.of(
                            Component.literal(VanillaRecipeCatalog.get().displayName(hoveredItemId)),
                            Component.literal("§7" + hoveredItemId),
                            Component.literal("§a" + Lang.s("bot.catalog.click_hint"))
                    ),
                    mouseX,
                    mouseY
            );
        } else if (hoveredCatTooltip != null) {
            g.setComponentTooltipForNextFrame(this.font, List.of(Component.literal(hoveredCatTooltip)), mouseX, mouseY);
        }
    }

    private static void drawBoldCheckmark(GuiGraphicsExtractor g, int cx, int cy) {
        int white = 0xFFFFFFFF;
        // Left descending stroke of checkmark
        g.fill(cx - 8, cy + 0, cx - 5, cy + 3, white);
        g.fill(cx - 7, cy + 1, cx - 4, cy + 4, white);
        g.fill(cx - 5, cy + 2, cx - 2, cy + 5, white);
        g.fill(cx - 4, cy + 3, cx - 1, cy + 6, white);
        // Bottom vertex & ascending right stroke of checkmark
        g.fill(cx - 2, cy + 2, cx + 1, cy + 5, white);
        g.fill(cx - 1, cy + 1, cx + 2, cy + 4, white);
        g.fill(cx + 1, cy - 1, cx + 4, cy + 2, white);
        g.fill(cx + 2, cy - 3, cx + 5, cy + 0, white);
        g.fill(cx + 4, cy - 5, cx + 7, cy - 2, white);
        g.fill(cx + 5, cy - 6, cx + 8, cy - 3, white);
    }

    private void drawBtn(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, String text, int baseBg, int mx, int my) {
        boolean hov = mx >= x0 && mx < x1 && my >= y0 && my < y1;
        g.fill(x0, y0, x1, y1, hov ? (baseBg | 0x202020) : baseBg);
        g.centeredText(this.font, text, (x0 + x1) / 2, y0 + Math.max(1, (y1 - y0 - 8) / 2), 0xFFFFFFFF);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        double mx = event.x();
        double my = event.y();
        int btn = event.button();
        boolean shift = (event.modifiers() & 1) != 0;

        if (btn == InputConstants.MOUSE_BUTTON_LEFT) {
            if (mx >= closeX0 && mx < closeX1 && my >= headerBtnY0 && my < headerBtnY1) {
                UiSound.click();
                onClose();
                return true;
            }
            if (mx >= clearSearchX0 && mx < clearSearchX1 && my >= headerBtnY0 && my < headerBtnY1) {
                UiSound.click();
                searchText = "";
                if (searchBox != null) searchBox.setValue("");
                refreshItems();
                return true;
            }
            if (mx >= clearBasketX0 && mx < clearBasketX1 && my >= basketHeaderY0 && my < basketHeaderY1) {
                UiSound.click();
                basket.clear();
                basketScroll = 0;
                return true;
            }
            if (mx >= okX0 && mx < okX1 && my >= okY0 && my < okY1) {
                UiSound.click();
                applyBasketAndClose(shift);
                return true;
            }

            CatalogCategory[] cats = CatalogCategory.values();
            if (my >= tabsY0 && my < tabsY1) {
                for (int i = 0; i < cats.length; i++) {
                    if (mx >= tabX0[i] && mx < tabX1[i]) {
                        if (activeCategory != cats[i]) {
                            UiSound.click();
                            activeCategory = cats[i];
                            refreshItems();
                        }
                        return true;
                    }
                }
            }

            int maxGs = maxGridScroll();
            if (maxGs > 0 && mx >= gridX1 - SCROLLBAR_W && mx < gridX1 && my >= gridY0 && my < gridY1) {
                draggingGridScroll = true;
                updateGridScrollFromMouse(my);
                return true;
            }
        }

        // Left pane grid clicks: LMB = +1 (Shift = +64), RMB = +16
        int gridContentRight = maxGridScroll() > 0 ? gridX1 - SCROLLBAR_W - 2 : gridX1 - 2;
        if (mx >= gridX0 + 4 && mx < gridContentRight && my >= gridY0 && my < gridY1
                && (btn == InputConstants.MOUSE_BUTTON_LEFT || btn == InputConstants.MOUSE_BUTTON_RIGHT)) {
            int col = (int) ((mx - (gridX0 + 4)) / SLOT_SIZE);
            int row = (int) ((my - (gridY0 + 4) + gridScroll) / SLOT_SIZE);
            if (col >= 0 && col < cols && row >= 0) {
                int idx = row * cols + col;
                if (idx >= 0 && idx < filteredItems.size()) {
                    String itemId = filteredItems.get(idx);
                    int add = btn == InputConstants.MOUSE_BUTTON_RIGHT ? 16 : (shift ? 64 : 1);
                    basket.merge(itemId, add, Integer::sum);
                    UiSound.click();
                    return true;
                }
            }
        }

        // Right pane basket clicks
        if (mx >= basketX0 && mx < basketX1 && my >= basketY0 && my < basketY1
                && (btn == InputConstants.MOUSE_BUTTON_LEFT || btn == InputConstants.MOUSE_BUTTON_RIGHT)) {
            int rowIdx = (int) ((my - (basketY0 + 2) + basketScroll) / BASKET_ROW_H);
            if (rowIdx >= 0 && rowIdx < basket.size()) {
                String targetId = new ArrayList<>(basket.keySet()).get(rowIdx);
                int cur = basket.getOrDefault(targetId, 0);
                int step = btn == InputConstants.MOUSE_BUTTON_RIGHT ? 16 : (shift ? 64 : 1);

                int remX1 = basketX1 - 5;
                int remX0 = remX1 - 14;
                int plusX1 = remX0 - 3;
                int plusX0 = plusX1 - 14;
                int minusX1 = plusX0 - 30;
                int minusX0 = minusX1 - 14;

                if (mx >= minusX0 && mx < minusX1) {
                    int next = cur - step;
                    if (next <= 0) basket.remove(targetId);
                    else basket.put(targetId, next);
                    UiSound.click();
                    clampScrolls();
                    return true;
                }
                if (mx >= plusX0 && mx < plusX1) {
                    basket.put(targetId, cur + step);
                    UiSound.click();
                    return true;
                }
                if (mx >= remX0 && mx < remX1 && btn == InputConstants.MOUSE_BUTTON_LEFT) {
                    basket.remove(targetId);
                    UiSound.click();
                    clampScrolls();
                    return true;
                }
            }
        }

        return super.mouseClicked(event, isDoubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingGridScroll) {
            updateGridScrollFromMouse(event.y());
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingGridScroll) {
            draggingGridScroll = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    private void updateGridScrollFromMouse(double my) {
        int maxGs = maxGridScroll();
        if (maxGs <= 0) return;
        int viewH = Math.max(1, gridY1 - gridY0);
        double frac = Math.max(0.0, Math.min(1.0, (my - gridY0) / viewH));
        gridScroll = (int) Math.round(frac * maxGs);
        clampScrolls();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY != 0) {
            if (mouseX >= basketX0 && mouseX < basketX1 && maxBasketScroll() > 0) {
                basketScroll -= (int) Math.round(scrollY * 18);
                clampScrolls();
                return true;
            }
            if (maxGridScroll() > 0) {
                gridScroll -= (int) Math.round(scrollY * 20);
                clampScrolls();
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isEscape()) {
            onClose();
            return true;
        }
        if (event.key() == InputConstants.KEY_RETURN && !basket.isEmpty()) {
            applyBasketAndClose(false);
            return true;
        }
        return super.keyPressed(event);
    }

    private void applyBasketAndClose(boolean startImmediately) {
        List<GatherRequest> requests = new ArrayList<>(basket.size());
        for (Map.Entry<String, Integer> e : basket.entrySet()) {
            if (e.getValue() > 0) {
                requests.add(GatherRequest.fromItemId(e.getKey(), e.getValue()));
            }
        }
        GathererBot.get().replaceQueue(requests);
        if (startImmediately && !requests.isEmpty()) {
            GathererBot.get().start();
        }
        Minecraft.getInstance().setScreenAndShow(parent);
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

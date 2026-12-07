package com.chunkvault.bot;

import com.chunkvault.Lang;
import com.chunkvault.gui.UiSound;
import com.chunkvault.state.ChunkVaultSettings;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Antigravity-style permission gate: pauses before bot actions and asks the user
 * to Approve once, Always Allow this action type, or Deny (via HUD hotkeys, chat buttons, or BotScreen).
 */
public final class BotApprovalManager {
    public enum ActionType {
        REMEMBER_BASE_OBJECTS,
        TAKE_FROM_STORAGE,
        ELYTRA_FLIGHT,
        WALK_TO_TARGET,
        CHOP_WOOD,
        DEPOSIT_TO_CHEST,
        SLEEP_IN_BED,
        PORTAL_ACTION,
        PROCEED_WITHOUT_TOTEMS;

        public String langKey() {
            return "bot.action." + name().toLowerCase(Locale.ROOT);
        }
    }

    public record PendingAction(
            long id,
            ActionType type,
            String title,
            String details,
            Runnable onApprove,
            Runnable onDeny,
            long createdMs
    ) {}

    public record HistoryEntry(
            long timeMs,
            ActionType type,
            String title,
            String outcome
    ) {}

    private static final int MAX_HISTORY = 30;
    private static volatile BotApprovalManager instance;

    private final BooleanSupplier askEnabledSupplier;
    private final Predicate<ActionType> autoAllowedChecker;
    private final BiConsumer<ActionType, Boolean> autoAllowedSetter;
    private final Consumer<PendingAction> onPrompted;
    private final AtomicLong nextId = new AtomicLong(1L);
    private final Deque<HistoryEntry> history = new ArrayDeque<>();
    private volatile PendingAction pending;

    public BotApprovalManager(
            BooleanSupplier askEnabledSupplier,
            Predicate<ActionType> autoAllowedChecker,
            BiConsumer<ActionType, Boolean> autoAllowedSetter,
            Consumer<PendingAction> onPrompted
    ) {
        this.askEnabledSupplier = askEnabledSupplier;
        this.autoAllowedChecker = autoAllowedChecker;
        this.autoAllowedSetter = autoAllowedSetter;
        this.onPrompted = onPrompted != null ? onPrompted : a -> {};
    }

    public static BotApprovalManager get() {
        if (instance == null) {
            synchronized (BotApprovalManager.class) {
                if (instance == null) {
                    instance = new BotApprovalManager(
                            () -> ChunkVaultSettings.get().botAskBeforeActions(),
                            type -> ChunkVaultSettings.get().isBotActionAutoAllowed(type.name()),
                            (type, val) -> ChunkVaultSettings.get().setBotActionAutoAllowed(type.name(), val),
                            BotApprovalManager::notifyClient
                    );
                }
            }
        }
        return instance;
    }

    public synchronized boolean hasPending() {
        return pending != null;
    }

    public synchronized PendingAction pending() {
        return pending;
    }

    public synchronized List<HistoryEntry> history() {
        return new ArrayList<>(history);
    }

    public void request(ActionType type, String title, String details, Runnable onApprove, Runnable onDeny) {
        if (type == null) return;
        boolean ask = askEnabledSupplier.getAsBoolean() && !autoAllowedChecker.test(type);
        if (!ask) {
            recordHistory(type, title, "AUTO");
            if (onApprove != null) onApprove.run();
            return;
        }

        PendingAction action = new PendingAction(
                nextId.getAndIncrement(),
                type,
                title != null ? title : type.name(),
                details != null ? details : "",
                onApprove,
                onDeny,
                System.currentTimeMillis()
        );
        synchronized (this) {
            this.pending = action;
        }
        onPrompted.accept(action);
    }

    public boolean approveOnce() {
        PendingAction action;
        synchronized (this) {
            action = this.pending;
            if (action == null) return false;
            this.pending = null;
        }
        recordHistory(action.type(), action.title(), "APPROVED");
        if (action.onApprove() != null) action.onApprove().run();
        return true;
    }

    public boolean approveAlways() {
        PendingAction action;
        synchronized (this) {
            action = this.pending;
            if (action == null) return false;
            this.pending = null;
        }
        autoAllowedSetter.accept(action.type(), true);
        recordHistory(action.type(), action.title(), "ALWAYS");
        if (action.onApprove() != null) action.onApprove().run();
        return true;
    }

    public boolean deny() {
        PendingAction action;
        synchronized (this) {
            action = this.pending;
            if (action == null) return false;
            this.pending = null;
        }
        recordHistory(action.type(), action.title(), "DENIED");
        if (action.onDeny() != null) action.onDeny().run();
        return true;
    }

    public synchronized void clearPending() {
        this.pending = null;
    }

    private synchronized void recordHistory(ActionType type, String title, String outcome) {
        history.addFirst(new HistoryEntry(System.currentTimeMillis(), type, title, outcome));
        while (history.size() > MAX_HISTORY) {
            history.removeLast();
        }
    }

    private static void notifyClient(PendingAction action) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) return;
        UiSound.click();

        MutableComponent header = Component.literal("§d[Bot] §f" + action.title());
        if (!action.details().isEmpty()) {
            header.append(Component.literal(" §7(" + action.details() + ")"));
        }
        mc.player.sendSystemMessage(header);

        MutableComponent approveBtn = Component.literal("[" + Lang.s("bot.approval.btn_allow") + "]")
                .withStyle(s -> s.withColor(ChatFormatting.GREEN)
                        .withClickEvent(new ClickEvent.RunCommand("/cv bot approve"))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal("/cv bot approve"))));

        MutableComponent alwaysBtn = Component.literal("[" + Lang.s("bot.approval.btn_always") + "]")
                .withStyle(s -> s.withColor(ChatFormatting.AQUA)
                        .withClickEvent(new ClickEvent.RunCommand("/cv bot always"))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal("/cv bot always"))));

        MutableComponent denyBtn = Component.literal("[" + Lang.s("bot.approval.btn_deny") + "]")
                .withStyle(s -> s.withColor(ChatFormatting.RED)
                        .withClickEvent(new ClickEvent.RunCommand("/cv bot deny"))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal("/cv bot deny"))));

        MutableComponent row = Component.literal("  ")
                .append(approveBtn).append(Component.literal("  "))
                .append(alwaysBtn).append(Component.literal("  "))
                .append(denyBtn);
        mc.player.sendSystemMessage(row);
    }
}

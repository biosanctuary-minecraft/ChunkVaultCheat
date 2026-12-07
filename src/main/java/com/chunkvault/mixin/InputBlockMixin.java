package com.chunkvault.mixin;

import com.chunkvault.autopilot.ElytraAutopilot;
import com.chunkvault.autopilot.GhastAutopilot;
import com.chunkvault.bot.BotDirectWalker;
import com.chunkvault.state.UiInputGuard;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardInput.class)
public abstract class InputBlockMixin extends ClientInput {

    @Inject(method = "tick", at = @At("TAIL"))
    private void chunkvault$blockInputWhenMenuOpen(CallbackInfo ci) {
        if (UiInputGuard.isFullBlock()) {
            this.keyPresses = Input.EMPTY;
            this.moveVector = Vec2.ZERO;
            KeyMapping.releaseAll();
            return;
        }
        GhastAutopilot auto = GhastAutopilot.get();
        if (auto.isFlying()) {
            boolean fwd = auto.forwardInput();
            boolean back = auto.backwardInput();
            boolean left = auto.leftInput();
            boolean right = auto.rightInput();
            boolean jump = auto.jumpInput();
            this.keyPresses = new Input(fwd, back, left, right, jump, false, false);
            float fVal = (fwd ? 1.0f : 0.0f) - (back ? 1.0f : 0.0f);
            float sVal = (left ? 1.0f : 0.0f) - (right ? 1.0f : 0.0f);
            this.moveVector = new Vec2(sVal, fVal);
            return;
        }
        if (ElytraAutopilot.get().isFlying()) {
            boolean elytraJump = ElytraAutopilot.get().jumpInput();
            this.keyPresses = new Input(false, false, false, false, elytraJump, false, false);
            this.moveVector = Vec2.ZERO;
            return;
        }
        if (ElytraAutopilot.get().isGroundWalking()) {
            boolean fwd = ElytraAutopilot.get().groundWalkForward();
            boolean jump = ElytraAutopilot.get().groundWalkJump();
            this.keyPresses = new Input(fwd, false, false, false, jump, false, false);
            this.moveVector = new Vec2(0.0f, fwd ? 1.0f : 0.0f);
            return;
        }
        if (BotDirectWalker.isWalking()) {
            boolean fwd = BotDirectWalker.forwardInput();
            boolean jump = BotDirectWalker.jumpInput();
            this.keyPresses = new Input(fwd, false, false, false, jump, false, false);
            this.moveVector = new Vec2(0.0f, fwd ? 1.0f : 0.0f);
            return;
        }
        if (UiInputGuard.isShiftBlocked() && this.keyPresses.shift()) {
            this.keyPresses = new Input(
                    this.keyPresses.forward(),
                    this.keyPresses.backward(),
                    this.keyPresses.left(),
                    this.keyPresses.right(),
                    this.keyPresses.jump(),
                    false,
                    this.keyPresses.sprint()
            );
        }
    }
}

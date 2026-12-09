package com.github.unstoppalezzz.reden.mixin.undo;

import com.github.unstoppalezzz.reden.access.PlayerData;
import com.github.unstoppalezzz.reden.mixinhelper.UndoMixinHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayDeque;

@Mixin(targets = "net.minecraft.world.level.block.BrittleIceBlock", remap = false)
public class MixinBrittleIceBlock {
    @Unique
    private static final ArrayDeque<Boolean> reden$started = new ArrayDeque<>();

    @Inject(method = "stepOn", at = @At("HEAD"))
    private void reden$onStepOn(Level level, BlockPos pos, BlockState state, Entity entity, CallbackInfo ci) {
        if (level.isClientSide() || !(entity instanceof ServerPlayer player)) return;
        boolean started = false;
        boolean cracks = level instanceof ServerLevel serverLevel
            && !serverLevel.getBlockTicks().hasScheduledTick(pos, state.getBlock());
        if (cracks && UndoMixinHelper.INSTANCE.getRecording() == null) {
            UndoMixinHelper.playerStartRecording(player, PlayerData.UndoRecord.Cause.USE_BLOCK);
            started = UndoMixinHelper.INSTANCE.getRecording() != null;
        }
        reden$started.push(started);
    }

    @Inject(method = "stepOn", at = @At("RETURN"))
    private void reden$afterStepOn(Level level, BlockPos pos, BlockState state, Entity entity, CallbackInfo ci) {
        if (level.isClientSide() || !(entity instanceof ServerPlayer player)) return;
        if (!reden$started.isEmpty() && reden$started.pop()) {
            UndoMixinHelper.playerStopRecording(player);
        }
    }
}

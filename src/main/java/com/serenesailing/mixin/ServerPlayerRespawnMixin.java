package com.serenesailing.mixin;

import com.serenesailing.event.ShipRespawnValidator;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.portal.DimensionTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Delegates ship-bed respawn validation to {@link ShipRespawnValidator}.
 * Priority 500 ensures HEAD validation runs before Sable's default-priority (1000) respawn hook.
 */
@Mixin(value = ServerPlayer.class, priority = 500)
public abstract class ServerPlayerRespawnMixin {

    @Unique
    private boolean serenesailing$deferredRespawnCheck;

    @Inject(
            method = "findRespawnPositionAndUseSpawnBlock(ZLnet/minecraft/world/level/portal/DimensionTransition$PostDimensionTransition;)Lnet/minecraft/world/level/portal/DimensionTransition;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void serenesailing$validateShipBedHead(
            boolean keepInventory,
            DimensionTransition.PostDimensionTransition postTransition,
            CallbackInfoReturnable<DimensionTransition> cir
    ) {
        this.serenesailing$deferredRespawnCheck = ShipRespawnValidator.validateHead(
                (ServerPlayer) (Object) this, postTransition, cir);
    }

    @Inject(
            method = "findRespawnPositionAndUseSpawnBlock(ZLnet/minecraft/world/level/portal/DimensionTransition$PostDimensionTransition;)Lnet/minecraft/world/level/portal/DimensionTransition;",
            at = @At("RETURN"),
            cancellable = true
    )
    private void serenesailing$validateShipBedReturn(
            boolean keepInventory,
            DimensionTransition.PostDimensionTransition postTransition,
            CallbackInfoReturnable<DimensionTransition> cir
    ) {
        if (this.serenesailing$deferredRespawnCheck) {
            this.serenesailing$deferredRespawnCheck = false;
            ShipRespawnValidator.validateReturn((ServerPlayer) (Object) this, postTransition, cir);
        }
    }
}
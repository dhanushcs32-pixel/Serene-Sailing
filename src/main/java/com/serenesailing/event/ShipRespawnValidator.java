package com.serenesailing.event;

import com.serenesailing.SereneSailing;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.mixinterface.respawn_point.ServerPlayerRespawnExtension;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.plot.LevelPlot;
import dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder;
import dev.ryanhcode.sable.sublevel.tracking_points.SubLevelTrackingPointSavedData;
import dev.ryanhcode.sable.sublevel.tracking_points.TrackingPoint;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.portal.DimensionTransition;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Validates ship beds and respawn anchors on assembled Sable sub-levels.
 * Handles loaded ships immediately at HEAD, disassembled ships at HEAD/RETURN,
 * and unloaded/holding ships asynchronously once Sable finishes loading the ship.
 */
@EventBusSubscriber(modid = SereneSailing.MOD_ID)
public final class ShipRespawnValidator {

    private static final int DEFERRED_TIMEOUT_TICKS = 200;

    private record PendingBedCheck(
            ResourceKey<Level> respawnDim,
            UUID trackingId,
            UUID subLevelId,
            BlockPos respawnPos,
            BlockPos anchorPos,
            int ticksRemaining
    ) {}

    private static final Map<UUID, PendingBedCheck> PENDING_CHECKS = new ConcurrentHashMap<>();

    private static volatile Field queuedFreezeField;
    private static volatile boolean queuedFreezeLookedUp = false;
    private static volatile Method freezeToMethod;
    private static volatile boolean freezeToLookedUp = false;

    private ShipRespawnValidator() {}

    /**
     * Runs at HEAD of {@code ServerPlayer#findRespawnPositionAndUseSpawnBlock}.
     *
     * @return {@code true} if the ship is currently unloaded/in-holding and needs a post-take RETURN check.
     */
    public static boolean validateHead(
            ServerPlayer self,
            DimensionTransition.PostDimensionTransition postTransition,
            CallbackInfoReturnable<DimensionTransition> cir
    ) {
        if (!(self instanceof ServerPlayerRespawnExtension ext) || self.server == null) {
            return false;
        }
        PENDING_CHECKS.remove(self.getUUID());

        UUID trackingId = ext.sable$getRespawnPoint();
        if (trackingId == null) {
            return false;
        }

        ResolvedTracking resolved = resolveTrackingPoint(self, trackingId);
        if (resolved == null) {
            SereneSailing.LOGGER.info("[SereneSailing][Respawn:HEAD] Clearing stale ship respawn (missing tracking point {}) for {}",
                    trackingId, self.getScoreboardName());
            failShipRespawn(self, null, trackingId, postTransition, cir);
            return false;
        }

        ServerLevel respawnLevel = resolved.level();
        TrackingPoint tp = resolved.point();

        // Ship was disassembled/removed (Sable flipped inSubLevel to false): verify a real bed/anchor exists at the world pos.
        if (!tp.inSubLevel()) {
            Vector3d worldPt = tp.point();
            BlockPos worldPos = worldPt != null ? BlockPos.containing(worldPt.x, worldPt.y, worldPt.z) : null;
            boolean validWorldBed = worldPos != null
                    && (isValidSpawnBlock(respawnLevel.getBlockState(worldPos))
                    || isValidSpawnBlock(respawnLevel.getBlockState(worldPos.below())));
            if (!validWorldBed) {
                SereneSailing.LOGGER.info("[SereneSailing][Respawn:HEAD] Clearing stale disassembled ship respawn at {} for {}",
                        worldPos, self.getScoreboardName());
                failShipRespawn(self, respawnLevel, trackingId, postTransition, cir);
            }
            return false;
        }

        BlockPos respawnPos = self.getRespawnPosition();
        Vector3d localPt = tp.point();
        BlockPos anchorPos = localPt != null ? BlockPos.containing(localPt.x, localPt.y, localPt.z) : null;

        ServerSubLevel ssl = findLoadedSubLevel(respawnLevel, tp.subLevelID(), anchorPos);
        if (ssl != null) {
            if (ssl.isRemoved()) {
                SereneSailing.LOGGER.info("[SereneSailing][Respawn:HEAD] Clearing stale ship respawn (sub-level {} removed) for {}",
                        tp.subLevelID(), self.getScoreboardName());
                failShipRespawn(self, respawnLevel, trackingId, postTransition, cir);
                return false;
            }
            ServerLevel plotLevel = ssl.getLevel();
            LevelPlot plot = ssl.getPlot();
            if (plotLevel == null) {
                return false;
            }

            BlockState respawnState = (respawnPos != null && (plot == null || plot.contains(new ChunkPos(respawnPos))))
                    ? readPlotBlockState(plot, plotLevel, respawnPos) : null;
            BlockState anchorState = (anchorPos != null && (plot == null || plot.contains(new ChunkPos(anchorPos))))
                    ? readPlotBlockState(plot, plotLevel, anchorPos) : null;

            if (respawnState == null && anchorState == null) {
                // Plot chunk not loaded yet despite sub-level existing: defer check until loaded.
                return true;
            }

            boolean valid = respawnState != null
                    ? isValidSpawnBlock(respawnState)
                    : isValidSpawnBlock(anchorState);
            if (!valid) {
                SereneSailing.LOGGER.info("[SereneSailing][Respawn:HEAD] Clearing ghost ship bed for {} (respawnPos={} -> {}, anchorPos={} -> {})",
                        self.getScoreboardName(), respawnPos, respawnState, anchorPos, anchorState);
                failShipRespawn(self, respawnLevel, trackingId, postTransition, cir);
            }
            return false;
        }

        // Ship is currently unloaded or in Sable's HoldingSubLevel map.
        // If its plot chunk happens to still be loaded in memory, we can validate immediately.
        BlockPos checkPos = respawnPos != null ? respawnPos : anchorPos;
        if (checkPos != null) {
            LevelChunk plotChunk = respawnLevel.getChunkSource().getChunkNow(checkPos.getX() >> 4, checkPos.getZ() >> 4);
            if (plotChunk != null) {
                BlockState state = plotChunk.getBlockState(checkPos);
                if (!isValidSpawnBlock(state)) {
                    SereneSailing.LOGGER.info("[SereneSailing][Respawn:HEAD] Clearing ghost ship bed on holding/unloaded ship for {} ({} -> {})",
                            self.getScoreboardName(), checkPos, state);
                    failShipRespawn(self, respawnLevel, trackingId, postTransition, cir);
                    return false;
                }
                // Live bed confirmed directly from plot chunk!
                return false;
            }
        }

        // Plot chunk is not in memory yet: let Sable's take() run and inspect the outcome at RETURN.
        return true;
    }

    /**
     * Runs at RETURN only when HEAD deferred because the ship was unloaded or in holding.
     * Never fails a live ship simply because Sable loads it asynchronously via {@code sable$queuedFreeze}.
     */
    public static void validateReturn(
            ServerPlayer self,
            DimensionTransition.PostDimensionTransition postTransition,
            CallbackInfoReturnable<DimensionTransition> cir
    ) {
        if (!(self instanceof ServerPlayerRespawnExtension ext) || self.server == null) {
            return;
        }
        UUID trackingId = ext.sable$getRespawnPoint();
        if (trackingId == null) {
            // Sable's take() already failed and cleared sable$respawnPoint (vanilla fell back to world spawn).
            return;
        }

        ResolvedTracking resolved = resolveTrackingPoint(self, trackingId);
        if (resolved == null) {
            failShipRespawn(self, null, trackingId, postTransition, cir);
            return;
        }

        ServerLevel respawnLevel = resolved.level();
        TrackingPoint tp = resolved.point();

        // If Sable's take() did NOT queue a sub-level freeze and the ship isn't loaded,
        // take() fell back to a dead globalPlaceholderPosition with no real ship behind it.
        if (ext.sable$getQueuedFreeze() == null) {
            BlockPos anchorPos = tp.point() != null ? BlockPos.containing(tp.point().x, tp.point().y, tp.point().z) : null;
            ServerSubLevel ssl = findLoadedSubLevel(respawnLevel, tp.subLevelID(), anchorPos);
            if (ssl == null || ssl.isRemoved()) {
                SereneSailing.LOGGER.info("[SereneSailing][Respawn:RETURN] Clearing dead placeholder ship respawn for {}",
                        self.getScoreboardName());
                failShipRespawn(self, respawnLevel, trackingId, postTransition, cir);
                return;
            }
        }

        // Ship is alive in HoldingSubLevel / disk storage and Sable is loading it asynchronously.
        // Schedule a deferred bed verification once the ship finishes loading.
        BlockPos respawnPos = self.getRespawnPosition();
        BlockPos anchorPos = tp.point() != null ? BlockPos.containing(tp.point().x, tp.point().y, tp.point().z) : null;
        PENDING_CHECKS.put(self.getUUID(), new PendingBedCheck(
                respawnLevel.dimension(), trackingId, tp.subLevelID(), respawnPos, anchorPos, DEFERRED_TIMEOUT_TICKS
        ));
    }

    @SubscribeEvent
    public static void onServerTickPost(ServerTickEvent.Post event) {
        if (PENDING_CHECKS.isEmpty()) {
            return;
        }
        MinecraftServer server = event.getServer();
        if (server == null) {
            return;
        }

        var it = PENDING_CHECKS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, PendingBedCheck> entry = it.next();
            UUID playerId = entry.getKey();
            PendingBedCheck check = entry.getValue();

            ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player == null || player.isRemoved()) {
                it.remove();
                continue;
            }

            ServerLevel respawnLevel = server.getLevel(check.respawnDim());
            if (respawnLevel == null) {
                it.remove();
                continue;
            }

            ServerSubLevel ssl = findLoadedSubLevel(respawnLevel, check.subLevelId(), check.anchorPos());
            if (ssl != null) {
                if (ssl.isRemoved()) {
                    it.remove();
                    evictPlayerToWorldSpawn(server, player, respawnLevel, check.trackingId());
                    continue;
                }
                ServerLevel plotLevel = ssl.getLevel();
                LevelPlot plot = ssl.getPlot();
                if (plotLevel != null) {
                    BlockState respawnState = (check.respawnPos() != null && (plot == null || plot.contains(new ChunkPos(check.respawnPos()))))
                            ? readPlotBlockState(plot, plotLevel, check.respawnPos()) : null;
                    BlockState anchorState = (check.anchorPos() != null && (plot == null || plot.contains(new ChunkPos(check.anchorPos()))))
                            ? readPlotBlockState(plot, plotLevel, check.anchorPos()) : null;

                    if (respawnState != null || anchorState != null) {
                        it.remove();
                        boolean valid = respawnState != null
                                ? isValidSpawnBlock(respawnState)
                                : isValidSpawnBlock(anchorState);
                        if (!valid) {
                            SereneSailing.LOGGER.info("[SereneSailing][Respawn:DEFERRED] Ghost bed detected after ship loaded for {} ({} -> {}); returning to world spawn",
                                    player.getScoreboardName(), check.respawnPos(), respawnState);
                            evictPlayerToWorldSpawn(server, player, respawnLevel, check.trackingId());
                        }
                        continue;
                    }
                }
            }

            int nextTicks = check.ticksRemaining() - 1;
            if (nextTicks <= 0) {
                it.remove();
            } else {
                entry.setValue(new PendingBedCheck(
                        check.respawnDim(), check.trackingId(), check.subLevelId(),
                        check.respawnPos(), check.anchorPos(), nextTicks
                ));
            }
        }
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        PENDING_CHECKS.clear();
    }

    private record ResolvedTracking(ServerLevel level, TrackingPoint point) {}

    private static ResolvedTracking resolveTrackingPoint(ServerPlayer self, UUID trackingId) {
        ServerLevel respawnLevel = self.server.getLevel(self.getRespawnDimension());
        if (respawnLevel != null) {
            TrackingPoint tp = SubLevelTrackingPointSavedData.getOrLoad(respawnLevel).getTrackingPoint(trackingId);
            if (tp != null) {
                return new ResolvedTracking(respawnLevel, tp);
            }
        }
        for (ServerLevel lvl : self.server.getAllLevels()) {
            if (lvl == respawnLevel) continue;
            TrackingPoint tp = SubLevelTrackingPointSavedData.getOrLoad(lvl).getTrackingPoint(trackingId);
            if (tp != null) {
                return new ResolvedTracking(lvl, tp);
            }
        }
        return null;
    }

    private static ServerSubLevel findLoadedSubLevel(ServerLevel level, UUID subLevelId, BlockPos plotPos) {
        SubLevelContainer container = SubLevelContainer.getContainer(level);
        if (!(container instanceof ServerSubLevelContainer serverContainer)) {
            return null;
        }
        if (plotPos != null) {
            LevelPlot plot = serverContainer.getPlot(new ChunkPos(plotPos));
            if (plot != null && plot.getSubLevel() instanceof ServerSubLevel ssl) {
                return ssl;
            }
        }
        if (subLevelId != null) {
            for (ServerSubLevel candidate : serverContainer.getAllSubLevels()) {
                if (candidate.getUniqueId().equals(subLevelId)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static BlockState readPlotBlockState(LevelPlot plot, ServerLevel plotLevel, BlockPos pos) {
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        if (plot != null) {
            for (PlotChunkHolder holder : plot.getLoadedChunks()) {
                LevelChunk chunk = holder.getChunk();
                if (chunk != null && chunk.getPos().x == cx && chunk.getPos().z == cz) {
                    return chunk.getBlockState(pos);
                }
            }
        }
        LevelChunk chunk = plotLevel.getChunkSource().getChunkNow(cx, cz);
        return chunk != null ? chunk.getBlockState(pos) : null;
    }

    private static boolean isValidSpawnBlock(BlockState state) {
        if (state == null) {
            return false;
        }
        return state.getBlock() instanceof BedBlock
                || (state.getBlock() instanceof RespawnAnchorBlock
                    && state.getValue(RespawnAnchorBlock.CHARGE) > 0);
    }

    private static void failShipRespawn(
            ServerPlayer self,
            ServerLevel respawnLevel,
            UUID trackingId,
            DimensionTransition.PostDimensionTransition postTransition,
            CallbackInfoReturnable<DimensionTransition> cir
    ) {
        if (respawnLevel != null) {
            SubLevelTrackingPointSavedData.getOrLoad(respawnLevel).removeTrackingPoint(trackingId);
        }
        self.setRespawnPosition(Level.OVERWORLD, null, 0.0F, false, false);
        clearQueuedFreeze(self);
        cir.setReturnValue(DimensionTransition.missingRespawnBlock(self.server.overworld(), self, postTransition));
    }

    private static void evictPlayerToWorldSpawn(MinecraftServer server, ServerPlayer player, ServerLevel respawnLevel, UUID trackingId) {
        if (respawnLevel != null) {
            SubLevelTrackingPointSavedData.getOrLoad(respawnLevel).removeTrackingPoint(trackingId);
        }
        player.setRespawnPosition(Level.OVERWORLD, null, 0.0F, false, false);
        clearQueuedFreeze(player);
        unfreezePlayer(player);
        if (player.connection != null) {
            player.connection.send(new ClientboundGameEventPacket(
                    ClientboundGameEventPacket.NO_RESPAWN_BLOCK_AVAILABLE, 0.0F));
        }
        ServerLevel overworld = server.overworld();
        BlockPos spawn = overworld.getSharedSpawnPos();
        player.teleportTo(overworld, spawn.getX() + 0.5, spawn.getY() + 0.1, spawn.getZ() + 0.5,
                overworld.getSharedSpawnAngle(), 0.0f);
    }

    private static void clearQueuedFreeze(ServerPlayer self) {
        if (!queuedFreezeLookedUp) {
            queuedFreezeLookedUp = true;
            try {
                Field f = ServerPlayer.class.getDeclaredField("sable$queuedFreeze");
                f.setAccessible(true);
                queuedFreezeField = f;
            } catch (Throwable t) {
                SereneSailing.LOGGER.warn("[SereneSailing] Could not locate sable$queuedFreeze field on ServerPlayer", t);
            }
        }
        Field f = queuedFreezeField;
        if (f != null) {
            try {
                f.set(self, null);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void unfreezePlayer(ServerPlayer player) {
        if (!freezeToLookedUp) {
            freezeToLookedUp = true;
            try {
                Method m = ServerPlayer.class.getMethod("sable$freezeTo", UUID.class, Vector3dc.class);
                freezeToMethod = m;
            } catch (Throwable ignored) {
            }
        }
        Method m = freezeToMethod;
        if (m != null) {
            try {
                m.invoke(player, null, null);
            } catch (Throwable ignored) {
            }
        }
    }
}
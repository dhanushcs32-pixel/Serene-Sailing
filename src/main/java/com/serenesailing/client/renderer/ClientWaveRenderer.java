package com.serenesailing.client.renderer;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.serenesailing.config.SereneSailingClientConfig;
import com.serenesailing.hold.HoldMaskGeometry;
import com.serenesailing.hold.HoldRegistry;
import com.serenesailing.hold.HoldScanner;
import com.serenesailing.hold.SableWaterOcclusion;
import com.serenesailing.physics.waves.GerstnerWaveEngine;
import com.serenesailing.physics.waves.WaveSurface;
import dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3dc;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.plot.LevelPlot;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.lwjgl.opengl.GL11;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client-side visual representation of Gerstner ocean waves using an isolated,
 * self-contained {@link Tesselator} pass during
 * {@link RenderLevelStageEvent.Stage#AFTER_PARTICLES}.
 *
 * <p>
 * Key visual & architectural highlights:
 * <ul>
 * <li><b>Real Animated Water Texture:</b> Statically locked 1x1 block UVs match
 * vanilla Minecraft's
 * animated {@code block/water_still} sprite with zero stretching or
 * sliding.</li>
 * <li><b>Natural Beach-Only Crescent Surf Breakers:</b> Detached, high-contrast
 * white crescent surf lines
 * form exclusively along natural sloping beaches (ignoring wooden docks, piers,
 * and deep cutouts),
 * roll shoreward, and wash out cleanly on the sand slope.</li>
 * <li><b>Seamless Boundary Pinning:</b> Pinned to {@code 62.890f} at all
 * solid/dock edges with smooth biome
 * color and uniform alpha, eliminating hollow polygon gaps and jagged sawtooth
 * triangles.</li>
 * <li><b>Active Multi-Zone Wave Particles:</b> Responsive water splashes and
 * bubbles along
 * breaking beach surf, open-ocean swells, and underway ship hulls.</li>
 * </ul>
 */
public class ClientWaveRenderer {

    private static final double SEA_LEVEL_WATER_SURFACE = 62.88;
    private static final float VANILLA_WATER_TOP_Y = 62.890f;
    /** Depth-only culler height: sits just above vanilla's 62.8889 water face to eliminate double-layered water. */
    private static final float VANILLA_WATER_CULL_Y = 62.892f;
    private static final float PINNED_WATER_Y = 62.896f;
    private static final int CELL_STEP = 1; // 1x1 block grid matching vanilla Minecraft block resolution

    // Dynamic grid dimensions based on simulation distance
    private static int cachedRadius = -1;
    private static int cachedSteps = -1;
    private static int cachedGridDim = -1;
    private static boolean[][] isWaterSurface = new boolean[0][0];
    private static boolean[][] isNaturalBeachSeed = new boolean[0][0];
    private static boolean[][] isShallowWater = new boolean[0][0];
    private static float[][] cachedShoreDist = new float[0][0];
    private static float[][] cachedObstacleDist = new float[0][0];
    private static int[][] cachedBiomeColor = new int[0][0];
    private static float[][] cachedBiomeMultiplier = new float[0][0];
    private static byte[][] cachedSkyLight = new byte[0][0];
    private static byte[][] cachedBlockLight = new byte[0][0];
    // Reusable per-frame scratch buffers (sized alongside the water cache to eliminate ~1.6 MB/frame GC churn).
    private static boolean[][] scratchMaskedByShipHull = new boolean[0][0];
    private static boolean[][] scratchIsWorldWaterInterior = new boolean[0][0];
    private static float[][] scratchVertDistToMaskedHull = new float[0][0];
    private static float[][] scratchRawVertHullFeather = new float[0][0];
    private static float[][] scratchVertHullFeather = new float[0][0];
    private static float[][] scratchCellLightFactor = new float[0][0];
    private static float[][] scratchRawVertShoreDist = new float[0][0];
    private static float[][] scratchVertShoreDist = new float[0][0];
    private static float[][] scratchWaveOffset = new float[0][0];
    private static float[][] scratchVertFinalY = new float[0][0];
    private static float[][] scratchVertLight = new float[0][0];
    private static int[][] scratchVertPackedLight = new int[0][0];
    private static final boolean[][] SCRATCH_SUB_CULLED = new boolean[6][6];
    private static int lastUnloadedChunkCount = 0;

    private static int cachedCenterX = Integer.MIN_VALUE;
    private static int cachedCenterZ = Integer.MIN_VALUE;
    private static long lastCacheUpdateTick = -1L;

    private static final Map<ClientSubLevel, Vector3d> lastShipPos = new ConcurrentHashMap<>();

    /**
     * Checks if a block state represents natural coastal terrain (sand, gravel,
     * dirt, grass, clay, stone)
     * rather than man-made docks, planks, contraptions, or air cutouts.
     */
    private static boolean isNaturalShoreBlock(BlockState state) {
        return WaveSurface.isNaturalShoreBlock(state); // shared with the server-side physics taper
    }

    /**
     * Resizes the cached grid if simulation distance changes, and scans water
     * surface.
     * Decouples airtight boundary pinning (all solid obstacles/docks) from natural
     * beach surf generation.
     */
    private static void updateWaterCache(Level level, double camX, double camZ, long gameTime) {
        int simChunks = Minecraft.getInstance().options.simulationDistance().get();
        int desiredRadius = Mth.clamp(simChunks * 16, 48, 96);

        if (desiredRadius != cachedRadius) {
            cachedRadius = desiredRadius;
            cachedSteps = cachedRadius / CELL_STEP;
            cachedGridDim = cachedSteps * 2 + 1;
            isWaterSurface = new boolean[cachedGridDim][cachedGridDim];
            isNaturalBeachSeed = new boolean[cachedGridDim][cachedGridDim];
            isShallowWater = new boolean[cachedGridDim][cachedGridDim];
            cachedShoreDist = new float[cachedGridDim][cachedGridDim];
            cachedObstacleDist = new float[cachedGridDim][cachedGridDim];
            cachedBiomeColor = new int[cachedGridDim][cachedGridDim];
            cachedBiomeMultiplier = new float[cachedGridDim][cachedGridDim];
            cachedSkyLight = new byte[cachedGridDim][cachedGridDim];
            cachedBlockLight = new byte[cachedGridDim][cachedGridDim];
            int vDim = cachedGridDim + 1;
            scratchMaskedByShipHull = new boolean[cachedGridDim][cachedGridDim];
            scratchIsWorldWaterInterior = new boolean[vDim][vDim];
            scratchVertDistToMaskedHull = new float[vDim][vDim];
            scratchRawVertHullFeather = new float[vDim][vDim];
            scratchVertHullFeather = new float[vDim][vDim];
            scratchCellLightFactor = new float[cachedGridDim][cachedGridDim];
            scratchRawVertShoreDist = new float[vDim][vDim];
            scratchVertShoreDist = new float[vDim][vDim];
            scratchWaveOffset = new float[vDim][vDim];
            scratchVertFinalY = new float[vDim][vDim];
            scratchVertLight = new float[vDim][vDim];
            scratchVertPackedLight = new int[vDim][vDim];
            cachedCenterX = Integer.MIN_VALUE;
            cachedCenterZ = Integer.MIN_VALUE;
            lastCacheUpdateTick = -1L;
        }

        int camBlockX = Mth.floor(camX);
        int camBlockZ = Mth.floor(camZ);

        if (lastUnloadedChunkCount == 0
                && lastCacheUpdateTick >= 0L && gameTime >= lastCacheUpdateTick
                && gameTime - lastCacheUpdateTick < 15L
                && Math.abs(camBlockX - cachedCenterX) < 4
                && Math.abs(camBlockZ - cachedCenterZ) < 4) {
            return;
        }

        lastCacheUpdateTick = gameTime;
        cachedCenterX = camBlockX;
        cachedCenterZ = camBlockZ;

        int startX = camBlockX - (cachedSteps * CELL_STEP);
        int startZ = camBlockZ - (cachedSteps * CELL_STEP);

        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();

        int minChunkX = startX >> 4;
        int maxChunkX = (startX + cachedGridDim * CELL_STEP) >> 4;
        int minChunkZ = startZ >> 4;
        int maxChunkZ = (startZ + cachedGridDim * CELL_STEP) >> 4;

        int unloadedChunks = 0;
        for (int cx = minChunkX; cx <= maxChunkX; cx++) {
            for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                boolean chunkLoaded = level.getChunkSource().hasChunk(cx, cz);

                int cellMinX = Math.max(0, ((cx << 4) - startX) / CELL_STEP);
                int cellMaxX = Math.min(cachedGridDim - 1, (((cx << 4) + 15) - startX) / CELL_STEP);
                int cellMinZ = Math.max(0, ((cz << 4) - startZ) / CELL_STEP);
                int cellMaxZ = Math.min(cachedGridDim - 1, (((cz << 4) + 15) - startZ) / CELL_STEP);

                if (!chunkLoaded) {
                    unloadedChunks++;
                    for (int gx = cellMinX; gx <= cellMaxX; gx++) {
                        for (int gz = cellMinZ; gz <= cellMaxZ; gz++) {
                            isWaterSurface[gx][gz] = false;
                            isNaturalBeachSeed[gx][gz] = false;
                            isShallowWater[gx][gz] = false;
                            cachedShoreDist[gx][gz] = 99.0f;
                            cachedBiomeMultiplier[gx][gz] = 1.0f;
                            cachedSkyLight[gx][gz] = 15;
                            cachedBlockLight[gx][gz] = 0;
                        }
                    }
                    continue;
                }

                for (int gx = cellMinX; gx <= cellMaxX; gx++) {
                    int wx = startX + gx * CELL_STEP;
                    for (int gz = cellMinZ; gz <= cellMaxZ; gz++) {
                        int wz = startZ + gz * CELL_STEP;

                        probe.set(wx, 62, wz);
                        FluidState fluid = level.getFluidState(probe);
                        if (!fluid.is(FluidTags.WATER)) {
                            isWaterSurface[gx][gz] = false;
                            isShallowWater[gx][gz] = false;
                            cachedShoreDist[gx][gz] = 99.0f;
                            cachedBiomeMultiplier[gx][gz] = 1.0f;
                            cachedSkyLight[gx][gz] = 15;
                            cachedBlockLight[gx][gz] = 0;

                            // Check if this non-water column at Y=62 is natural beach terrain
                            BlockState state62 = level.getBlockState(probe);
                            isNaturalBeachSeed[gx][gz] = isNaturalShoreBlock(state62);
                            continue;
                        }

                        probe.set(wx, 63, wz);
                        BlockState above = level.getBlockState(probe);
                        if (!above.isAir()) {
                            // Wooden dock plank, slab, stair, etc. at Y=63 covers the water surface,
                            // but is NOT a natural beach surf generator unless it's natural terrain
                            isWaterSurface[gx][gz] = false;
                            isShallowWater[gx][gz] = false;
                            isNaturalBeachSeed[gx][gz] = isNaturalShoreBlock(above);
                            cachedShoreDist[gx][gz] = 99.0f;
                            cachedBiomeMultiplier[gx][gz] = 1.0f;
                            cachedSkyLight[gx][gz] = 15;
                            cachedBlockLight[gx][gz] = 0;
                            continue;
                        }

                        isWaterSurface[gx][gz] = true;
                        isNaturalBeachSeed[gx][gz] = false;
                        cachedBiomeColor[gx][gz] = BiomeColors.getAverageWaterColor(level, probe);

                        // Sample ambient sky and block light factor at water surface (Y = 63)
                        cachedSkyLight[gx][gz] = (byte) level.getBrightness(LightLayer.SKY, probe);
                        cachedBlockLight[gx][gz] = (byte) level.getBrightness(LightLayer.BLOCK, probe);

                        // Ocean & Deep Ocean 1.25x swell boost (1.0x in coastal/rivers)
                        cachedBiomeMultiplier[gx][gz] = WaveSurface.oceanMultiplier(level, probe);

                        // Check if this water column sits over a shallow shoaling seabed (Y=61, 60, or 59)
                        boolean shallow = false;
                        for (int depthY = 61; depthY >= 59; depthY--) {
                            probe.set(wx, depthY, wz);
                            BlockState bedState = level.getBlockState(probe);
                            if (!bedState.isAir() && !level.getFluidState(probe).is(FluidTags.WATER)) {
                                shallow = isNaturalShoreBlock(bedState);
                                break;
                            }
                        }
                        isShallowWater[gx][gz] = shallow;
                    }
                }
            }
        }

        // Compute Euclidean Distance-to-Natural-Beach field (Chamfer propagation +
        // smoothing)
        for (int gx = 0; gx < cachedGridDim; gx++) {
            for (int gz = 0; gz < cachedGridDim; gz++) {
                if (!isWaterSurface[gx][gz]) {
                    cachedShoreDist[gx][gz] = 99.0f;
                    continue;
                }
                float minDist = 99.0f;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dz == 0)
                            continue;
                        int nx = gx + dx;
                        int nz = gz + dz;
                        if (nx >= 0 && nx < cachedGridDim && nz >= 0 && nz < cachedGridDim) {
                            if (isNaturalBeachSeed[nx][nz]) {
                                float step = (dx != 0 && dz != 0) ? 1.4142f : 1.0f;
                                if (step < minDist) {
                                    minDist = step;
                                }
                            }
                        }
                    }
                }
                cachedShoreDist[gx][gz] = minDist;
            }
        }

        // Forward & Backward Chamfer Euclidean sweeps (eliminates 45/90-degree
        // Chebyshev square corners)
        for (int pass = 0; pass < 2; pass++) {
            for (int gx = 1; gx < cachedGridDim - 1; gx++) {
                for (int gz = 1; gz < cachedGridDim - 1; gz++) {
                    if (!isWaterSurface[gx][gz] || !isShallowWater[gx][gz])
                        continue;
                    float d = cachedShoreDist[gx][gz];
                    d = Math.min(d, cachedShoreDist[gx - 1][gz] + 1.0f);
                    d = Math.min(d, cachedShoreDist[gx][gz - 1] + 1.0f);
                    d = Math.min(d, cachedShoreDist[gx - 1][gz - 1] + 1.4142f);
                    d = Math.min(d, cachedShoreDist[gx - 1][gz + 1] + 1.4142f);
                    cachedShoreDist[gx][gz] = Math.min(d, 99.0f);
                }
            }
            for (int gx = cachedGridDim - 2; gx >= 1; gx--) {
                for (int gz = cachedGridDim - 2; gz >= 1; gz--) {
                    if (!isWaterSurface[gx][gz] || !isShallowWater[gx][gz])
                        continue;
                    float d = cachedShoreDist[gx][gz];
                    d = Math.min(d, cachedShoreDist[gx + 1][gz] + 1.0f);
                    d = Math.min(d, cachedShoreDist[gx][gz + 1] + 1.0f);
                    d = Math.min(d, cachedShoreDist[gx + 1][gz + 1] + 1.4142f);
                    d = Math.min(d, cachedShoreDist[gx + 1][gz - 1] + 1.4142f);
                    cachedShoreDist[gx][gz] = Math.min(d, 99.0f);
                }
            }
        }

        // Distance-to-any-solid-obstacle field (docks, piers, quays, shorelines) over both deep and shallow water.
        // Used strictly to calm wave height smoothly near docks without triggering natural beach surf foam.
        for (int gx = 0; gx < cachedGridDim; gx++) {
            for (int gz = 0; gz < cachedGridDim; gz++) {
                cachedObstacleDist[gx][gz] = isWaterSurface[gx][gz] ? 99.0f : 0.0f;
            }
        }
        for (int gx = 1; gx < cachedGridDim - 1; gx++) {
            for (int gz = 1; gz < cachedGridDim - 1; gz++) {
                float d = cachedObstacleDist[gx][gz];
                if (d > 0.0f) {
                    d = Math.min(d, cachedObstacleDist[gx - 1][gz] + 1.0f);
                    d = Math.min(d, cachedObstacleDist[gx][gz - 1] + 1.0f);
                    d = Math.min(d, cachedObstacleDist[gx - 1][gz - 1] + 1.4142f);
                    d = Math.min(d, cachedObstacleDist[gx - 1][gz + 1] + 1.4142f);
                    cachedObstacleDist[gx][gz] = d;
                }
            }
        }
        for (int gx = cachedGridDim - 2; gx >= 1; gx--) {
            for (int gz = cachedGridDim - 2; gz >= 1; gz--) {
                float d = cachedObstacleDist[gx][gz];
                if (d > 0.0f) {
                    d = Math.min(d, cachedObstacleDist[gx + 1][gz] + 1.0f);
                    d = Math.min(d, cachedObstacleDist[gx][gz + 1] + 1.0f);
                    d = Math.min(d, cachedObstacleDist[gx + 1][gz + 1] + 1.4142f);
                    d = Math.min(d, cachedObstacleDist[gx + 1][gz - 1] + 1.4142f);
                    cachedObstacleDist[gx][gz] = d;
                }
            }
        }
        lastUnloadedChunkCount = unloadedChunks;
    }

    /**
     * Evaluates the segmented, crisp white beach-surf foam intensity at any
     * fractional world coordinate (wx, wz)
     * and smoothed Euclidean shore distance (sDist).
     * Returns 0.0f outside active surf ribbons, or [0.0..1.0] inside a rolling
     * crescent breaker.
     */
    private static float evaluateBeachSurfRibbon(double wx, double wz, float sDist, double renderTime) {
        if (sDist < 0.9f || sDist > 4.0f) {
            return 0.0f;
        }

        // 1. Along-shore segmentation into natural crescent wave sets (4-10m patches
        // with clear water gaps)
        double setNoise = Math.sin(wx * 0.14 + wz * 0.11 + renderTime * 0.22)
                + Math.cos(wx * 0.09 - wz * 0.16 - renderTime * 0.17) * 0.85;
        float waveSetMask = Mth.clamp((float) ((setNoise - 0.15) / 0.95), 0.0f, 1.0f);
        if (waveSetMask <= 0.01f) {
            return 0.0f;
        }
        // Smoothstep the along-shore crescent tips so each ribbon tapers into a thin point
        waveSetMask = waveSetMask * waveSetMask * (3.0f - 2.0f * waveSetMask);

        // 2. Shoreward phase propagation (waves roll toward sDist -> 0.9)
        double curveWarp = Math.sin(wx * 0.21 + wz * 0.19) * 0.75;
        // Center of the crest travels from sDist = 3.9 down to sDist = 0.95
        double cycle = (renderTime * 0.38 + curveWarp * 0.15) % 1.0;
        if (cycle < 0.0)
            cycle += 1.0;
        float crestCenterDist = 3.9f - (float) cycle * 2.95f;

        // Asymmetric cross-shore ribbon profile: sharp leading shoreward edge, short frothy trail behind
        float distFromCrest = sDist - crestCenterDist;
        float ribbonHalfWidth = 0.34f * (0.55f + 0.45f * waveSetMask);

        float profile;
        if (distFromCrest < 0.0f) {
            // Leading edge (closer to beach): very crisp front
            float norm = -distFromCrest / (ribbonHalfWidth * 0.65f);
            if (norm > 1.0f)
                return 0.0f;
            profile = 1.0f - norm * norm;
        } else {
            // Trailing edge (seaward side): rapid frothy taper
            float norm = distFromCrest / (ribbonHalfWidth * 1.15f);
            if (norm > 1.0f)
                return 0.0f;
            profile = (1.0f - norm) * (1.0f - norm);
        }

        // 3. Distance envelope: fade in smoothly offshore (3.2..4.0) and wash out on sand (0.9..1.4)
        float distEnvelope = 1.0f;
        if (sDist < 1.4f) {
            distEnvelope = Mth.clamp((sDist - 0.9f) / 0.50f, 0.0f, 1.0f);
        } else if (sDist > 3.2f) {
            distEnvelope = Mth.clamp((4.0f - sDist) / 0.80f, 0.0f, 1.0f);
        }

        // Secondary staggered wave train so neighboring beach segments have offset timing
        float secondaryCycle = (float) ((renderTime * 0.38 + 0.5 + Math.cos(wx * 0.12 - wz * 0.14) * 0.18) % 1.0);
        if (secondaryCycle < 0.0f)
            secondaryCycle += 1.0f;
        float crest2Dist = 3.7f - secondaryCycle * 2.7f;
        float d2 = Math.abs(sDist - crest2Dist) / (ribbonHalfWidth * 0.85f);
        float profile2 = d2 < 1.0f ? (1.0f - d2 * d2) * (1.0f - waveSetMask * 0.5f) : 0.0f;

        float combined = Math.max(profile * waveSetMask, profile2 * waveSetMask * 0.85f) * distEnvelope;
        return Mth.clamp(combined, 0.0f, 1.0f);
    }

    /**
     * Renders connected 3D polygonal Gerstner wave quads using an isolated
     * Tesselator pass,
     * plus crisp detached white beach-surf ribbons along natural coastlines.
     */
    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        float partialTick = Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(true);
        if (isHoldOcclusionStage(event.getStage())) {
            renderEnclosedHoldDepthOcclusion(
                    event.getPoseStack().last().pose(),
                    event.getCamera().getPosition(),
                    partialTick,
                    event.getStage()
            );
            if (event.getStage() == UNDERSIDE_STAGE) {
                renderVanillaWaterCuller(
                        event.getPoseStack().last().pose(),
                        event.getCamera().getPosition(),
                        partialTick
                );
            }
            return;
        }
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }

        Level level = mc.level;
        if (level.dimension() != Level.OVERWORLD) {
            return;
        }

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        if (camPos.y < 45.0 || camPos.y > 115.0) {
            return;
        }

        GerstnerWaveEngine.DimensionWaveState waveState = GerstnerWaveEngine.getDimensionState(level);
        double stormIntensity = waveState.smoothedStormIntensity;
        GerstnerWaveEngine.refreshLocalScales();
        if (stormIntensity < 0.04 || GerstnerWaveEngine.getActiveWaveScale(stormIntensity) < 1.0e-4) {
            return;
        }

        long gameTime = level.getGameTime();
        updateWaterCache(level, camPos.x, camPos.z, gameTime);
        if (cachedRadius <= 0 || cachedGridDim <= 0) {
            return;
        }

        int startX = cachedCenterX - (cachedSteps * CELL_STEP);
        int startZ = cachedCenterZ - (cachedSteps * CELL_STEP);

        double windDirX = waveState.smoothedWindDirX;
        double windDirZ = waveState.smoothedWindDirZ;

        double renderTime = (gameTime + partialTick) * 0.05;

        // Precomputed complex-phasor evaluator for both Gerstner swells and short-period chop (~194x fewer trig calls).
        final GerstnerWaveEngine.GridEvaluator gridEval =
                new GerstnerWaveEngine.GridEvaluator(stormIntensity, windDirX, windDirZ, renderTime, CELL_STEP);

        // The mesh is centred on the SAME mean plane physics uses (WaveSurface.MEAN_WATER_Y = 62.905: vanilla's 62.8889
        // top face plus a 16 mm anti-z-fight bias). The old +0.18..+0.40 "elevation boost" lifted the whole sea above the
        // surface boats and swimmers were actually on, which is what put the player under a second water ceiling.

        // --- Sable Sub-Level Hull Masking & Wave Attenuation ---
        boolean[][] maskedByShipHull = scratchMaskedByShipHull;
        for (int gx = 0; gx < cachedGridDim; gx++) {
            Arrays.fill(maskedByShipHull[gx], false);
        }

        maskWaveGridByHoldEnvelopes(
                maskedByShipHull,
                startX,
                startZ,
                CELL_STEP,
                camPos,
                partialTick
        );

        int vertDim = cachedGridDim + 1;

        // Boundary Vertex Pinning: A corner vertex is interior to open ocean if all 4 adjacent
        // 1x1 cells are open water in the world terrain (excluding shorelines and docks).
        boolean[][] isWorldWaterInterior = scratchIsWorldWaterInterior;
        for (int vi = 0; vi < vertDim; vi++) {
            Arrays.fill(isWorldWaterInterior[vi], false);
        }
        for (int vi = 1; vi < cachedGridDim; vi++) {
            for (int vj = 1; vj < cachedGridDim; vj++) {
                if (isWaterSurface[vi - 1][vj - 1]
                        && isWaterSurface[vi - 1][vj]
                        && isWaterSurface[vi][vj - 1]
                        && isWaterSurface[vi][vj]) {
                    isWorldWaterInterior[vi][vj] = true;
                }
            }
        }

        // O(V) Chamfer Euclidean distance field to nearest masked hull cell (replaces O(V * M) brute-force scan).
        float[][] vertDistToMaskedHull = scratchVertDistToMaskedHull;
        float[][] rawVertHullFeather = scratchRawVertHullFeather;
        boolean anyMaskedHull = false;
        for (int vi = 0; vi < vertDim; vi++) {
            Arrays.fill(vertDistToMaskedHull[vi], 99.0f);
            Arrays.fill(rawVertHullFeather[vi], 1.0f);
        }
        for (int gx = 0; gx < cachedGridDim; gx++) {
            for (int gz = 0; gz < cachedGridDim; gz++) {
                if (maskedByShipHull[gx][gz]) {
                    anyMaskedHull = true;
                    vertDistToMaskedHull[gx][gz] = 0.0f;
                    vertDistToMaskedHull[gx + 1][gz] = 0.0f;
                    vertDistToMaskedHull[gx][gz + 1] = 0.0f;
                    vertDistToMaskedHull[gx + 1][gz + 1] = 0.0f;
                }
            }
        }
        if (anyMaskedHull) {
            for (int vi = 1; vi < vertDim - 1; vi++) {
                for (int vj = 1; vj < vertDim - 1; vj++) {
                    float d = vertDistToMaskedHull[vi][vj];
                    if (d > 0.0f) {
                        d = Math.min(d, vertDistToMaskedHull[vi - 1][vj] + 1.0f);
                        d = Math.min(d, vertDistToMaskedHull[vi][vj - 1] + 1.0f);
                        d = Math.min(d, vertDistToMaskedHull[vi - 1][vj - 1] + 1.4142f);
                        d = Math.min(d, vertDistToMaskedHull[vi - 1][vj + 1] + 1.4142f);
                        vertDistToMaskedHull[vi][vj] = d;
                    }
                }
            }
            for (int vi = vertDim - 2; vi >= 1; vi--) {
                for (int vj = vertDim - 2; vj >= 1; vj--) {
                    float d = vertDistToMaskedHull[vi][vj];
                    if (d > 0.0f) {
                        d = Math.min(d, vertDistToMaskedHull[vi + 1][vj] + 1.0f);
                        d = Math.min(d, vertDistToMaskedHull[vi][vj + 1] + 1.0f);
                        d = Math.min(d, vertDistToMaskedHull[vi + 1][vj + 1] + 1.4142f);
                        d = Math.min(d, vertDistToMaskedHull[vi + 1][vj - 1] + 1.4142f);
                        vertDistToMaskedHull[vi][vj] = d;
                    }
                }
            }
            for (int vi = 0; vi < vertDim; vi++) {
                for (int vj = 0; vj < vertDim; vj++) {
                    if (vertDistToMaskedHull[vi][vj] < 4.5f) {
                        rawVertHullFeather[vi][vj] = Mth.clamp(vertDistToMaskedHull[vi][vj] / 4.5f, 0.0f, 1.0f);
                    }
                }
            }
        }

        // 3x3 spatial smoothing filter over vertHullFeather to eliminate mesh tears around ships
        float[][] vertHullFeather = scratchVertHullFeather;
        for (int vi = 0; vi < vertDim; vi++) {
            for (int vj = 0; vj < vertDim; vj++) {
                if (rawVertHullFeather[vi][vj] >= 0.999f) {
                    vertHullFeather[vi][vj] = 1.0f;
                    continue;
                }
                float sum = 0.0f;
                float weightSum = 0.0f;
                for (int di = -1; di <= 1; di++) {
                    for (int dj = -1; dj <= 1; dj++) {
                        int ni = Mth.clamp(vi + di, 0, vertDim - 1);
                        int nj = Mth.clamp(vj + dj, 0, vertDim - 1);
                        float w = (di == 0 && dj == 0) ? 2.0f : 1.0f;
                        sum += rawVertHullFeather[ni][nj] * w;
                        weightSum += w;
                    }
                }
                vertHullFeather[vi][vj] = weightSum > 0.0f ? (sum / weightSum) : rawVertHullFeather[vi][vj];
            }
        }

        // Sample ambient sky and block light at water surface (Y = 63) to match vanilla water lighting
        // Compute true client-side sky brightness (1.0f at noon, 0.20f at midnight)
        float clientSkyBrightness = (level instanceof net.minecraft.client.multiplayer.ClientLevel cl)
                ? cl.getSkyDarken(partialTick)
                : (1.0f - level.getRainLevel(partialTick) * (5.0f / 16.0f)) * (1.0f - level.getThunderLevel(partialTick) * (5.0f / 16.0f));

        // Vanilla water drops to ~0.12f - 0.16f at midnight
        float skySunFactor = 0.14f + 0.86f * Mth.clamp((clientSkyBrightness - 0.20f) / 0.80f, 0.0f, 1.0f);

        float[][] cellLightFactor = scratchCellLightFactor;
        for (int gx = 0; gx < cachedGridDim; gx++) {
            for (int gz = 0; gz < cachedGridDim; gz++) {
                int sky = cachedSkyLight[gx][gz] & 0xFF;
                int block = cachedBlockLight[gx][gz] & 0xFF;
                float blockFactor = LightTexture.getBrightness(level.dimensionType(), block);
                float cellSky = skySunFactor * (sky / 15.0f);
                float cellBright = Math.max(blockFactor, cellSky);
                cellLightFactor[gx][gz] = Mth.clamp(cellBright, 0.0f, 1.0f);
            }
        }

        // Smoothly interpolate vertex shore distance from adjacent water cells (2-pass
        // smoothed for organic curves)
        float[][] rawVertShoreDist = scratchRawVertShoreDist;
        for (int vi = 0; vi < vertDim; vi++) {
            for (int vj = 0; vj < vertDim; vj++) {
                float sum = 0.0f;
                int count = 0;
                boolean nearNaturalSeed = false;
                for (int di = -1; di <= 0; di++) {
                    for (int dj = -1; dj <= 0; dj++) {
                        int ci = vi + di;
                        int cj = vj + dj;
                        if (ci >= 0 && ci < cachedGridDim && cj >= 0 && cj < cachedGridDim) {
                            if (isNaturalBeachSeed[ci][cj]) {
                                nearNaturalSeed = true;
                            }
                            if (isWaterSurface[ci][cj] && cachedShoreDist[ci][cj] < 50.0f) {
                                sum += cachedShoreDist[ci][cj];
                                count++;
                            }
                        }
                    }
                }
                if (nearNaturalSeed) {
                    rawVertShoreDist[vi][vj] = 0.35f;
                } else if (count > 0) {
                    rawVertShoreDist[vi][vj] = sum / count;
                } else {
                    rawVertShoreDist[vi][vj] = 99.0f;
                }
            }
        }

        // 3x3 spatial box filter over vertex shore distance so surf ribbons curve
        // organically without grid stair-stepping
        float[][] vertShoreDist = scratchVertShoreDist;
        for (int vi = 0; vi < vertDim; vi++) {
            for (int vj = 0; vj < vertDim; vj++) {
                if (rawVertShoreDist[vi][vj] > 12.0f) {
                    vertShoreDist[vi][vj] = 99.0f;
                    continue;
                }
                float sum = 0.0f;
                float weightSum = 0.0f;
                for (int di = -1; di <= 1; di++) {
                    for (int dj = -1; dj <= 1; dj++) {
                        int ni = Mth.clamp(vi + di, 0, vertDim - 1);
                        int nj = Mth.clamp(vj + dj, 0, vertDim - 1);
                        float d = rawVertShoreDist[ni][nj];
                        if (d < 20.0f) {
                            float w = (di == 0 && dj == 0) ? 2.0f : 1.0f;
                            sum += d * w;
                            weightSum += w;
                        }
                    }
                }
                vertShoreDist[vi][vj] = weightSum > 0.0f ? (sum / weightSum) : 99.0f;
            }
        }

        float[][] waveOffset = scratchWaveOffset;
        float[][] vertFinalY = scratchVertFinalY;
        float[][] vertLight = scratchVertLight;
        int[][] vertPackedLight = scratchVertPackedLight;

        for (int vi = 0; vi < vertDim; vi++) {
            double vx = startX + vi * CELL_STEP;
            gridEval.beginRow(vx, startZ);
            for (int vj = 0; vj < vertDim; vj++) {
                double vz = startZ + vj * CELL_STEP;

                // Vertex ambient light factor
                float l00 = (vi > 0 && vj > 0) ? cellLightFactor[vi - 1][vj - 1] : 1.0f;
                float l01 = (vi > 0 && vj < cachedGridDim) ? cellLightFactor[vi - 1][vj] : 1.0f;
                float l10 = (vi < cachedGridDim && vj > 0) ? cellLightFactor[vi][vj - 1] : 1.0f;
                float l11 = (vi < cachedGridDim && vj < cachedGridDim) ? cellLightFactor[vi][vj] : 1.0f;
                vertLight[vi][vj] = (l00 + l01 + l10 + l11) * 0.25f;

                // Average light strictly over adjacent water cells so dock/bridge cells (sky=15, block=0) never cause seams.
                int blockSum = 0, skySum = 0, waterCount = 0;
                for (int di = -1; di <= 0; di++) {
                    int ci = vi + di;
                    if (ci < 0 || ci >= cachedGridDim) continue;
                    for (int dj = -1; dj <= 0; dj++) {
                        int cj = vj + dj;
                        if (cj < 0 || cj >= cachedGridDim || !isWaterSurface[ci][cj]) continue;
                        blockSum += cachedBlockLight[ci][cj] & 0xFF;
                        skySum += cachedSkyLight[ci][cj] & 0xFF;
                        waterCount++;
                    }
                }
                if (waterCount == 0) {
                    vertPackedLight[vi][vj] = LightTexture.FULL_SKY;
                    waveOffset[vi][vj] = 0.0f;
                    vertFinalY[vi][vj] = PINNED_WATER_Y;
                    gridEval.stepZ();
                    continue;
                }
                vertPackedLight[vi][vj] = LightTexture.pack(blockSum / waterCount, skySum / waterCount);

                // Un-clamped continuous Gerstner + Trochoidal + Chop wave displacement for water-adjacent vertices
                double h = gridEval.sampleCurrent();
                gridEval.stepZ();

                // Smoothly interpolate Ocean & Deep Ocean 1.25x swell boost from adjacent cells
                float b00 = (vi > 0 && vj > 0) ? cachedBiomeMultiplier[vi - 1][vj - 1] : 1.0f;
                float b01 = (vi > 0 && vj < cachedGridDim) ? cachedBiomeMultiplier[vi - 1][vj] : 1.0f;
                float b10 = (vi < cachedGridDim && vj > 0) ? cachedBiomeMultiplier[vi][vj - 1] : 1.0f;
                float b11 = (vi < cachedGridDim && vj < cachedGridDim) ? cachedBiomeMultiplier[vi][vj] : 1.0f;
                float biomeMult = (b00 + b01 + b10 + b11) * 0.25f;
                h *= biomeMult;

                // Subtle physical wave crest lift inside active beach breakers
                float sDist = vertShoreDist[vi][vj];
                float surfLift = 0.0f;
                if (sDist <= 4.4f) {
                    surfLift = 0.065f * evaluateBeachSurfRibbon(vx, vz, sDist, renderTime);
                }

                if (!isWorldWaterInterior[vi][vj]) {
                    waveOffset[vi][vj] = 0.0f;
                    vertFinalY[vi][vj] = PINNED_WATER_Y;
                    continue; // Pinned boundary vertex on overworld shoreline/dock
                }

                // Smooth 16-block edge taper: flattens waves flush onto untouched vanilla water at the grid border
                int edgeDist = Math.min(Math.min(vi, cachedGridDim - vi), Math.min(vj, cachedGridDim - vj));
                float edgeFade = Mth.clamp(edgeDist / 16.0f, 0.0f, 1.0f);
                edgeFade = edgeFade * edgeFade * (3.0f - 2.0f * edgeFade);

                // Smooth shoreline taper: tapers wave displacement cleanly to 0.0 at beaches
                float shoreTaper = Mth.clamp((sDist - 0.5f) / 5.5f, 0.0f, 1.0f);
                shoreTaper = shoreTaper * shoreTaper * (3.0f - 2.0f * shoreTaper);

                // Smooth obstacle taper around wooden docks, piers, and walls (calms harbor slips cleanly).
                float o00 = (vi > 0 && vj > 0) ? cachedObstacleDist[vi - 1][vj - 1] : 0.0f;
                float o01 = (vi > 0 && vj < cachedGridDim) ? cachedObstacleDist[vi - 1][vj] : 0.0f;
                float o10 = (vi < cachedGridDim && vj > 0) ? cachedObstacleDist[vi][vj - 1] : 0.0f;
                float o11 = (vi < cachedGridDim && vj < cachedGridDim) ? cachedObstacleDist[vi][vj] : 0.0f;
                float oDist = (o00 + o01 + o10 + o11) * 0.25f;
                float obstacleTaper = Mth.clamp((oDist - 0.25f) / 3.75f, 0.0f, 1.0f);
                obstacleTaper = obstacleTaper * obstacleTaper * (3.0f - 2.0f * obstacleTaper);
                float combinedTaper = Math.min(shoreTaper, obstacleTaper);

                // Exact match to WaveSurface.offset(): shape(h) * taper vanishes to 0.0 at docks/beaches (no 6 cm lip).
                float shapedH = ((float) WaveSurface.shape(h) * combinedTaper + surfLift) * edgeFade;
                float smoothHullFeather = vertHullFeather[vi][vj];
                if (smoothHullFeather < 1.0f) {
                    shapedH *= Mth.lerp(smoothHullFeather, 0.70f, 1.0f);
                }
                // Store rendered height so slope shading and storm foam vanish cleanly at docks and the grid border.
                waveOffset[vi][vj] = shapedH;
                float openWaterY = Mth.lerp(edgeFade * combinedTaper, PINNED_WATER_Y, (float) WaveSurface.MEAN_WATER_Y) + shapedH;

                vertFinalY[vi][vj] = openWaterY;
            }
        }

        // Texture sprite for animated native water - safe normalized interpolation with 1.5% margin
        // to eliminate texture-atlas edge bleeding
        TextureAtlasSprite waterSprite = mc.getTextureAtlas(InventoryMenu.BLOCK_ATLAS)
                .apply(ResourceLocation.withDefaultNamespace("block/water_still"));
        float rawU0 = waterSprite.getU0();
        float rawU1 = waterSprite.getU1();
        float rawV0 = waterSprite.getV0();
        float rawV1 = waterSprite.getV1();
        float uMargin = (rawU1 - rawU0) * 0.015f;
        float vMargin = (rawV1 - rawV0) * 0.015f;
        float u0 = rawU0 + uMargin;
        float u1 = rawU1 - uMargin;
        float v0 = rawV0 + vMargin;
        float v1 = rawV1 - vMargin;

        // Texture sprite for surf foam overlay - sample pure white from snow sprite so foam is 100% white
        TextureAtlasSprite snowSprite = mc.getTextureAtlas(InventoryMenu.BLOCK_ATLAS)
                .apply(ResourceLocation.withDefaultNamespace("block/snow"));
        float foamUMid = (snowSprite.getU0() + snowSprite.getU1()) * 0.5f;
        float foamVMid = (snowSprite.getV0() + snowSprite.getV1()) * 0.5f;

        PoseStack poseStack = event.getPoseStack();
        poseStack.pushPose();
        ShaderInstance translucentShader = GameRenderer.getRendertypeTranslucentShader();
        if (translucentShader == null) {
            poseStack.popPose();
            return;
        }
        try {
            Matrix4f matrix = poseStack.last().pose();

        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        // Above the local wave surface, cull backfaces so tall crests never double up into hollow domes;
        // inside or beneath a wave crest, disable culling so the wave surface overhead remains visible.
        double camWaveY = WaveSurface.MEAN_WATER_Y
                + WaveSurface.offset(level, camPos.x, camPos.z, gameTime + (double) partialTick);
        if (camPos.y >= camWaveY + 0.15) {
            RenderSystem.enableCull();
        } else {
            RenderSystem.disableCull();
        }
        RenderSystem.enablePolygonOffset();
        RenderSystem.polygonOffset(-1.5F, -8.0F);
        RenderSystem.setShader(GameRenderer::getRendertypeTranslucentShader);
        RenderSystem.setShaderTexture(0, InventoryMenu.BLOCK_ATLAS);
        mc.gameRenderer.lightTexture().turnOnLightLayer();
        if (translucentShader.CHUNK_OFFSET != null) {
            translucentShader.CHUNK_OFFSET.set(0.0f, 0.0f, 0.0f);
        }

        Tesselator tesselator = Tesselator.getInstance();
        BufferBuilder bufferBuilder = tesselator.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.BLOCK);

        // Directional light vector for wave slope shading
        float lightDirX = (float) windDirX * 0.5f - 0.25f;
        float lightDirY = 0.80f;
        float lightDirZ = (float) windDirZ * 0.5f - 0.25f;
        float lLen = Mth.sqrt(lightDirX * lightDirX + lightDirY * lightDirY + lightDirZ * lightDirZ);
        lightDirX /= lLen;
        lightDirY /= lLen;
        lightDirZ /= lLen;
        final Vector3d maskTmpIn = new Vector3d();
        final Vector3d maskTmpOut = new Vector3d();

        for (int gx = 0; gx < cachedGridDim; gx++) {
            for (int gz = 0; gz < cachedGridDim; gz++) {
                if (!isWaterSurface[gx][gz]) {
                    continue;
                }
                final boolean boundaryCell = anyMaskedHull && isHoldBoundaryCell(maskedByShipHull, gx, gz, cachedGridDim);
                if (maskedByShipHull[gx][gz] && !boundaryCell) {
                    continue; // Strictly deep inside a dry hold
                }

                float h00 = waveOffset[gx][gz];
                float h01 = waveOffset[gx][gz + 1];
                float h11 = waveOffset[gx + 1][gz + 1];
                float h10 = waveOffset[gx + 1][gz];

                double wx0 = startX + gx * CELL_STEP;
                double wx1 = wx0 + CELL_STEP;
                double wz0 = startZ + gz * CELL_STEP;
                double wz1 = wz0 + CELL_STEP;

                boolean int00 = isWorldWaterInterior[gx][gz];
                boolean int01 = isWorldWaterInterior[gx][gz + 1];
                boolean int11 = isWorldWaterInterior[gx + 1][gz + 1];
                boolean int10 = isWorldWaterInterior[gx + 1][gz];

                float y00 = int00 ? vertFinalY[gx][gz] : PINNED_WATER_Y;
                float y01 = int01 ? vertFinalY[gx][gz + 1] : PINNED_WATER_Y;
                float y11 = int11 ? vertFinalY[gx + 1][gz + 1] : PINNED_WATER_Y;
                float y10 = int10 ? vertFinalY[gx + 1][gz] : PINNED_WATER_Y;

                int biomeColor = cachedBiomeColor[gx][gz];
                int br = (biomeColor >> 16) & 0xFF;
                int bg = (biomeColor >> 8) & 0xFF;
                int bb = biomeColor & 0xFF;

                // 1. Base Ocean Surface Quad (native vanilla lightmap + fog + texture alpha via rendertype_translucent)
                int c00 = computeBaseWaterColor(int00, h00, br, bg, bb,
                        lightDirX, lightDirY, lightDirZ, stormIntensity,
                        gx, gz, waveOffset, vertLight[gx][gz], clientSkyBrightness);
                int c01 = computeBaseWaterColor(int01, h01, br, bg, bb,
                        lightDirX, lightDirY, lightDirZ, stormIntensity,
                        gx, gz + 1, waveOffset, vertLight[gx][gz + 1], clientSkyBrightness);
                int c11 = computeBaseWaterColor(int11, h11, br, bg, bb,
                        lightDirX, lightDirY, lightDirZ, stormIntensity,
                        gx + 1, gz + 1, waveOffset, vertLight[gx + 1][gz + 1], clientSkyBrightness);
                int c10 = computeBaseWaterColor(int10, h10, br, bg, bb,
                        lightDirX, lightDirY, lightDirZ, stormIntensity,
                        gx + 1, gz, waveOffset, vertLight[gx + 1][gz], clientSkyBrightness);
                int pl00 = vertPackedLight[gx][gz];
                int pl01 = vertPackedLight[gx][gz + 1];
                int pl11 = vertPackedLight[gx + 1][gz + 1];
                int pl10 = vertPackedLight[gx + 1][gz];

                int a00 = (c00 >> 24) & 0xFF, r00 = (c00 >> 16) & 0xFF, g00 = (c00 >> 8) & 0xFF, b00 = c00 & 0xFF;
                int a01 = (c01 >> 24) & 0xFF, r01 = (c01 >> 16) & 0xFF, g01 = (c01 >> 8) & 0xFF, b01 = c01 & 0xFF;
                int a11 = (c11 >> 24) & 0xFF, r11 = (c11 >> 16) & 0xFF, g11 = (c11 >> 8) & 0xFF, b11 = c11 & 0xFF;
                int a10 = (c10 >> 24) & 0xFF, r10 = (c10 >> 16) & 0xFF, g10 = (c10 >> 8) & 0xFF, b10 = c10 & 0xFF;

                if (!boundaryCell) {
                    bufferBuilder
                            .addVertex(matrix, (float) (wx0 - camPos.x), (float) (y00 - camPos.y), (float) (wz0 - camPos.z))
                            .setColor(r00, g00, b00, a00).setUv(u0, v0).setLight(pl00).setNormal(0.0f, 1.0f, 0.0f);
                    bufferBuilder
                            .addVertex(matrix, (float) (wx0 - camPos.x), (float) (y01 - camPos.y), (float) (wz1 - camPos.z))
                            .setColor(r01, g01, b01, a01).setUv(u0, v1).setLight(pl01).setNormal(0.0f, 1.0f, 0.0f);
                    bufferBuilder
                            .addVertex(matrix, (float) (wx1 - camPos.x), (float) (y11 - camPos.y), (float) (wz1 - camPos.z))
                            .setColor(r11, g11, b11, a11).setUv(u1, v1).setLight(pl11).setNormal(0.0f, 1.0f, 0.0f);
                    bufferBuilder
                            .addVertex(matrix, (float) (wx1 - camPos.x), (float) (y10 - camPos.y), (float) (wz0 - camPos.z))
                            .setColor(r10, g10, b10, a10).setUv(u1, v0).setLight(pl10).setNormal(0.0f, 1.0f, 0.0f);
                } else {
                    // 4x4 (0.25-block) sub-cell clipping in ship-local coordinates: terminates waves inside the solid
                    // hull wall thickness at any ship yaw/offset, preventing both interior wave bleed and exterior pockets.
                    final boolean[][] subCulled = SCRATCH_SUB_CULLED;
                    for (int sx = -1; sx <= 4; sx++) {
                        final float fx = Mth.clamp((sx + 0.5f) * 0.25f, 0.0f, 1.0f);
                        for (int sz = -1; sz <= 4; sz++) {
                            final float fz = Mth.clamp((sz + 0.5f) * 0.25f, 0.0f, 1.0f);
                            final double cx = wx0 + (sx + 0.5) * 0.25;
                            final double cz = wz0 + (sz + 0.5) * 0.25;
                            final double cy = bilerp(y00, y10, y01, y11, fx, fz);
                            subCulled[sx + 1][sz + 1] = isWorldPointMaskedByHold(cx, cy, cz, maskTmpIn, maskTmpOut);
                        }
                    }
                    final float skirtBot = PINNED_WATER_Y - 0.05f;
                    for (int sx = 0; sx < 4; sx++) {
                        final float fx0 = sx * 0.25f, fx1 = (sx + 1) * 0.25f;
                        final float su0 = Mth.lerp(fx0, u0, u1), su1 = Mth.lerp(fx1, u0, u1);
                        final double swx0 = wx0 + fx0, swx1 = wx0 + fx1;
                        for (int sz = 0; sz < 4; sz++) {
                            if (subCulled[sx + 1][sz + 1]) {
                                continue;
                            }
                            final float fz0 = sz * 0.25f, fz1 = (sz + 1) * 0.25f;
                            final float sv0 = Mth.lerp(fz0, v0, v1), sv1 = Mth.lerp(fz1, v0, v1);
                            final double swz0 = wz0 + fz0, swz1 = wz0 + fz1;
                            final float sy00 = bilerp(y00, y10, y01, y11, fx0, fz0);
                            final float sy01 = bilerp(y00, y10, y01, y11, fx0, fz1);
                            final float sy11 = bilerp(y00, y10, y01, y11, fx1, fz1);
                            final float sy10 = bilerp(y00, y10, y01, y11, fx1, fz0);
                            final int sc00 = bilerpColor(c00, c10, c01, c11, fx0, fz0);
                            final int sc01 = bilerpColor(c00, c10, c01, c11, fx0, fz1);
                            final int sc11 = bilerpColor(c00, c10, c01, c11, fx1, fz1);
                            final int sc10 = bilerpColor(c00, c10, c01, c11, fx1, fz0);
                            bufferBuilder.addVertex(matrix, (float) (swx0 - camPos.x), (float) (sy00 - camPos.y), (float) (swz0 - camPos.z))
                                    .setColor((sc00 >> 16) & 0xFF, (sc00 >> 8) & 0xFF, sc00 & 0xFF, (sc00 >>> 24) & 0xFF).setUv(su0, sv0).setLight(pl00).setNormal(0.0f, 1.0f, 0.0f);
                            bufferBuilder.addVertex(matrix, (float) (swx0 - camPos.x), (float) (sy01 - camPos.y), (float) (swz1 - camPos.z))
                                    .setColor((sc01 >> 16) & 0xFF, (sc01 >> 8) & 0xFF, sc01 & 0xFF, (sc01 >>> 24) & 0xFF).setUv(su0, sv1).setLight(pl01).setNormal(0.0f, 1.0f, 0.0f);
                            bufferBuilder.addVertex(matrix, (float) (swx1 - camPos.x), (float) (sy11 - camPos.y), (float) (swz1 - camPos.z))
                                    .setColor((sc11 >> 16) & 0xFF, (sc11 >> 8) & 0xFF, sc11 & 0xFF, (sc11 >>> 24) & 0xFF).setUv(su1, sv1).setLight(pl11).setNormal(0.0f, 1.0f, 0.0f);
                            bufferBuilder.addVertex(matrix, (float) (swx1 - camPos.x), (float) (sy10 - camPos.y), (float) (swz0 - camPos.z))
                                    .setColor((sc10 >> 16) & 0xFF, (sc10 >> 8) & 0xFF, sc10 & 0xFF, (sc10 >>> 24) & 0xFF).setUv(su1, sv0).setLight(pl10).setNormal(0.0f, 1.0f, 0.0f);

                            if (subCulled[sx][sz + 1] && Math.max(sy00, sy01) > PINNED_WATER_Y + 0.01f) {
                                emitWaveSkirt(bufferBuilder, matrix, camPos, swx0, sy01, swz1, sc01, pl01, swx0, sy00, swz0, sc00, pl00, skirtBot, su0, su1, sv0, sv1);
                            }
                            if (subCulled[sx + 2][sz + 1] && Math.max(sy10, sy11) > PINNED_WATER_Y + 0.01f) {
                                emitWaveSkirt(bufferBuilder, matrix, camPos, swx1, sy10, swz0, sc10, pl10, swx1, sy11, swz1, sc11, pl11, skirtBot, su0, su1, sv0, sv1);
                            }
                            if (subCulled[sx + 1][sz] && Math.max(sy00, sy10) > PINNED_WATER_Y + 0.01f) {
                                emitWaveSkirt(bufferBuilder, matrix, camPos, swx0, sy00, swz0, sc00, pl00, swx1, sy10, swz0, sc10, pl10, skirtBot, su0, su1, sv0, sv1);
                            }
                            if (subCulled[sx + 1][sz + 2] && Math.max(sy01, sy11) > PINNED_WATER_Y + 0.01f) {
                                emitWaveSkirt(bufferBuilder, matrix, camPos, swx1, sy11, swz1, sc11, pl11, swx0, sy01, swz1, sc01, pl01, skirtBot, su0, su1, sv0, sv1);
                            }
                        }
                    }
                }

                // 2. Detached High-Contrast Beach Surf Ribbon Overlay
                float sd00 = vertShoreDist[gx][gz];
                float sd01 = vertShoreDist[gx][gz + 1];
                float sd11 = vertShoreDist[gx + 1][gz + 1];
                float sd10 = vertShoreDist[gx + 1][gz];

                if (isShallowWater[gx][gz] && (sd00 <= 4.0f || sd01 <= 4.0f || sd11 <= 4.0f || sd10 <= 4.0f)) {
                    int surfEdge = Math.min(Math.min(gx, cachedGridDim - 1 - gx), Math.min(gz, cachedGridDim - 1 - gz));
                    float distFade = Mth.clamp(surfEdge / 12.0f, 0.0f, 1.0f);
                    if (distFade > 0.02f) {
                        for (int sx = 0; sx < 2; sx++) {
                            float fx0 = sx * 0.5f;
                            float fx1 = (sx + 1) * 0.5f;
                            for (int sz = 0; sz < 2; sz++) {
                                float fz0 = sz * 0.5f;
                                float fz1 = (sz + 1) * 0.5f;

                                float f00 = evalSubVertexFoam(wx0, wz0, fx0, fz0, sd00, sd10, sd01, sd11, renderTime);
                                float f01 = evalSubVertexFoam(wx0, wz0, fx0, fz1, sd00, sd10, sd01, sd11, renderTime);
                                float f11 = evalSubVertexFoam(wx0, wz0, fx1, fz1, sd00, sd10, sd01, sd11, renderTime);
                                float f10 = evalSubVertexFoam(wx0, wz0, fx1, fz0, sd00, sd10, sd01, sd11, renderTime);

                                if (f00 <= 0.02f && f01 <= 0.02f && f11 <= 0.02f && f10 <= 0.02f) {
                                    continue;
                                }

                                if (boundaryCell && isWorldPointMaskedByHold(
                                        wx0 + fx0 + 0.25, bilerp(y00, y10, y01, y11, fx0 + 0.25f, fz0 + 0.25f),
                                        wz0 + fz0 + 0.25, maskTmpIn, maskTmpOut)) {
                                    continue;
                                }

                                float sy00 = bilerp(y00, y10, y01, y11, fx0, fz0) + 0.022f;
                                float sy01 = bilerp(y00, y10, y01, y11, fx0, fz1) + 0.022f;
                                float sy11 = bilerp(y00, y10, y01, y11, fx1, fz1) + 0.022f;
                                float sy10 = bilerp(y00, y10, y01, y11, fx1, fz0) + 0.022f;

                                double swx0 = wx0 + fx0;
                                double swx1 = wx0 + fx1;
                                double swz0 = wz0 + fz0;
                                double swz1 = wz0 + fz1;

                                int fa00 = Mth.clamp((int) (Mth.clamp((f00 - 0.12f) / 0.65f, 0.0f, 1.0f) * 225.0f * distFade), 0, 255);
                                int fa01 = Mth.clamp((int) (Mth.clamp((f01 - 0.12f) / 0.65f, 0.0f, 1.0f) * 225.0f * distFade), 0, 255);
                                int fa11 = Mth.clamp((int) (Mth.clamp((f11 - 0.12f) / 0.65f, 0.0f, 1.0f) * 225.0f * distFade), 0, 255);
                                int fa10 = Mth.clamp((int) (Mth.clamp((f10 - 0.12f) / 0.65f, 0.0f, 1.0f) * 225.0f * distFade), 0, 255);

                                bufferBuilder
                                        .addVertex(matrix, (float) (swx0 - camPos.x), (float) (sy00 - camPos.y),
                                                (float) (swz0 - camPos.z))
                                        .setColor(248, 252, 255, fa00).setUv(foamUMid, foamVMid).setLight(pl00).setNormal(0.0f, 1.0f, 0.0f);
                                bufferBuilder
                                        .addVertex(matrix, (float) (swx0 - camPos.x), (float) (sy01 - camPos.y),
                                                (float) (swz1 - camPos.z))
                                        .setColor(248, 252, 255, fa01).setUv(foamUMid, foamVMid).setLight(pl01).setNormal(0.0f, 1.0f, 0.0f);
                                bufferBuilder
                                        .addVertex(matrix, (float) (swx1 - camPos.x), (float) (sy11 - camPos.y),
                                                (float) (swz1 - camPos.z))
                                        .setColor(248, 252, 255, fa11).setUv(foamUMid, foamVMid).setLight(pl11).setNormal(0.0f, 1.0f, 0.0f);
                                bufferBuilder
                                        .addVertex(matrix, (float) (swx1 - camPos.x), (float) (sy10 - camPos.y),
                                                (float) (swz0 - camPos.z))
                                        .setColor(248, 252, 255, fa10).setUv(foamUMid, foamVMid).setLight(pl10).setNormal(0.0f, 1.0f, 0.0f);
                            }
                        }
                    }
                }
            }
        }

            MeshData meshData = bufferBuilder.build();
            if (meshData != null) {
                BufferUploader.drawWithShader(meshData);
            }
        } finally {
            mc.gameRenderer.lightTexture().turnOffLightLayer();
            RenderSystem.polygonOffset(0.0F, 0.0F);
            RenderSystem.disablePolygonOffset();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.depthMask(true);
            RenderSystem.depthFunc(org.lwjgl.opengl.GL11.GL_LEQUAL);
            RenderSystem.enableCull();
            RenderSystem.disableBlend();
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            poseStack.popPose();
        }
    }

    private static float bilerp(float v00, float v10, float v01, float v11, float tx, float tz) {
        float vx0 = Mth.lerp(tx, v00, v10);
        float vx1 = Mth.lerp(tx, v01, v11);
        return Mth.lerp(tz, vx0, vx1);
    }

    private static float evalSubVertexFoam(double wx0, double wz0, float tx, float tz,
            float sd00, float sd10, float sd01, float sd11,
            double renderTime) {
        float sDist = bilerp(sd00, sd10, sd01, sd11, tx, tz);
        return evaluateBeachSurfRibbon(wx0 + tx, wz0 + tz, sDist, renderTime);
    }


    private static int computeBaseWaterColor(boolean isInterior, float h,
            int br, int bg, int bb,
            float lightDirX, float lightDirY, float lightDirZ,
            double stormIntensity,
            int vi, int vj, float[][] waveOffset,
            float lightFactor,
            float skyDarken) {
        // Full vertex alpha (255): water_still.png supplies vanilla's exact translucency and the lightmap handles lighting.
        if (!isInterior) {
            return (0xFF << 24) | ((br & 0xFF) << 16) | ((bg & 0xFF) << 8) | (bb & 0xFF);
        }

        // Compute local slope normal
        // FIX (Audit 106): Use (cachedGridDim + 1) - 1 = cachedGridDim as the max
        // vertex index for slope normal sampling. waveOffset is [vertDim][vertDim]
        // where vertDim = cachedGridDim + 1, so the last valid index is cachedGridDim.
        int prevI = Math.max(0, vi - 1);
        int nextI = Math.min(cachedGridDim, vi + 1);
        int prevJ = Math.max(0, vj - 1);
        int nextJ = Math.min(cachedGridDim, vj + 1);

        float dh_dx = (waveOffset[nextI][vj] - waveOffset[prevI][vj]) / ((float) (nextI - prevI) * CELL_STEP);
        float dh_dz = (waveOffset[vi][nextJ] - waveOffset[vi][prevJ]) / ((float) (nextJ - prevJ) * CELL_STEP);
        float normLen = Mth.sqrt(dh_dx * dh_dx + 1.0f + dh_dz * dh_dz);
        float nx = -dh_dx / normLen;
        float ny = 1.0f / normLen;
        float nz = -dh_dz / normLen;

        float dot = nx * lightDirX + ny * lightDirY + nz * lightDirZ;
        // Center slope shading around flat-water normal (dot == lightDirY -> 1.0f) so flat border/harbor water matches vanilla 1:1.
        float lightRatio = Mth.clamp(lightFactor * 1.5f, 0.0f, 1.0f);
        float rawSlope = Mth.clamp(1.0f + 0.55f * (dot - lightDirY), 0.75f, 1.18f);
        float slopeFactor = Mth.lerp(lightRatio, 1.0f, rawSlope);

        // At night (skyDarken < 0.5f), reduce slopeFactor contrast to 1.0f (flat shading matching vanilla water)
        if (skyDarken < 0.5f) {
            float contrast = Mth.clamp((skyDarken - 0.20f) / 0.30f, 0.0f, 1.0f);
            slopeFactor = Mth.lerp(contrast, 1.0f, slopeFactor);
        }

        int r = (int) Mth.clamp(br * slopeFactor, 0, 255);
        int g = (int) Mth.clamp(bg * slopeFactor, 0, 255);
        int b = (int) Mth.clamp(bb * slopeFactor, 0, 255);

        // Steep storm peak foam (only during active storms: stormIntensity > 0.5)
        if (stormIntensity > 0.5 && h > 0.36f) {
            float stormFoam = Mth.clamp((h - 0.36f) / 0.32f, 0.0f, 1.0f) * (float) ((stormIntensity - 0.5) / 0.5);
            r = (int) Mth.lerp(stormFoam, r, 230);
            g = (int) Mth.lerp(stormFoam, g, 245);
            b = (int) Mth.lerp(stormFoam, b, 255);
        }

        return (0xFF << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.isPaused() || mc.level == null || mc.player == null) {
            return;
        }

        Level level = mc.level;
        if (level.dimension() != Level.OVERWORLD) {
            return;
        }

        Vec3 playerPos = mc.player.position();
        if (playerPos.y < 45.0 || playerPos.y > 95.0) {
            return;
        }

        long gameTime = level.getGameTime();
        double timeSeconds = gameTime * 0.05;

        GerstnerWaveEngine.DimensionWaveState waveState = GerstnerWaveEngine.getDimensionState(level);
        // Integrated server (single-player / LAN host): the server tick already advances this shared static state.
        // Remote client: advance it here, replaying ticks since the last server snapshot.
        if (mc.getSingleplayerServer() == null) {
            waveState.update(level, gameTime);
        }

        double stormIntensity = waveState.smoothedStormIntensity;
        if (stormIntensity < 0.10 || GerstnerWaveEngine.getActiveWaveScale(stormIntensity) < 1.0e-4) {
            return;
        }

        double windDirX = waveState.smoothedWindDirX;
        double windDirZ = waveState.smoothedWindDirZ;
        RandomSource random = level.random;

        int gridStartX = cachedRadius > 0 ? (cachedCenterX - cachedSteps * CELL_STEP) : 0;
        int gridStartZ = cachedRadius > 0 ? (cachedCenterZ - cachedSteps * CELL_STEP) : 0;

        // --- Zone A & B: Shoreline Breaking Surf & Open-Ocean Whitecap Particles ---
        int sampleCount = stormIntensity > 0.5 ? 32 : 18;
        for (int i = 0; i < sampleCount; i++) {
            double angle = random.nextDouble() * (2.0 * Math.PI);
            double radius = 3.0 + random.nextDouble() * 38.0;
            double sampleX = playerPos.x + Math.cos(angle) * radius;
            double sampleZ = playerPos.z + Math.sin(angle) * radius;

            BlockPos probePos = BlockPos.containing(sampleX, 62, sampleZ);
            if (!level.hasChunkAt(probePos) || !level.getFluidState(probePos).is(FluidTags.WATER)) {
                continue;
            }

            int gx = Mth.floor(sampleX - gridStartX);
            int gz = Mth.floor(sampleZ - gridStartZ);

            float sDist = 99.0f;
            boolean shallowShoal = false;
            if (cachedGridDim > 0 && gx >= 0 && gx < cachedGridDim && gz >= 0 && gz < cachedGridDim
                    && isWaterSurface[gx][gz]) {
                sDist = cachedShoreDist[gx][gz];
                shallowShoal = isShallowWater[gx][gz];
            }

            // Zone A: Natural Beach Surf Particles (strictly on active crescent surf
            // ribbons, never around docks!)
            if (shallowShoal && sDist >= 0.8f && sDist <= 4.0f) {
                float surfStrength = evaluateBeachSurfRibbon(sampleX, sampleZ, sDist, timeSeconds);
                if (surfStrength > 0.65f && random.nextFloat() < 0.35f) {
                    int prevGX = Math.max(0, gx - 1);
                    int nextGX = Math.min(cachedGridDim - 1, gx + 1);
                    int prevGZ = Math.max(0, gz - 1);
                    int nextGZ = Math.min(cachedGridDim - 1, gz + 1);
                    double dDist_dx = cachedShoreDist[nextGX][gz] - cachedShoreDist[prevGX][gz];
                    double dDist_dz = cachedShoreDist[gx][nextGZ] - cachedShoreDist[gx][prevGZ];
                    double shoreDirX = -dDist_dx;
                    double shoreDirZ = -dDist_dz;
                    double dirLen = Math.sqrt(shoreDirX * shoreDirX + shoreDirZ * shoreDirZ);
                    if (dirLen > 1.0e-4) {
                        shoreDirX /= dirLen;
                        shoreDirZ /= dirLen;
                    } else {
                        shoreDirX = windDirX;
                        shoreDirZ = windDirZ;
                    }

                    double surfWave = WaveSurface.offset(level, sampleX, sampleZ, gameTime);
                    double crestY = WaveSurface.MEAN_WATER_Y + surfWave + 0.05;

                    double vx = shoreDirX * 0.05 + (random.nextDouble() - 0.5) * 0.02;
                    double vy = 0.02 + random.nextDouble() * 0.03;
                    double vz = shoreDirZ * 0.05 + (random.nextDouble() - 0.5) * 0.02;

                    level.addParticle(ParticleTypes.SPLASH, sampleX, crestY, sampleZ, vx, vy, vz);

                    if (random.nextFloat() < 0.30f) {
                        level.addParticle(ParticleTypes.BUBBLE_POP, sampleX, crestY + 0.01, sampleZ,
                                vx * 0.4, 0.01, vz * 0.4);
                    }
                    continue;
                }
            }

            // Zone B: Open-Ocean Whitecap Crest Particles (skip docks, enclosed ship holds, and flat sheltered water)
            if (cachedGridDim > 0 && gx >= 0 && gx < cachedGridDim && gz >= 0 && gz < cachedGridDim
                    && !isWaterSurface[gx][gz]) {
                continue;
            }
            if (HoldRegistry.anyActive(level)
                    && HoldRegistry.isOverDryHold(level, new Vec3(sampleX, WaveSurface.MEAN_WATER_Y, sampleZ))) {
                continue;
            }
            double waveOffset = WaveSurface.offset(level, sampleX, sampleZ, gameTime);
            double peakThreshold = stormIntensity > 0.5 ? 0.45 : 0.32;

            if (waveOffset > peakThreshold) {
                double crestY = WaveSurface.MEAN_WATER_Y + waveOffset;
                double driftSpeed = 0.06 + stormIntensity * 0.12;
                double vx = windDirX * driftSpeed + (random.nextDouble() - 0.5) * 0.05;
                double vy = 0.04 + random.nextDouble() * 0.05;
                double vz = windDirZ * driftSpeed + (random.nextDouble() - 0.5) * 0.05;

                level.addParticle(ParticleTypes.SPLASH, sampleX, crestY, sampleZ, vx, vy, vz);

                if (random.nextFloat() < 0.35f) {
                    level.addParticle(ParticleTypes.BUBBLE_POP, sampleX, crestY + 0.02, sampleZ,
                            vx * 0.5, 0.02, vz * 0.5);
                }

                if (stormIntensity > 0.5 && random.nextFloat() < 0.20f) {
                    level.addParticle(ParticleTypes.CLOUD, sampleX, crestY + 0.1, sampleZ,
                            windDirX * 0.20, 0.06, windDirZ * 0.20);
                }
            }
        }

        // --- Zone C: Ship Hull & Bow Wave Spray around moving ships or in wave crests
        // ---
        SubLevelContainer container = SubLevelContainer.getContainer(level);
        if (!(container instanceof ClientSubLevelContainer clientContainer)) {
            return;
        }

        lastShipPos.keySet().removeIf(subLevel -> !clientContainer.getAllSubLevels().contains(subLevel));

        for (ClientSubLevel subLevel : clientContainer.getAllSubLevels()) {
            var bounds = subLevel.boundingBox();
            if (bounds == null) {
                continue;
            }

            double distSq = playerPos.distanceToSqr(
                    (bounds.minX() + bounds.maxX()) * 0.5,
                    (bounds.minY() + bounds.maxY()) * 0.5,
                    (bounds.minZ() + bounds.maxZ()) * 0.5);
            if (distSq > 64.0 * 64.0) {
                continue;
            }

            Pose3dc pose = subLevel.logicalPose();
            Vector3dc shipPos = pose.position();
            Quaterniondc orientation = pose.orientation();

            Vector3d currentPos = new Vector3d(shipPos.x(), shipPos.y(), shipPos.z());
            Vector3d prevPos = lastShipPos.put(subLevel, currentPos);
            double speed = prevPos != null ? prevPos.distance(currentPos) : 0.0;

            Vector3d forwardWorld;
            if (prevPos != null && speed > 0.04) {
                forwardWorld = new Vector3d(currentPos.x - prevPos.x, 0.0, currentPos.z - prevPos.z);
                if (forwardWorld.lengthSquared() < 1.0e-6) {
                    forwardWorld = new Vector3d(0.0, 0.0, -1.0).rotate(orientation);
                    forwardWorld.y = 0.0;
                }
            } else {
                forwardWorld = new Vector3d(0.0, 0.0, -1.0).rotate(orientation);
                forwardWorld.y = 0.0;
            }
            if (forwardWorld.lengthSquared() < 1.0e-4) {
                continue;
            }
            forwardWorld.normalize();

            Vector3d starboardWorld = new Vector3d(forwardWorld).cross(0.0, 1.0, 0.0).normalize();

            LevelPlot plot = subLevel.getPlot();
            BoundingBox3ic plotBox = plot != null ? plot.getBoundingBox() : null;
            double hullLength = plotBox != null ? (plotBox.maxX() - plotBox.minX() + 1) : (bounds.maxX() - bounds.minX());
            double hullBeam = plotBox != null ? (plotBox.maxZ() - plotBox.minZ() + 1) : (bounds.maxZ() - bounds.minZ());
            double halfLength = Math.max(hullLength, hullBeam) * 0.45;
            double halfBeam = Math.min(hullLength, hullBeam) * 0.35;

            Vector3d bowPos = new Vector3d(shipPos.x(), SEA_LEVEL_WATER_SURFACE, shipPos.z())
                    .add(new Vector3d(forwardWorld).mul(halfLength));

            // Skip bow spray for beached ships on dry land.
            if (!WaveSurface.isWaveColumn(level, Mth.floor(bowPos.x), Mth.floor(bowPos.z))) {
                continue;
            }
            double bowWaveOffset = WaveSurface.offset(level, bowPos.x, bowPos.z, gameTime);

            boolean isMoving = speed > 0.05;
            boolean hasWaveAgainstHull = bowWaveOffset > 0.15;

            if (isMoving || hasWaveAgainstHull) {
                double sprayY = SEA_LEVEL_WATER_SURFACE + Math.max(0.0, bowWaveOffset);
                double spraySpeed = Math.max(speed * 0.8, 0.08);

                for (int s = -1; s <= 1; s += 2) {
                    Vector3d shoulder = new Vector3d(bowPos)
                            .add(new Vector3d(starboardWorld).mul(s * halfBeam * 0.6))
                            .sub(new Vector3d(forwardWorld).mul(1.5));

                    double sprayVx = s * starboardWorld.x * spraySpeed + forwardWorld.x * (speed * 0.5)
                            + (random.nextDouble() - 0.5) * 0.04;
                    double sprayVy = 0.06 + Math.min(0.12, speed * 0.20) + random.nextDouble() * 0.08;
                    double sprayVz = s * starboardWorld.z * spraySpeed + forwardWorld.z * (speed * 0.5)
                            + (random.nextDouble() - 0.5) * 0.04;

                    level.addParticle(ParticleTypes.SPLASH, shoulder.x, sprayY, shoulder.z,
                            sprayVx, sprayVy, sprayVz);

                    if (random.nextFloat() < 0.35f) {
                        level.addParticle(ParticleTypes.BUBBLE_POP, shoulder.x, sprayY + 0.02, shoulder.z,
                                sprayVx * 0.5, 0.02, sprayVz * 0.5);
                    }

                    if ((isMoving && speed > 0.15) || stormIntensity > 0.5) {
                        if (random.nextFloat() < 0.20f) {
                            level.addParticle(ParticleTypes.CLOUD, shoulder.x, sprayY + 0.05, shoulder.z,
                                    sprayVx * 0.8, sprayVy * 0.5, sprayVz * 0.8);
                        }
                    }
                }
            }
        }
    }

    private static void emitWaveSkirt(BufferBuilder buffer, Matrix4f matrix, Vec3 cam,
                                      double x0, float y0, double z0, int c0, int l0,
                                      double x1, float y1, double z1, int c1, int l1,
                                      float botY, float u0, float u1, float v0, float v1) {
        int a0 = (c0 >> 24) & 0xFF, r0 = (c0 >> 16) & 0xFF, g0 = (c0 >> 8) & 0xFF, b0 = c0 & 0xFF;
        int a1 = (c1 >> 24) & 0xFF, r1 = (c1 >> 16) & 0xFF, g1 = (c1 >> 8) & 0xFF, b1 = c1 & 0xFF;
        float rx0 = (float) (x0 - cam.x), rz0 = (float) (z0 - cam.z);
        float rx1 = (float) (x1 - cam.x), rz1 = (float) (z1 - cam.z);
        float ry0 = (float) (y0 - cam.y), ry1 = (float) (y1 - cam.y);
        float rBot = (float) (botY - cam.y);
        buffer.addVertex(matrix, rx0, ry0, rz0).setColor(r0, g0, b0, a0).setUv(u0, v0).setLight(l0).setNormal(0.0f, 1.0f, 0.0f);
        buffer.addVertex(matrix, rx1, ry1, rz1).setColor(r1, g1, b1, a1).setUv(u1, v0).setLight(l1).setNormal(0.0f, 1.0f, 0.0f);
        buffer.addVertex(matrix, rx1, rBot, rz1).setColor(r1, g1, b1, a1).setUv(u1, v1).setLight(l1).setNormal(0.0f, 1.0f, 0.0f);
        buffer.addVertex(matrix, rx0, rBot, rz0).setColor(r0, g0, b0, a0).setUv(u0, v1).setLight(l0).setNormal(0.0f, 1.0f, 0.0f);
    }

    /**
     * Writes a depth-only sheet at {@link #VANILLA_WATER_CULL_Y} right before vanilla's translucent pass
     * ({@code AFTER_BLOCK_ENTITIES}) over open-sea wave cells. Vanilla's flat 62.8889 water surface fails the depth
     * test and is replaced 1:1 by the single Gerstner wave surface, while ship holds stay untouched for Sable occlusion.
     */
    private static void renderVanillaWaterCuller(Matrix4f viewPose, Vec3 camPos, float partialTick) {
        // Above water only: from underwater looking up, a depth barrier at 62.8845 would sit in front of the
        // Gerstner wave mesh (62.905..65.0) and depth-cull the entire wave surface overhead.
        if (camPos.y < VANILLA_WATER_CULL_Y + 0.005 || camPos.y > 115.0) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.level.dimension() != Level.OVERWORLD) {
            return;
        }
        final double storm = GerstnerWaveEngine.getDimensionState(mc.level).smoothedStormIntensity;
        if (storm < 0.04 || GerstnerWaveEngine.getActiveWaveScale(storm) < 1.0e-4) {
            return;
        }
        // Keep ACTIVE_HOLDS fresh even when holdDepthPlaneMode == OFF.
        final List<RenderHold> holds = refreshActiveHolds(mc.level, camPos, partialTick);
        updateWaterCache(mc.level, camPos.x, camPos.z, mc.level.getGameTime());
        if (cachedRadius <= 0 || cachedGridDim <= 0) {
            return;
        }
        final int startX = cachedCenterX - (cachedSteps * CELL_STEP);
        final int startZ = cachedCenterZ - (cachedSteps * CELL_STEP);
        final boolean hasHolds = !holds.isEmpty();
        final Vector3d tmpIn = new Vector3d();
        final Vector3d tmpOut = new Vector3d();
        final float y = (float) (VANILLA_WATER_CULL_Y - camPos.y);

        final BufferBuilder buffer = Tesselator.getInstance()
                .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        MeshData mesh = null;
        try {
            for (int gx = 0; gx < cachedGridDim; gx++) {
                final double wx0 = startX + gx * CELL_STEP;
                final double wx1 = wx0 + CELL_STEP;
                int gz = 0;
                while (gz < cachedGridDim) {
                    if (!isWaterSurface[gx][gz]) {
                        gz++;
                        continue;
                    }
                    final double wz0 = startZ + gz * CELL_STEP;
                    final double wz1 = wz0 + CELL_STEP;
                    if (hasHolds && isCellNearAnyHold(holds, wx0, wx1, wz0, wz1)) {
                        for (int sx = 0; sx < 4; sx++) {
                            final double swx0 = wx0 + sx * 0.25, swx1 = swx0 + 0.25;
                            for (int sz = 0; sz < 4; sz++) {
                                final double swz0 = wz0 + sz * 0.25, swz1 = swz0 + 0.25;
                                if (isWorldPointMaskedByHold(swx0 + 0.125, PLANE_UPPER_Y, swz0 + 0.125, tmpIn, tmpOut)) {
                                    continue;
                                }
                                addDepthVertex(buffer, viewPose, swx0 - camPos.x, y, swz0 - camPos.z);
                                addDepthVertex(buffer, viewPose, swx0 - camPos.x, y, swz1 - camPos.z);
                                addDepthVertex(buffer, viewPose, swx1 - camPos.x, y, swz1 - camPos.z);
                                addDepthVertex(buffer, viewPose, swx1 - camPos.x, y, swz0 - camPos.z);
                            }
                        }
                        gz++;
                    } else {
                        int runEnd = gz + 1;
                        while (runEnd < cachedGridDim && isWaterSurface[gx][runEnd]) {
                            double rwz = startZ + runEnd * CELL_STEP;
                            if (hasHolds && isCellNearAnyHold(holds, wx0, wx1, rwz, rwz + CELL_STEP)) {
                                break;
                            }
                            runEnd++;
                        }
                        double runWz1 = startZ + runEnd * CELL_STEP;
                        addDepthVertex(buffer, viewPose, wx0 - camPos.x, y, wz0 - camPos.z);
                        addDepthVertex(buffer, viewPose, wx0 - camPos.x, y, runWz1 - camPos.z);
                        addDepthVertex(buffer, viewPose, wx1 - camPos.x, y, runWz1 - camPos.z);
                        addDepthVertex(buffer, viewPose, wx1 - camPos.x, y, wz0 - camPos.z);
                        gz = runEnd;
                    }
                }
            }
        } finally {
            mesh = buffer.build();
        }
        if (mesh == null) {
            return;
        }
        try {
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
            RenderSystem.depthMask(true);
            RenderSystem.colorMask(false, false, false, false);
            RenderSystem.disableCull();
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            RenderSystem.enablePolygonOffset();
            RenderSystem.polygonOffset(-0.5F, -2.0F);
            BufferUploader.drawWithShader(mesh);
        } finally {
            RenderSystem.polygonOffset(0.0F, 0.0F);
            RenderSystem.disablePolygonOffset();
            RenderSystem.enableCull();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.depthMask(true);
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
        }
    }

    private static boolean isCellNearAnyHold(List<RenderHold> holds, double x0, double x1, double z0, double z1) {
        for (int i = 0; i < holds.size(); i++) {
            final RenderHold h = holds.get(i);
            if (x1 >= h.minWX && x0 <= h.maxWX && z1 >= h.minWZ && z0 <= h.maxWZ) {
                return true;
            }
        }
        return false;
    }

    // =========================================================================================
    //  TUNABLES
    // =========================================================================================

    /** Vanilla sea-level water surface is 62 + 8/9 = 62.8889; the barrier sits a hair above it. */
    private static final float PLANE_UPPER_Y = 62.895f;
    /** Barrier for the lower water layer; only emitted over columns whose floor lies below it. */
    private static final float PLANE_LOWER_Y = 61.895f;
    /**
     * Mirror plane just UNDER the vanilla surface. Vanilla draws the water underside too, and for a camera below
     * the waterline inside the hold (eye Y < 62.8889: standing on a low hold floor, crouching) that quad is nearer
     * than PLANE_UPPER_Y and passes the depth test. On: that is a normal situation in a brig. It is only emitted in
     * the last stage (before translucent water) so it cannot hide cutout blocks above the surface.
     */
    private static final boolean OCCLUDE_WATER_UNDERSIDE = true;
    private static final float PLANE_UNDERSIDE_Y = 62.8845f;
    /** Pulls the barrier a few depth steps towards the camera so it cannot z-fight vanilla water at range. */
    private static final boolean USE_POLYGON_OFFSET = true;

    /** Stages the barrier is emitted in. Drop the early ones if entities / chests below the plane vanish. */
    private static final Set<RenderLevelStageEvent.Stage> HOLD_OCCLUSION_STAGES = Set.of(
            RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS,
            RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS,
            RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES);

    // Hull classification, floors, walls and the scan itself live in com.serenesailing.hold.HoldScanner.
    // This class only draws the envelope the shared HoldRegistry applied.

    /** Stage that is the last one before vanilla draws translucent water; the only one the underside plane uses. */
    private static final RenderLevelStageEvent.Stage UNDERSIDE_STAGE = RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES;

    /** Wave array sample position inside a cell: 0.5 = cell centre, 0.0 if the array is vertex-indexed. */
    private static final double WAVE_MASK_SAMPLE_OFFSET = 0.5;
    /**
     * The wave mask hides a whole cell when its CENTRE is inside the footprint, so it is wrong by up to half a cell
     * at the hull outline. Insetting the outline by half a cell makes a hidden cell never leave the hull and an
     * un-hidden cell never reach past the wall (see HoldMaskGeometry). In cell units.
     */
    private static final double WAVE_MASK_OUTLINE_INSET = 0.5;

    private static final int FLAG_UPPER = HoldScanner.FLAG_SEALED;
    private static final int FLAG_LOWER = HoldScanner.FLAG_LOWER;

    // =========================================================================================
    //  STATE (render thread only)
    // =========================================================================================

    @FunctionalInterface
    private interface RunSink {
        /** Parallelogram on the horizontal plane in world X/Z: O, O+U, O+U+V, O+V. */
        void accept(double ox, double oz, double ux, double uz, double vx, double vz);
    }

    /** Affine local(plot) -> world map of one sub-level for this frame, built from four pose transforms. */
    private static final class PoseBasis {
        int bx, by, bz;
        double ox, oy, oz;
        double exX, exY, exZ;
        double eyX, eyY, eyZ;
        double ezX, ezY, ezZ;

        /** @return false if the ship is tilted too far for a horizontal-plane approach to make sense. */
        boolean update(Pose3dc pose, int bx, int by, int bz, Vector3d tmp) {
            this.bx = bx;
            this.by = by;
            this.bz = bz;
            Vector3d p = pose.transformPosition(tmp.set(bx, by, bz));
            ox = p.x;
            oy = p.y;
            oz = p.z;
            p = pose.transformPosition(tmp.set(bx + 1, by, bz));
            exX = p.x - ox;
            exY = p.y - oy;
            exZ = p.z - oz;
            p = pose.transformPosition(tmp.set(bx, by + 1, bz));
            eyX = p.x - ox;
            eyY = p.y - oy;
            eyZ = p.z - oz;
            p = pose.transformPosition(tmp.set(bx, by, bz + 1));
            ezX = p.x - ox;
            ezY = p.y - oy;
            ezZ = p.z - oz;
            final double upLen = Math.sqrt(eyX * eyX + eyY * eyY + eyZ * eyZ);
            return upLen > 1.0e-6 && eyY / upLen >= HoldScanner.MIN_UPRIGHT_COS;
        }

        double worldX(double lx, double ly, double lz) {
            return ox + (lx - bx) * exX + (ly - by) * eyX + (lz - bz) * ezX;
        }

        double worldY(double lx, double ly, double lz) {
            return oy + (lx - bx) * exY + (ly - by) * eyY + (lz - bz) * ezY;
        }

        double worldZ(double lx, double ly, double lz) {
            return oz + (lx - bx) * exZ + (ly - by) * eyZ + (lz - bz) * ezZ;
        }

        /** Local Y at which the column (lx, lz) crosses the given world height. */
        double localY(double worldY, double lx, double lz) {
            return by + (worldY - oy - (lx - bx) * exY - (lz - bz) * ezY) / eyY;
        }
    }

    /** One applied hold for this frame: the shared envelope plus this frame's render-pose basis. */
    private static final class RenderHold {
        final PoseBasis basis = new PoseBasis();
        Pose3dc pose;
        double minWX, maxWX, minWZ, maxWZ;
        HoldScanner.Envelope env;
        boolean sableCovers;
    }

    private static final Map<SubLevel, RenderHold> RENDER_HOLDS = new IdentityHashMap<>();
    private static final List<RenderHold> ACTIVE_HOLDS = new ArrayList<>();
    private static final Vector3d SCRATCH_VEC = new Vector3d();

    // =========================================================================================
    //  PUBLIC ENTRY POINTS
    // =========================================================================================

    public static boolean isHoldOcclusionStage(RenderLevelStageEvent.Stage stage) {
        return HOLD_OCCLUSION_STAGES.contains(stage);
    }

    /** Is this sub-level a registered (applied) sunken hold? */
    public static boolean isSunkenHold(ClientSubLevel subLevel) {
        final HoldScanner.Envelope env = HoldRegistry.activeEnvelope(subLevel);
        return env != null && env.isSunken();
    }

    /** Forget this renderer's per-frame state. Scans live in {@link HoldRegistry}, which resets itself on unload. */
    public static void invalidateHoldEnvelopes() {
        RENDER_HOLDS.clear();
        ACTIVE_HOLDS.clear();
        cachedCenterX = Integer.MIN_VALUE;
        cachedCenterZ = Integer.MIN_VALUE;
        lastCacheUpdateTick = -1L;
    }

    /**
     * Emits the invisible depth-only barrier planes that keep vanilla chunk water out of sunken holds. Sable's own
     * water occlusion does the same job with a shader; these planes are the fallback and, in ALWAYS mode, a second
     * line of defence (see {@code holdDepthPlanes} in the client config).
     *
     * @param viewPose    matrix applied to the camera-relative vertices (same one your other draws use)
     * @param camPos      camera position, world space
     * @param partialTick partial tick handed to {@code ClientSubLevel#renderPose(float)}
     * @param stage       the render stage being drawn; the underside plane is only emitted in {@link #UNDERSIDE_STAGE}
     */
    public static void renderEnclosedHoldDepthOcclusion(Matrix4f viewPose, Vec3 camPos, float partialTick,
                                                        RenderLevelStageEvent.Stage stage) {
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return;
        }
        final SereneSailingClientConfig.HoldDepthPlaneMode mode = SereneSailingClientConfig.getHoldDepthPlaneMode();
        if (mode == SereneSailingClientConfig.HoldDepthPlaneMode.OFF) {
            return;
        }
        final List<RenderHold> holds = refreshActiveHolds(level, camPos, partialTick);
        if (holds.isEmpty()) {
            return;
        }
        final boolean underside = OCCLUDE_WATER_UNDERSIDE && stage == UNDERSIDE_STAGE;

        final BufferBuilder buffer = Tesselator.getInstance()
                .begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        MeshData mesh = null;
        try {
            for (final RenderHold hold : holds) {
                if (mode == SereneSailingClientConfig.HoldDepthPlaneMode.FALLBACK_ONLY && hold.sableCovers) {
                    continue;
                }
                emitPlane(buffer, viewPose, camPos, hold, PLANE_UPPER_Y, FLAG_UPPER);
                emitPlane(buffer, viewPose, camPos, hold, PLANE_LOWER_Y, FLAG_LOWER);
                if (underside) {
                    emitPlane(buffer, viewPose, camPos, hold, PLANE_UNDERSIDE_Y, FLAG_UPPER);
                }
            }
        } finally {
            mesh = buffer.build(); // always finish the shared builder, null when nothing was emitted
        }
        if (mesh == null) {
            return;
        }

        try {
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
            RenderSystem.depthMask(true);
            RenderSystem.colorMask(false, false, false, false);
            RenderSystem.disableCull();
            RenderSystem.setShader(GameRenderer::getPositionColorShader);
            if (USE_POLYGON_OFFSET) {
                RenderSystem.enablePolygonOffset();
                RenderSystem.polygonOffset(-1.0F, -10.0F);
            }
            BufferUploader.drawWithShader(mesh);
        } finally {
            if (USE_POLYGON_OFFSET) {
                RenderSystem.polygonOffset(0.0F, 0.0F);
                RenderSystem.disablePolygonOffset();
            }
            RenderSystem.enableCull();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.depthMask(true);
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
        }
    }

    /**
     * Marks every wave-grid cell inside a sunken hold's envelope so the Gerstner surface is not drawn there either
     * (Sable's shader patch does not cover this mesh, so this mask is always applied). Uses the same runs as the
     * depth barrier and the same envelope as Sable's region, so they can never disagree.
     * Grid cell (gx, gz) is sampled at origin + (index + 0.5) * cellSize (see WAVE_MASK_SAMPLE_OFFSET).
     */
    public static void maskWaveGridByHoldEnvelopes(boolean[][] maskedByShipHull, double gridOriginX,
                                                   double gridOriginZ, double cellSize, Vec3 camPos,
                                                   float partialTick) {
        if (maskedByShipHull == null || maskedByShipHull.length == 0 || cellSize <= 0.0) {
            return;
        }
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return;
        }
        for (final RenderHold hold : refreshActiveHolds(level, camPos, partialTick)) {
            forEachEligibleRun(hold, FLAG_UPPER, PLANE_UPPER_Y, 0.0,
                    (ox, oz, ux, uz, vx, vz) ->
                    rasterizeIntoMask(maskedByShipHull, gridOriginX, gridOriginZ, cellSize, ox, oz, ux, uz, vx, vz));
        }
    }

    // =========================================================================================
    //  ACTIVE HOLDS (read from the shared registry)
    // =========================================================================================

    private static List<RenderHold> refreshActiveHolds(ClientLevel level, Vec3 camPos, float partialTick) {
        ACTIVE_HOLDS.clear();
        final HoldRegistry registry = HoldRegistry.peek(level);
        if (registry == null || !registry.hasActiveHolds()) {
            RENDER_HOLDS.clear();
            return ACTIVE_HOLDS;
        }
        final boolean sableOn = SableWaterOcclusion.clientRendererEnabled();
        RENDER_HOLDS.keySet().removeIf(sub -> HoldRegistry.activeEnvelope(sub) == null);
        registry.forEachActive((sub, env) -> {
            if (!(sub instanceof ClientSubLevel client)) {
                return;
            }
            final RenderHold hold = RENDER_HOLDS.computeIfAbsent(sub, k -> new RenderHold());
            hold.env = env;
            hold.sableCovers = sableOn && registry.hasRegion(sub);
            final Pose3dc pose = client.renderPose(partialTick);
            if (!hold.basis.update(pose, env.minX(), env.minY(), env.minZ(), SCRATCH_VEC)) {
                return; // rolled over: draw nothing this frame
            }
            hold.pose = pose;
            final double ly = hold.basis.localY(PLANE_UPPER_Y, env.centerX(), env.centerZ());
            final double x0 = env.minX(), x1 = env.maxX() + 1.0, z0 = env.minZ(), z1 = env.maxZ() + 1.0;
            final double wx00 = hold.basis.worldX(x0, ly, z0), wz00 = hold.basis.worldZ(x0, ly, z0);
            final double wx10 = hold.basis.worldX(x1, ly, z0), wz10 = hold.basis.worldZ(x1, ly, z0);
            final double wx01 = hold.basis.worldX(x0, ly, z1), wz01 = hold.basis.worldZ(x0, ly, z1);
            final double wx11 = hold.basis.worldX(x1, ly, z1), wz11 = hold.basis.worldZ(x1, ly, z1);
            final double mnX = Math.min(Math.min(wx00, wx10), Math.min(wx01, wx11));
            final double mxX = Math.max(Math.max(wx00, wx10), Math.max(wx01, wx11));
            final double mnZ = Math.min(Math.min(wz00, wz10), Math.min(wz01, wz11));
            final double mxZ = Math.max(Math.max(wz00, wz10), Math.max(wz01, wz11));
            hold.minWX = mnX - 1.0;
            hold.maxWX = mxX + 1.0;
            hold.minWZ = mnZ - 1.0;
            hold.maxWZ = mxZ + 1.0;
            ACTIVE_HOLDS.add(hold);
        });
        return ACTIVE_HOLDS;
    }

    private static boolean isHoldBoundaryCell(boolean[][] mask, int gx, int gz, int dim) {
        final boolean self = mask[gx][gz];
        for (int dx = -1; dx <= 1; dx++) {
            final int nx = gx + dx;
            if (nx < 0 || nx >= dim) continue;
            for (int dz = -1; dz <= 1; dz++) {
                final int nz = gz + dz;
                if (nz < 0 || nz >= dim) continue;
                if (mask[nx][nz] != self) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Tests a sub-cell world point in ship-local space: always masked inside dry columns and interior pillars/platforms,
     * and masked inside the inner half of outer hull wall columns so waves terminate cleanly inside opaque hull planks.
     */
    private static boolean isWorldPointMaskedByHold(double wx, double wy, double wz, Vector3d tmpIn, Vector3d tmpOut) {
        for (int i = 0; i < ACTIVE_HOLDS.size(); i++) {
            final RenderHold hold = ACTIVE_HOLDS.get(i);
            if (hold.pose == null || wx < hold.minWX || wx > hold.maxWX || wz < hold.minWZ || wz > hold.maxWZ) {
                continue;
            }
            final HoldScanner.Envelope env = hold.env;
            hold.pose.transformPositionInverse(tmpIn.set(wx, wy, wz), tmpOut);
            final double fx = tmpOut.x, fz = tmpOut.z;
            final int lx = (int) Math.floor(fx), lz = (int) Math.floor(fz);
            if (lx < env.minX() || lx > env.maxX() || lz < env.minZ() || lz > env.maxZ()) {
                continue;
            }
            if (env.columnLo(lx, lz) <= env.columnHi(lx, lz)) {
                return true;
            }
            final int row = lz - env.minZ();
            if ((env.flags(row, lx) & FLAG_UPPER) == 0) {
                continue;
            }
            final double u = fx - lx, v = fz - lz;
            if ((lx == env.minX() || (env.flags(row, lx - 1) & FLAG_UPPER) == 0) && u < 0.5) continue;
            if ((lx == env.maxX() || (env.flags(row, lx + 1) & FLAG_UPPER) == 0) && u > 0.5) continue;
            if ((row == 0 || (env.flags(row - 1, lx) & FLAG_UPPER) == 0) && v < 0.5) continue;
            if ((row + 1 >= env.depth() || (env.flags(row + 1, lx) & FLAG_UPPER) == 0) && v > 0.5) continue;
            return true;
        }
        return false;
    }

    private static int bilerpColor(int c00, int c10, int c01, int c11, float tx, float tz) {
        int a = (int) bilerp((c00 >>> 24) & 0xFF, (c10 >>> 24) & 0xFF, (c01 >>> 24) & 0xFF, (c11 >>> 24) & 0xFF, tx, tz);
        int r = (int) bilerp((c00 >> 16) & 0xFF, (c10 >> 16) & 0xFF, (c01 >> 16) & 0xFF, (c11 >> 16) & 0xFF, tx, tz);
        int g = (int) bilerp((c00 >> 8) & 0xFF, (c10 >> 8) & 0xFF, (c01 >> 8) & 0xFF, (c11 >> 8) & 0xFF, tx, tz);
        int b = (int) bilerp(c00 & 0xFF, c10 & 0xFF, c01 & 0xFF, c11 & 0xFF, tx, tz);
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    // =========================================================================================
    //  GEOMETRY
    // =========================================================================================

    /**
     * Walks every contiguous run of flagged cells in every valid row and reports it as a parallelogram on the
     * horizontal plane planeY. All runs share one reference height (local Y of the plane at the ship centre),
     * so shared edges are bit-identical and the barrier is watertight even when the ship pitches or rolls.
     * The plane stays horizontal in world space because the water it hides is.
     */
    private static void forEachEligibleRun(RenderHold hold, int flag, double planeY, RunSink sink) {
        forEachEligibleRun(hold, flag, planeY, 0.0, sink);
    }

    /** @param inset world-unit inset of the hold outline; 0 for the exact depth planes, half a cell for the wave mask */
    private static void forEachEligibleRun(RenderHold hold, int flag, double planeY, double inset, RunSink sink) {
        final HoldScanner.Envelope env = hold.env;
        final PoseBasis b = hold.basis;
        final double ly = b.localY(planeY, env.centerX(), env.centerZ());
        for (int row = 0; row < env.depth(); row++) {
            final int port = env.portX(row);
            if (port < 0) {
                continue;
            }
            final int star = env.starboardX(row);
            final int lz = env.minZ() + row;
            final boolean prevRowValid = row > 0 && env.portX(row - 1) >= 0;
            final boolean nextRowValid = row + 1 < env.depth() && env.portX(row + 1) >= 0;
            int lx = port;
            while (lx <= star) {
                if ((env.flags(row, lx) & flag) == 0) {
                    lx++;
                    continue;
                }
                final int start = lx;
                while (lx <= star && (env.flags(row, lx) & flag) != 0) {
                    lx++;
                }
                // cells [start, lx) of row lz form one run
                final double ox = b.worldX(start, ly, lz);
                final double oz = b.worldZ(start, ly, lz);
                final double ux = b.worldX(lx, ly, lz) - ox, uz = b.worldZ(lx, ly, lz) - oz;
                final double vx = b.worldX(start, ly, lz + 1) - ox, vz = b.worldZ(start, ly, lz + 1) - oz;
                if (inset > 0.0) {
                    final double[] q = HoldMaskGeometry.insetRun(ox, oz, ux, uz, vx, vz, inset, prevRowValid, nextRowValid);
                    if (q != null) {
                        sink.accept(q[0], q[1], q[2], q[3], q[4], q[5]);
                    }
                } else {
                    sink.accept(ox, oz, ux, uz, vx, vz);
                }
            }
        }
    }

    private static void emitPlane(BufferBuilder buffer, Matrix4f viewPose, Vec3 cam, RenderHold hold,
                                  float planeY, int flag) {
        final float y = (float) (planeY - cam.y);
        forEachEligibleRun(hold, flag, planeY, (ox, oz, ux, uz, vx, vz) -> {
            addDepthVertex(buffer, viewPose, ox - cam.x, y, oz - cam.z);
            addDepthVertex(buffer, viewPose, ox + ux - cam.x, y, oz + uz - cam.z);
            addDepthVertex(buffer, viewPose, ox + ux + vx - cam.x, y, oz + uz + vz - cam.z);
            addDepthVertex(buffer, viewPose, ox + vx - cam.x, y, oz + vz - cam.z);
        });
    }

    /** Opaque white; the colour mask discards it, only depth is written. */
    private static void addDepthVertex(BufferBuilder buffer, Matrix4f viewPose, double x, float y, double z) {
        buffer.addVertex(viewPose, (float) x, y, (float) z).setColor(255, 255, 255, 255);
    }

    /** Marks grid cells whose sample point lies inside the parallelogram O + s*U + t*V, s,t in [0,1]. */
    private static void rasterizeIntoMask(boolean[][] mask, double originX, double originZ, double cell,
                                          double ox, double oz, double ux, double uz, double vx, double vz) {
        final double det = ux * vz - uz * vx;
        if (Math.abs(det) < 1.0e-9) {
            return;
        }
        final double minWX = ox + Math.min(0.0, ux) + Math.min(0.0, vx);
        final double maxWX = ox + Math.max(0.0, ux) + Math.max(0.0, vx);
        final double minWZ = oz + Math.min(0.0, uz) + Math.min(0.0, vz);
        final double maxWZ = oz + Math.max(0.0, uz) + Math.max(0.0, vz);

        final int gx0 = Math.max(0, (int) Math.floor((minWX - originX) / cell - WAVE_MASK_SAMPLE_OFFSET));
        final int gx1 = Math.min(mask.length - 1, (int) Math.ceil((maxWX - originX) / cell - WAVE_MASK_SAMPLE_OFFSET));
        for (int gx = gx0; gx <= gx1; gx++) {
            final boolean[] column = mask[gx];
            if (column == null || column.length == 0) {
                continue;
            }
            final int gz0 = Math.max(0, (int) Math.floor((minWZ - originZ) / cell - WAVE_MASK_SAMPLE_OFFSET));
            final int gz1 = Math.min(column.length - 1, (int) Math.ceil((maxWZ - originZ) / cell - WAVE_MASK_SAMPLE_OFFSET));
            final double dx = originX + (gx + WAVE_MASK_SAMPLE_OFFSET) * cell - ox;
            for (int gz = gz0; gz <= gz1; gz++) {
                final double dz = originZ + (gz + WAVE_MASK_SAMPLE_OFFSET) * cell - oz;
                final double s = (dx * vz - dz * vx) / det;
                final double t = (ux * dz - uz * dx) / det;
                if (s >= 0.0 && s <= 1.0 && t >= 0.0 && t <= 1.0) {
                    column[gz] = true;
                }
            }
        }
    }

    @SubscribeEvent
    public static void onClientLoggingOut(net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent.LoggingOut event) {
        GerstnerWaveEngine.resetAll();
        lastShipPos.clear();
        invalidateHoldEnvelopes();
    }

    @SubscribeEvent
    public static void onClientLevelUnload(net.neoforged.neoforge.event.level.LevelEvent.Unload event) {
        if (event.getLevel().isClientSide()) {
            lastShipPos.clear();
            invalidateHoldEnvelopes();
        }
    }
}
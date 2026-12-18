/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.RailMeshAccumulator;
import com.unrealtrainmod.track.mesh.RailMeshLod;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/** Placements are recorded once, then read by chunk workers for all detail levels. */
public final class RailStaticSnapshot {
    private record Draw(Matrix4f transform, List<RailTrackMeshBuilder.Source> sources) {}

    private final BlockPos start;
    private final double originY;
    private final boolean preview;
    private final Long2ObjectOpenHashMap<List<Draw>> chunks = new Long2ObjectOpenHashMap<>();

    RailStaticSnapshot(TrackGeometry geometry, BlockPos start, boolean preview) {
        this.start = start;
        this.preview = preview;
        originY = preview ? 0 : Math.floor(geometry.sample(0).position().y() / 16) * 16;
    }

    void add(Matrix4f transform, List<RailTrackMeshBuilder.Source> sources) {
        if (!transform.isFinite()) throw new IllegalArgumentException("Non-finite rail script transform");
        // An explicit part and a repeated module use the same transformed origin for chunk ownership.
        int x = preview ? 0 : (int)Math.floor((start.getX() + (double)transform.m30()) / 16);
        int z = preview ? 0 : (int)Math.floor((start.getZ() + (double)transform.m32()) / 16);
        transform.translateLocal(start.getX() - x * 16, (float)(start.getY() - originY), start.getZ() - z * 16);
        chunks.computeIfAbsent(ChunkPos.asLong(x, z), ignored -> new ArrayList<>()).add(new Draw(transform, sources));
    }

    public RailTrackMeshData build(int chunkX, int chunkZ) {
        return build(chunkX, chunkZ, null);
    }

    public TrackVector origin(int chunkX, int chunkZ) {
        return new TrackVector((double)chunkX * 16, originY, (double)chunkZ * 16);
    }

    /** Read the frozen selections and their chunk-local matrices without replaying the script. */
    public void visitPlacements(long chunk, BiConsumer<Matrix4fc, List<RailTrackMeshBuilder.Source>> visitor) {
        var draws = chunks.get(chunk);
        if (draws != null) for (var draw : draws) visitor.accept(draw.transform(), draw.sources());
    }

    public RailTrackMeshData build(int chunkX, int chunkZ, RailMeshLod lod) {
        var output = new RailMeshAccumulator(origin(chunkX, chunkZ));
        var draws = chunks.get(ChunkPos.asLong(chunkX, chunkZ));
        if (draws == null) return output.finish();
        for (var draw : draws) {
            var transform = draw.transform();
            for (var source : draw.sources()) {
                var mesh = lod == null ? source.mesh() : lod.rigid(source.mesh());
                output.append(source.texture(), source.doubleSided(), mesh, RailTrackMeshBuilder.scriptWriter(mesh, transform));
            }
        }
        return output.finish();
    }
}

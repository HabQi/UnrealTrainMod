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
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/** Placements are recorded once, then read by chunk workers for both detail levels. */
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

    public RailTrackMeshData build(int chunkX, int chunkZ, RailMeshLod lod) {
        var output = new RailMeshAccumulator(new TrackVector((double)chunkX * 16, originY, (double)chunkZ * 16));
        var draws = chunks.get(ChunkPos.asLong(chunkX, chunkZ));
        if (draws == null) return output.finish();
        var normal = new Matrix3f();
        var p = new Vector3f();
        var n = new Vector3f();
        for (var draw : draws) {
            var transform = draw.transform();
            transform.normal(normal);
            for (var source : draw.sources()) {
                var mesh = lod == null ? source.mesh() : lod.rigid(source.mesh());
                float[] v = mesh.vertices();
                output.append(source.texture(), source.doubleSided(), mesh, (index, vertices) -> {
                    int offset = index * 8;
                    transform.transformPosition(p.set(v[offset], v[offset + 1], v[offset + 2]));
                    normal.transform(n.set(v[offset + 5], v[offset + 6], v[offset + 7]));
                    if (n.lengthSquared() > 0) n.normalize();
                    vertices.add(p.x); vertices.add(p.y); vertices.add(p.z);
                    vertices.add(v[offset + 3]); vertices.add(v[offset + 4]);
                    vertices.add(n.x); vertices.add(n.y); vertices.add(n.z);
                });
            }
        }
        return output.finish();
    }
}

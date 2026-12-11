/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.geometry.StraightTrackGeometry;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.List;
import net.minecraft.resources.ResourceLocation;

/** Rail-only static repetition with endpoint tangent extension. No GPU resources; textures are identifiers only. */
public final class RailTrackMeshBuilder {
    private static final double SHARED_ROUTE_TOLERANCE = 0.0001;
    private static final double SECONDARY_SURFACE_OFFSET = 0.002;

    /** One prepared model object and its material batch. */
    public record Source(String part, ResourceLocation texture, boolean doubleSided, IndexedMesh mesh) {}
    /** Legacy shouldRenderObject filter; index is the repeated module number and count the module total. */
    public interface Filter {
        Filter ALL = (part, index, count) -> true;
        boolean shouldRender(String part, long index, long count);
    }

    private final TrackGeometry geometry;
    private final int chunkX, chunkZ;
    private final double length;
    private final double scale, period;
    private final long count;
    private final TrackVector origin;
    private final Long2ObjectOpenHashMap<TrackPose> poses = new Long2ObjectOpenHashMap<>();

    private RailTrackMeshBuilder(TrackGeometry geometry, int chunkX, int chunkZ, double scale, double referencePeriod) {
        this.geometry = geometry;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.scale = scale;
        period = referencePeriod * scale;
        if (!Double.isFinite(scale) || scale <= 0 || !Double.isFinite(period) || period <= 0) {
            throw new IllegalArgumentException("Rail model scale and period must be finite and positive");
        }
        length = geometry.getLength();
        if (length / period >= Long.MAX_VALUE) throw new IllegalArgumentException("Rail model repetition count is too large");
        count = (long)Math.ceil(length / period);
        origin = new TrackVector((double)chunkX * 16, Math.floor(geometry.sample(0).position().y() / 16) * 16, (double)chunkZ * 16);
    }

    public static RailTrackMeshData build(TrackGeometry geometry, List<Source> sources, int chunkX, int chunkZ,
                                          double scale, double referencePeriod, Filter filter) {
        return build(geometry, sources, chunkX, chunkZ, scale, referencePeriod, filter, null);
    }

    public static RailTrackMeshData build(TrackGeometry geometry, List<Source> sources, int chunkX, int chunkZ,
                                          double scale, double referencePeriod, Filter filter, RailMeshLod lod) {
        var builder = new RailTrackMeshBuilder(geometry, chunkX, chunkZ, scale, referencePeriod);
        var output = new RailMeshAccumulator(builder.origin);
        builder.append(output, builder.origin, sources, filter, lod, null);
        return output.finish();
    }

    /** Both IR routes use the same module origin and material batches, starting at the common port. */
    public static RailTrackMeshData buildTurnout(TrackGeometry main, TrackGeometry branch, List<Source> sources,
                                                int chunkX, int chunkZ, double scale, double referencePeriod, RailMeshLod lod) {
        var first = new RailTrackMeshBuilder(main, chunkX, chunkZ, scale, referencePeriod);
        var second = new RailTrackMeshBuilder(branch, chunkX, chunkZ, scale, referencePeriod);
        var output = new RailMeshAccumulator(first.origin);
        first.append(output, first.origin, sources, Filter.ALL, lod, null);
        second.append(output, first.origin, sources, Filter.ALL, lod, main);
        return output.finish();
    }

    private void append(RailMeshAccumulator output, TrackVector outputOrigin, List<Source> sources, Filter filter,
                        RailMeshLod lod, TrackGeometry shared) {
        var modules = new LongArrayList();
        if (!sources.isEmpty()) collectModules(0, count, modules, shared);
        if (modules.isEmpty()) return;
        boolean straight = geometry instanceof StraightTrackGeometry;
        // Keep source/module invocation order even when nonadjacent sources share an output material.
        for (var source : sources) {
            var mesh = lod == null ? source.mesh() : lod.repeated(source.mesh(), straight);
            for (int i = 0; i < modules.size(); i++) {
                long module = modules.getLong(i);
                if (!filter.shouldRender(source.part(), module, count)) continue;
                double center = module * period + period / 2;
                output.append(source.texture(), source.doubleSided(), mesh,
                        (index, vertices) -> emit(mesh, index, center, outputOrigin, shared != null, vertices));
            }
        }
    }

    private void collectModules(long first, long end, LongArrayList modules, TrackGeometry shared) {
        double a = first * period, b = Math.min(length, end * period);
        TrackVector middle = geometry.sample(a + (b - a) / 2).position();
        double radius = (b - a) / 2 + 0.001, x = (double)chunkX * 16, z = (double)chunkZ * 16;
        if (middle.x() + radius < x || middle.x() - radius >= x + 16
                || middle.z() + radius < z || middle.z() - radius >= z + 16) return;
        if (end - first > 1) {
            long split = first + (end - first) / 2;
            collectModules(first, split, modules, shared);
            collectModules(split, end, modules, shared);
            return;
        }
        // Own an entire repeated module by its within-track interval midpoint, never by individual faces.
        if (Math.floor(middle.x() / 16) != chunkX || Math.floor(middle.z() / 16) != chunkZ) return;
        if (shared != null && end * period <= Math.min(length, shared.getLength())
                && matches(shared, a) && matches(shared, a + (b - a) / 2) && matches(shared, b)) return;
        modules.add(first);
    }

    private boolean matches(TrackGeometry other, double distance) {
        var local = geometry.sample(distance);
        var shared = other.sample(distance);
        return near(local.position(), shared.position()) && near(local.tangent(), shared.tangent());
    }

    private static boolean near(TrackVector a, TrackVector b) {
        double x = a.x() - b.x(), y = a.y() - b.y(), z = a.z() - b.z();
        return x * x + y * y + z * z <= SHARED_ROUTE_TOLERANCE * SHARED_ROUTE_TOLERANCE;
    }

    private void emit(IndexedMesh mesh, int index, double center, TrackVector outputOrigin, boolean secondary,
                      FloatArrayList output) {
        float[] v = mesh.vertices();
        int offset = index * 8;
        double distance = v[offset + 2] * scale + center;
        double sampledDistance = Math.clamp(distance, 0, length);
        long key = Double.doubleToLongBits(sampledDistance);
        var pose = poses.get(key);
        if (pose == null) {
            pose = geometry.sample(sampledDistance);
            poses.put(key, pose);
        }
        var p = pose.position(); var l = pose.lateral(); var n = pose.normal(); var t = pose.tangent();
        // Preserve overhanging geometry by extending the centerline along its endpoint tangent.
        double extension = distance - sampledDistance;
        double x = v[offset] * scale, y = v[offset + 1] * scale;
        double xw = p.x() + l.x() * x + n.x() * y + t.x() * extension;
        double yw = p.y() + l.y() * x + n.y() * y + t.y() * extension;
        double zw = p.z() + l.z() * x + n.z() * y + t.z() * extension;
        // Prefer the main route on coplanar overlaps and meet connecting tracks at the original height.
        if (secondary) yw -= SECONDARY_SURFACE_OFFSET
                * Math.clamp(Math.min(sampledDistance, length - sampledDistance) / period, 0, 1);
        double nx = l.x() * v[offset + 5] + n.x() * v[offset + 6] + t.x() * v[offset + 7];
        double ny = l.y() * v[offset + 5] + n.y() * v[offset + 6] + t.y() * v[offset + 7];
        double nz = l.z() * v[offset + 5] + n.z() * v[offset + 6] + t.z() * v[offset + 7];
        double normalLength = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (normalLength > 0) { nx /= normalLength; ny /= normalLength; nz /= normalLength; }
        output.add((float)(xw - outputOrigin.x()));
        output.add((float)(yw - outputOrigin.y()));
        output.add((float)(zw - outputOrigin.z()));
        output.add(v[offset + 3]); output.add(v[offset + 4]);
        output.add((float)nx); output.add((float)ny); output.add((float)nz);
    }
}

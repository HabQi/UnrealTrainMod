/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.geometry.StraightTrackGeometry;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackProjection;
import com.unrealtrainmod.track.geometry.TrackVector;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix3f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/** Static rail modules with chord placement or per-vertex sweep and endpoint tangent extension. */
public final class RailTrackMeshBuilder {
    private static final double SHARED_ROUTE_TOLERANCE = 0.0001;
    private static final double SECONDARY_SURFACE_OFFSET = 0.002;

    /** Reference-gauge dimensions of a centered, regularly spaced sleeper group. */
    public record ModuleFit(int rows, double minimumSpacing, double coverage) {}

    /** Reference grid for independent RTM sleepers, including scripted switches. */
    public static final class RtmEndGrid {
        private RtmEndGrid() {}
        public static final double PITCH = .5;
        public static final double REACH = 3 * PITCH;
    }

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
        builder.append(output, sources, filter, lod);
        return output.finish();
    }

    public static RailInstanceLayout layout(TrackGeometry geometry, int chunkX, int chunkZ,
                                            double scale, double referencePeriod, RailModuleLayout.Module module) {
        var builder = new RailTrackMeshBuilder(geometry, chunkX, chunkZ, scale, referencePeriod);
        var placements = new ArrayList<RailInstanceLayout.Placement>();
        if (module == null) builder.appendChords(placements, null, null);
        else {
            long count = RailModuleLayout.count(builder.length, builder.period, module.coverage() * scale);
            var plan = new RailModuleLayout(geometry, module, scale, referencePeriod, count);
            builder.collectFitted(placements, plan, 0, count);
        }
        return new RailInstanceLayout(builder.origin, scale, placements);
    }

    private void collectFitted(List<RailInstanceLayout.Placement> placements, RailModuleLayout plan,
                               long first, long end) {
        if (end - first > 1) {
            double a = plan.center(first), b = plan.center(end - 1);
            if (!mayReachChunk(geometry.sample((a + b) / 2).position(), (b - a) / 2 + period)) return;
            long split = first + (end - first) / 2;
            collectFitted(placements, plan, first, split);
            collectFitted(placements, plan, split, end);
        } else {
            var pose = plan.flatPose(first);
            if (owns(pose.position())) placements.add(new RailInstanceLayout.Chord(first, pose));
        }
    }

    // Scan inwards from the external port. A route sharing this port is the other
    // leg of the same switch. All other routes can bound an off-centre crossing.
    private static double exitLimit(TrackGeometry route, List<TrackGeometry> routes, double scale) {
        double length = route.getLength();
        double limit = Math.min(6 * scale, length / 4);
        var port = route.sample(length).position();
        for (var other : routes) {
            if (other == route || port.equals(other.sample(other.getLength()).position())) continue;
            double distance = 0;
            while (distance < limit) {
                var point = route.sample(length - distance);
                var nearest = other.sample(TrackProjection.closestDistance(other, point.position()));
                double clearance = Math.sqrt(TrackProjection.squaredDistance(point.position(), nearest.position()))
                        - point.gauge();
                if (clearance < .1 * scale) break;
                // Distance to another curve can decrease by at most the distance travelled.
                distance += clearance;
            }
            limit = Math.min(limit, distance);
        }
        return limit;
    }

    /** Solve pack exits once per preparation, before chunk ownership or LOD selection. */
    public static final class TurnoutLayout {
        private final List<TrackGeometry> routes;
        private final boolean sharedEntrance;
        private final double scale, referencePeriod;
        private final Exit[] exits;

        public TurnoutLayout(List<TrackGeometry> routes, boolean sharedEntrance,
                             double scale, double referencePeriod, ModuleFit fit) {
            this.routes = routes;
            this.sharedEntrance = sharedEntrance;
            this.scale = scale;
            this.referencePeriod = referencePeriod;
            exits = new Exit[routes.size()];
            if (fit != null) for (int i = 0; i < routes.size(); i++) exits[i] = exit(routes.get(i), fit);
        }

        public RailInstanceLayout chunk(int x, int z) {
            var placements = new ArrayList<RailInstanceLayout.Placement>();
            var first = new RailTrackMeshBuilder(routes.getFirst(), x, z, scale, referencePeriod);
            first.appendChords(placements, null, exits[0]);
            for (int i = 1; i < routes.size(); i++) {
                var builder = new RailTrackMeshBuilder(routes.get(i), x, z, scale, referencePeriod);
                builder.appendChords(placements, sharedEntrance ? routes.getFirst() : null, exits[i]);
            }
            return new RailInstanceLayout(first.origin, scale, placements);
        }

        private Exit exit(TrackGeometry route, ModuleFit fit) {
            double length = route.getLength(), period = referencePeriod * scale;
            double reach = fit.coverage() * scale, minimum = fit.minimumSpacing() * scale;
            long count = (long)Math.ceil(length / period);
            double oldLast = (count - .5) * period;
            double target = length - reach / 2;
            if (oldLast <= target) return null;
            double limit = exitLimit(route, routes, scale);
            if (limit < reach) return null;
            double boundary = length - limit;

            // Keep the last original chord before the exit fixed. Only the remaining
            // complete modules share the error, including the gap to that fixed chord.
            long first = (long)Math.ceil((boundary + (reach - period) / 2) / period);
            if (first >= count) return null;
            double anchor = (first - .5) * period;
            double span = target - anchor;
            long needed = (long)Math.ceil(Math.nextDown(span / reach));
            long modules = Math.max(1, Math.max(Math.round(span / period), needed));
            if (modules > count - first) return null;
            double spacing = Math.max(minimum, span / modules);
            double center = Math.max(boundary + reach / 2, anchor + spacing);
            if (modules > 1) spacing = Math.max(minimum, (target - center) / (modules - 1));
            double last = center + (modules - 1) * spacing;
            if (last >= length || last >= oldLast) return null;
            return new Exit(first, modules, center, spacing);
        }
    }

    private record Exit(long first, long modules, double center, double spacing) {}

    private void appendChords(ArrayList<RailInstanceLayout.Placement> placements, TrackGeometry shared, Exit exit) {
        var modules = new LongArrayList();
        collectModules(0, exit == null ? count : exit.first(), modules, shared);
        placements.ensureCapacity(placements.size() + modules.size());
        for (int i = 0; i < modules.size(); i++) {
            long module = modules.getLong(i);
            placements.add(new RailInstanceLayout.Chord(module, chord(module, shared != null)));
        }
        if (exit == null) return;
        for (long i = 0; i < exit.modules(); i++) {
            double center = exit.center() + i * exit.spacing();
            if (!owns(geometry.sample(center).position())) continue;
            double half = Math.min(period / 2, length - center);
            double drop = shared != null && i + 1 < exit.modules() ? SECONDARY_SURFACE_OFFSET : 0;
            placements.add(new RailInstanceLayout.Chord(exit.first() + i, chord(center - half, center + half, drop)));
        }
    }

    /** Retain only placement data. Derive the chunk bounds without constructing any repeated mesh. */
    public static RailInstanceLayout.Batch batch(RailInstanceLayout layout, Source source) {
        var origin = layout.origin();
        double minX = Double.POSITIVE_INFINITY, minY = minX, minZ = minX;
        double maxX = Double.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        var vertex = new FloatArrayList(8);
        for (var placement : layout.placements()) {
            var writer = moduleWriter(source.mesh(), layout, placement);
            for (int i = 0; i < source.mesh().colors().length; i++) {
                vertex.clear();
                writer.write(i, vertex);
                double x = origin.x() + vertex.getFloat(0), y = origin.y() + vertex.getFloat(1), z = origin.z() + vertex.getFloat(2);
                minX = Math.min(x, minX); maxX = Math.max(x, maxX);
                minY = Math.min(y, minY); maxY = Math.max(y, maxY);
                minZ = Math.min(z, minZ); maxZ = Math.max(z, maxZ);
            }
        }
        var bounds = layout.placements().isEmpty() ? new TrackMeshData.Bounds(0, 0, 0, 0, 0, 0)
                : new TrackMeshData.Bounds(minX, minY, minZ, maxX, maxY, maxZ);
        return new RailInstanceLayout.Batch(layout, source, bounds);
    }

    /** Identical chunk-local rounding for UV2 samples and the static-page fallback. */
    public static RailMeshAccumulator.VertexWriter moduleWriter(RailInstanceLayout.Batch batch, int module) {
        var layout = batch.layout();
        return moduleWriter(batch.source().mesh(), layout, layout.placements().get(module));
    }

    private static RailMeshAccumulator.VertexWriter moduleWriter(IndexedMesh mesh, RailInstanceLayout layout,
                                                                  RailInstanceLayout.Placement placement) {
        if (placement instanceof RailInstanceLayout.Rigid rigid) return scriptWriter(mesh, rigid.transform());
        return chordWriter(mesh.vertices(), ((RailInstanceLayout.Chord)placement).pose(), layout.scale(), layout.origin());
    }

    /** The expanded snapshot, UV2 sampling and fallback all use the same float operations. */
    public static RailMeshAccumulator.VertexWriter scriptWriter(IndexedMesh mesh, Matrix4fc transform) {
        var normal = transform.normal(new Matrix3f());
        var p = new Vector3f();
        var n = new Vector3f();
        float[] v = mesh.vertices();
        return (index, vertices) -> {
            int offset = index * 8;
            transform.transformPosition(p.set(v[offset], v[offset + 1], v[offset + 2]));
            normal.transform(n.set(v[offset + 5], v[offset + 6], v[offset + 7]));
            if (n.lengthSquared() > 0) n.normalize();
            vertices.add(p.x); vertices.add(p.y); vertices.add(p.z);
            vertices.add(v[offset + 3]); vertices.add(v[offset + 4]);
            vertices.add(n.x); vertices.add(n.y); vertices.add(n.z);
        };
    }

    public static RailTrackMeshData expandChords(RailInstanceLayout layout, List<Source> sources, RailMeshLod lod) {
        var output = new RailMeshAccumulator(layout.origin());
        for (var source : sources) {
            var mesh = lod == null ? source.mesh() : lod.rigid(source.mesh());
            for (var placement : layout.placements()) {
                output.append(source.texture(), source.doubleSided(), mesh, moduleWriter(mesh, layout, placement));
            }
        }
        return output.finish();
    }

    private void append(RailMeshAccumulator output, List<Source> sources, Filter filter, RailMeshLod lod) {
        var modules = new LongArrayList();
        if (!sources.isEmpty()) collectModules(0, count, modules, null);
        if (modules.isEmpty()) return;
        var sweepPoses = new Long2ObjectOpenHashMap<TrackPose>();
        boolean rigid = geometry instanceof StraightTrackGeometry;
        // Keep source/module invocation order even when nonadjacent sources share an output material.
        for (var source : sources) {
            var mesh = lod == null ? source.mesh() : lod.repeated(source.mesh(), rigid);
            var data = mesh.vertices();
            for (int i = 0; i < modules.size(); i++) {
                long module = modules.getLong(i);
                if (!filter.shouldRender(source.part(), module, count)) continue;
                double center = module * period + period / 2;
                output.append(source.texture(), source.doubleSided(), mesh,
                        (index, vertices) -> emit(geometry, scale, data, index, center, sweepPoses, origin, vertices));
            }
        }
    }

    private static RailMeshAccumulator.VertexWriter chordWriter(float[] data, TrackPose pose, double scale,
                                                                TrackVector origin) {
        return (index, vertices) -> {
            int offset = index * 8;
            emitAt(data, offset, pose, scale, data[offset + 2] * scale, origin, vertices);
        };
    }

    private boolean mayReachChunk(TrackVector middle, double halfLength) {
        double radius = halfLength + 0.001, x = (double)chunkX * 16, z = (double)chunkZ * 16;
        return middle.x() + radius >= x && middle.x() - radius < x + 16
                && middle.z() + radius >= z && middle.z() - radius < z + 16;
    }

    private boolean owns(TrackVector middle) {
        return Math.floor(middle.x() / 16) == chunkX && Math.floor(middle.z() / 16) == chunkZ;
    }

    private void collectModules(long first, long end, LongArrayList modules, TrackGeometry shared) {
        double a = first * period, b = Math.min(length, end * period);
        TrackVector middle = geometry.sample(a + (b - a) / 2).position();
        if (!mayReachChunk(middle, (b - a) / 2)) return;
        if (end - first > 1) {
            long split = first + (end - first) / 2;
            collectModules(first, split, modules, shared);
            collectModules(split, end, modules, shared);
            return;
        }
        // Own an entire repeated module by its within-track interval midpoint, never by individual faces.
        if (!owns(middle)) return;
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

    private TrackPose chord(long module, boolean secondary) {
        double from = module * period, to = (module + 1) * period;
        // Keep the joining modules at the route height and offset the interior of the secondary route.
        double drop = secondary && module != 0 && module != count - 1 ? SECONDARY_SURFACE_OFFSET : 0;
        return chord(from, to, drop);
    }

    private TrackPose chord(double from, double to, double drop) {
        return chord(geometry, from, to, drop);
    }

    static TrackPose chord(TrackGeometry geometry, double from, double to, double drop) {
        double length = geometry.getLength();
        var start = geometry.sample(from);
        var end = geometry.sample(Math.min(to, length));
        var a = start.position(); var b = end.position();
        double extension = Math.max(0, to - length);
        double dx = b.x() - a.x() + end.tangent().x() * extension;
        double dy = b.y() - a.y() + end.tangent().y() * extension;
        double dz = b.z() - a.z() + end.tangent().z() * extension;
        double horizontal = Math.hypot(dx, dz);
        if (horizontal <= 1e-9) {
            var middle = geometry.sample(from + (Math.min(to, length) - from) / 2);
            var p = middle.position();
            return new TrackPose(new TrackVector(p.x(), p.y() - drop, p.z()),
                    middle.tangent(), middle.lateral(), middle.normal(), 0, middle.gauge());
        }
        double chordLength = Math.hypot(horizontal, dy);
        var tangent = new TrackVector(dx / chordLength, dy / chordLength, dz / chordLength);
        var lateral = new TrackVector(dz / horizontal, 0, -dx / horizontal);
        var normal = new TrackVector(tangent.y() * lateral.z(), horizontal / chordLength, -tangent.y() * lateral.x());
        var center = new TrackVector(a.x() + dx / 2, a.y() + dy / 2 - drop, a.z() + dz / 2);
        return new TrackPose(center, tangent, lateral, normal, 0, start.gauge());
    }

    /** Sweep a pre-positioned support directly into the owning chunk's static mesh. */
    public static void appendSwept(RailMeshAccumulator output, TrackVector origin, TrackGeometry geometry,
                                   double scale, double station, List<Source> sources) {
        var poses = new Long2ObjectOpenHashMap<TrackPose>();
        for (var source : sources) {
            var data = source.mesh().vertices();
            output.append(source.texture(), source.doubleSided(), source.mesh(),
                    (index, vertices) -> emit(geometry, scale, data, index, station, poses, origin, vertices));
        }
    }

    private static void emit(TrackGeometry geometry, double scale, float[] v, int index, double center,
                             Long2ObjectOpenHashMap<TrackPose> poses, TrackVector outputOrigin, FloatArrayList output) {
        int offset = index * 8;
        double distance = v[offset + 2] * scale + center;
        double sampledDistance = Math.clamp(distance, 0, geometry.getLength());
        long key = Double.doubleToLongBits(sampledDistance);
        var pose = poses.get(key);
        if (pose == null) {
            pose = geometry.sample(sampledDistance);
            poses.put(key, pose);
        }
        // Preserve overhanging geometry by extending the centerline along its endpoint tangent.
        emitAt(v, offset, pose, scale, distance - sampledDistance, outputOrigin, output);
    }

    private static void emitAt(float[] v, int offset, TrackPose pose, double scale, double longitudinal,
                               TrackVector outputOrigin, FloatArrayList output) {
        var p = pose.position(); var l = pose.lateral(); var n = pose.normal(); var t = pose.tangent();
        double x = v[offset] * scale, y = v[offset + 1] * scale;
        double xw = p.x() + l.x() * x + n.x() * y + t.x() * longitudinal;
        double yw = p.y() + l.y() * x + n.y() * y + t.y() * longitudinal;
        double zw = p.z() + l.z() * x + n.z() * y + t.z() * longitudinal;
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

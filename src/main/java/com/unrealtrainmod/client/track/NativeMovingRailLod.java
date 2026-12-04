/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.NativeTurnoutLayout;
import com.unrealtrainmod.track.mesh.NativeTurnoutLayout.Motion;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.world.level.ChunkPos;
import org.joml.Matrix4f;

import static com.unrealtrainmod.track.mesh.NativeRailCurve.add;
import static com.unrealtrainmod.track.mesh.NativeRailCurve.dot;

/** Simplified rigid spans, following the same continuously evaluated start and end nodes as the detailed chain. */
final class NativeMovingRailLod implements AutoCloseable {
    private static final int MAX_LINKS = 4, SAMPLES = 9;
    private static final double MAX_LENGTH = 3, MAX_ERROR = 0.04, MAX_STRETCH = 0.05;
    private static final float[] X = {-.036f,.036f,.036f,.010f,.010f,.075f,.075f,-.075f,-.075f,-.010f,-.010f,-.036f};
    private static final float[] Y = {0,0,-.035f,-.035f,-.132f,-.163f,-.176f,-.176f,-.163f,-.132f,-.035f,-.035f};

    private interface Span { void append(NativeTurnoutLayout layout, float movement, List<TrackPartSnapshot.Part> parts); }

    private record Original(NativeTurnoutMeshes.PreparedPart prepared) implements Span {
        @Override public void append(NativeTurnoutLayout layout, float movement, List<TrackPartSnapshot.Part> parts) {
            var transform = prepared.part().transform(layout.origin(), layout.scale(), movement);
            for (var source : prepared.sources()) parts.add(new TrackPartSnapshot.Part(source, transform, true));
        }
    }

    private record Coarse(Motion first, Motion last, double length, Source source) implements Span {
        @Override public void append(NativeTurnoutLayout layout, float movement, List<TrackPartSnapshot.Part> parts) {
            var start = first.start(movement);
            var end = last.next() == null ? last.root() : last.next().start(movement);
            var delta = add(end, start, -1);
            double horizontal = Math.hypot(delta.x(), delta.z());
            var origin = layout.origin();
            var pose = new Matrix4f().translation((float)(start.x()-origin.x()), (float)(start.y()-origin.y()),
                            (float)(start.z()-origin.z()))
                    .rotateY((float)Math.atan2(delta.x(), delta.z())).rotateX((float)-Math.atan2(delta.y(), horizontal))
                    .scale((float)(Math.hypot(horizontal, delta.y()) / length));
            parts.add(new TrackPartSnapshot.Part(source, pose, true, chunk(origin, first.partOrigin(start, layout.scale(), movement))));
        }
    }

    private final List<Span> spans = new ArrayList<>();
    private final NativeTurnoutLayout layout;

    private NativeMovingRailLod(NativeTurnoutLayout layout) { this.layout = layout; }

    static NativeMovingRailLod prepare(NativeTurnoutLayout layout, List<NativeTurnoutMeshes.PreparedPart> moving) {
        var result = new NativeMovingRailLod(layout);
        try {
            var byMotion = new IdentityHashMap<Motion, NativeTurnoutMeshes.PreparedPart>();
            var incoming = new IdentityHashMap<Motion, Integer>();
            for (var part : moving) {
                var motion = part.part().motion();
                byMotion.put(motion, part);
                if (motion.next() != null) incoming.merge(motion.next(), 1, Integer::sum);
            }
            var used = Collections.newSetFromMap(new IdentityHashMap<Motion, Boolean>());
            for (var part : moving) {
                var motion = part.part().motion();
                if (incoming.getOrDefault(motion, 0) == 1 || used.contains(motion)) continue;
                var chain = new ArrayList<NativeTurnoutMeshes.PreparedPart>();
                for (var at = motion; byMotion.containsKey(at) && used.add(at); at = at.next()) {
                    chain.add(byMotion.get(at));
                    if (incoming.getOrDefault(at.next(), 0) != 1) break;
                }
                result.simplify(chain);
            }
            for (var part : moving) if (!used.contains(part.part().motion())) result.spans.add(new Original(part));
            return result;
        } catch (RuntimeException | Error failure) {
            result.close();
            throw failure;
        }
    }

    private void simplify(List<NativeTurnoutMeshes.PreparedPart> chain) {
        var points = new TrackVector[SAMPLES][chain.size() + 1];
        var owners = new long[SAMPLES][chain.size()];
        var last = chain.getLast().part().motion();
        for (int sample = 0; sample < SAMPLES; sample++) {
            // A shared downstream link is outside this chain. Evaluate it without changing its live pose cache.
            float movement = (float)sample / (SAMPLES - 1);
            var row = points[sample];
            row[chain.size()] = last.next() == null ? last.root() : sampleStart(last.next(), movement);
            for (int i = chain.size()-1; i >= 0; i--) {
                var motion = chain.get(i).part().motion();
                row[i] = motion.startFrom(row[i+1], movement);
                owners[sample][i] = chunk(layout.origin(), motion.partOrigin(row[i], layout.scale(), movement));
            }
        }
        for (int from = 0; from < chain.size();) {
            var part = chain.get(from);
            var first = part.part().motion();
            if (first.visibleFrom() != 0) {
                spans.add(new Original(part));
                from++;
                continue;
            }
            int limit = Math.min(chain.size(), from + MAX_LINKS);
            for (int i = from + 1; i < limit; i++) {
                var motion = chain.get(i).part().motion();
                if (motion.visibleFrom() != 0 || motion.tapered()) { limit = i; break; }
            }
            int end = limit;
            while (end > from + 1 && !canMerge(points, owners, from, end)) end--;
            double length = length(points[0][from], points[0][end]);
            int originals = 0;
            for (int i = from; i < end; i++) for (var source : chain.get(i).sources()) originals += source.mesh().indices().length;
            if (length >= 1e-6 && 6 * X.length < originals) {
                double scale = layout.scale();
                boolean tapered = first.tapered();
                var source = NativeTurnoutModels.movingProfile(length, scale, tapered, () -> profile(length, scale, tapered));
                spans.add(new Coarse(first, chain.get(end-1).part().motion(), length, source));
            } else {
                spans.add(new Original(part));
                end = from + 1;
            }
            from = end;
        }
    }

    private static TrackVector sampleStart(Motion motion, float movement) {
        var end = motion.next() == null ? motion.root() : sampleStart(motion.next(), movement);
        return motion.startFrom(end, movement);
    }

    private boolean canMerge(TrackVector[][] points, long[][] owners, int first, int end) {
        double reference = length(points[0][first], points[0][end]);
        if (reference < 1e-6) return false;
        double error = MAX_ERROR * layout.scale();
        for (int sample = 0; sample < points.length; sample++) {
            if (owners[sample][first] != owners[0][first]) return false;
            var row = points[sample];
            var start = row[first];
            var chord = add(row[end], start, -1);
            double squared = dot(chord, chord), length = Math.sqrt(squared);
            if (length > MAX_LENGTH * layout.scale() || Math.abs(length/reference - 1) > MAX_STRETCH) return false;
            for (int i = first + 1; i < end; i++) {
                if (owners[sample][i] != owners[sample][first]) return false;
                var offset = add(row[i], start, -1);
                double t = Math.clamp(dot(offset,chord)/squared, 0, 1);
                var deviation = add(offset, chord, -t);
                if (dot(deviation,deviation) > error*error) return false;
            }
        }
        return true;
    }

    private static long chunk(TrackVector anchor, TrackVector point) {
        double x = anchor.x() + (float)(point.x()-anchor.x()), z = anchor.z() + (float)(point.z()-anchor.z());
        return ChunkPos.asLong((int)Math.floor(x/16), (int)Math.floor(z/16));
    }

    private static double length(TrackVector a, TrackVector b) {
        var delta = add(b,a,-1);
        return Math.sqrt(dot(delta,delta));
    }

    /** Open-ended rail section; the head, web and foot use their existing R11 atlas strips. */
    private static IndexedMesh profile(double length, double scale, boolean tapered) {
        var vertices = new FloatArrayList(); var indices = new IntArrayList();
        var colors = new int[X.length * 4]; java.util.Arrays.fill(colors, 0xffffffff);
        float tip = tapered ? .20f : 1;
        for (int i = 0; i < X.length; i++) {
            int j = (i + 1) % X.length, first = i * 4;
            double nx = Y[j] - Y[i], ny = X[i] - X[j], norm = Math.hypot(nx, ny);
            // The profile runs clockwise when viewed from +Z, so its outward normal is the left-hand normal.
            float u0 = i == 0 ? .9855f : i == 6 ? .87988f : .87638f;
            float u1 = i == 0 ? .99202f : i == 6 ? .90723f : .87988f;
            float v0 = i == 0 || i == 6 ? .81641f : .43945f;
            float v1 = i == 0 || i == 6 ? .99512f : .61816f;
            vertex(vertices, X[i] * tip * scale, Y[i]*scale, 0, u0, v0, -nx/norm, -ny/norm);
            vertex(vertices, X[j] * tip * scale, Y[j]*scale, 0, u1, v0, -nx/norm, -ny/norm);
            vertex(vertices, X[j]*scale, Y[j]*scale, length, u1, v1, -nx/norm, -ny/norm);
            vertex(vertices, X[i]*scale, Y[i]*scale, length, u0, v1, -nx/norm, -ny/norm);
            indices.add(first); indices.add(first+2); indices.add(first+1);
            indices.add(first); indices.add(first+3); indices.add(first+2);
        }
        return new IndexedMesh(vertices.toFloatArray(),colors,indices.toIntArray());
    }

    private static void vertex(FloatArrayList out, double x, double y, double z, float u, float v, double nx, double ny) {
        out.add((float)x); out.add((float)y); out.add((float)z); out.add(u); out.add(v);
        out.add((float)nx); out.add((float)ny); out.add(0);
    }

    TrackPartSnapshot snapshot(float movement) {
        var result = new ArrayList<TrackPartSnapshot.Part>(spans.size());
        for (var span : spans) span.append(layout, movement, result);
        return new TrackPartSnapshot(result);
    }

    @Override public void close() {
        for (var span : spans) if (span instanceof Coarse coarse) NativeTurnoutModels.release(coarse.source());
    }
}

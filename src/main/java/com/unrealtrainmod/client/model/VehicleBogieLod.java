/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.model;

import com.unrealtrainmod.client.model.VehicleDetailLod.Vertex;
import com.unrealtrainmod.client.model.VehicleOcclusion.BogieVisibility;
import com.unrealtrainmod.resource.cache.ModelCache;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.StringJoiner;

/** One non-overlapping set of short edge collapses per rigid bogie tile. */
final class VehicleBogieLod {
    private static final double RADIUS = .08;

    private enum Outcome { SEAM, BOUNDARY, EXPOSED_NEIGHBOR, PAIRED, NO_EDGE, MIN_FACES, TOPOLOGY, FOLD, MERGED }

    static final class Stats {
        private final long[] visibility = new long[BogieVisibility.values().length];
        private final long[] outcomes = new long[Outcome.values().length];

        void clear() {
            Arrays.fill(visibility, 0);
            Arrays.fill(outcomes, 0);
        }

        void read(ModelCache.Reader input) throws IOException {
            readCounts(input, visibility);
            readCounts(input, outcomes);
        }

        private static void readCounts(ModelCache.Reader input, long[] counts) throws IOException {
            for (int i = 0; i < counts.length; i++) {
                counts[i] = input.readLong();
                ModelCache.Reader.require(counts[i] >= 0, "Invalid bogie LOD count");
            }
        }

        void write(DataOutputStream output) throws IOException {
            for (long count : visibility) output.writeLong(count);
            for (long count : outcomes) output.writeLong(count);
        }

        @Override public String toString() {
            var result = new StringJoiner(" ");
            for (var kind : BogieVisibility.values()) result.add(kind + "=" + visibility[kind.ordinal()]);
            for (var outcome : Outcome.values()) result.add(outcome + "=" + outcomes[outcome.ordinal()]);
            return result.toString();
        }
    }

    private final int[] indices, first, next;
    private final Vertex[] vertices;
    private final IntOpenHashSet neighbors = new IntOpenHashSet();

    private VehicleBogieLod(int[] indices, Vertex[] vertices) {
        this.indices = indices;
        this.vertices = vertices;
        first = new int[vertices.length];
        Arrays.fill(first, -1);
        next = new int[indices.length];
        for (int i = 0; i < indices.length; i++) {
            var v = vertices[indices[i]];
            next[i] = first[v.index];
            first[v.index] = i;
            if (i % 3 == 0) v.part.kept++;
        }
    }

    static void classify(Vertex v, VehicleOcclusion occlusion, Stats stats) {
        var visibility = occlusion.bogieVisibility(v.p);
        stats.visibility[visibility.ordinal()]++;
        v.outside = visibility == BogieVisibility.MARGIN || visibility == BogieVisibility.EXPOSED;
        v.pinned = v.outside || occlusion.seam(v.p);
        if (!v.outside && v.pinned) stats.outcomes[Outcome.SEAM.ordinal()]++;
    }

    static boolean reduce(int[] indices, Vertex[] vertices, Stats stats) {
        var pass = new VehicleBogieLod(indices, vertices);
        boolean changed = false;
        // Use source-index order, independent of the position map's iteration order.
        for (int i = 0; i < vertices.length; i++) {
            var v = vertices[i];
            if (v == null || v.index != i || v.pinned) continue;
            var result = pass.collapse(v);
            stats.outcomes[result.ordinal()]++;
            changed |= result == Outcome.MERGED;
        }
        return changed;
    }

    private Outcome collapse(Vertex v) {
        if (v.boundary) return Outcome.BOUNDARY;
        if (v.exposedNeighbor) return Outcome.EXPOSED_NEIGHBOR;
        if (v.paired) return Outcome.PAIRED;
        if (v.part.kept < 6) return Outcome.MIN_FACES;
        var target = nearest(v);
        if (target == null) return Outcome.NO_EDGE;
        if (!validLink(v, target)) return Outcome.TOPOLOGY;

        v.target = target;
        for (int i = first[v.index]; i >= 0; i = next[i]) {
            var b = corner(i, 1);
            var c = corner(i, 2);
            if (VehicleDetailLod.collapsed(v, b, c)) continue;
            if (!VehicleDetailLod.sameFacing(v, b, c)) {
                v.target = v;
                return Outcome.FOLD;
            }
        }
        // Neither endpoint can move again. Other edges of this part remain eligible.
        v.paired = target.paired = true;
        v.part.kept -= 2;
        v.part.removed += 2;
        return Outcome.MERGED;
    }

    private Vertex nearest(Vertex v) {
        Vertex best = null;
        double limit = RADIUS * RADIUS;
        for (int i = first[v.index]; i >= 0; i = next[i]) {
            var b = corner(i, 1);
            var c = corner(i, 2);
            if (VehicleDetailLod.collapsed(v, b, c)) continue;
            // Each interior edge occurs once in each direction, so its outgoing corner suffices.
            var candidate = b;
            if (candidate.pinned || candidate.boundary || candidate.exposedNeighbor || candidate.paired) continue;
            double x = v.p.x() - candidate.p.x(), y = v.p.y() - candidate.p.y(), z = v.p.z() - candidate.p.z();
            double distance = x * x + y * y + z * z;
            if (distance < limit || distance == limit && (best == null || candidate.index < best.index)) {
                best = candidate;
                limit = distance;
            }
        }
        return best;
    }

    // A manifold interior edge has two opposite faces and exactly their two tips as shared neighbors.
    private boolean validLink(Vertex v, Vertex target) {
        neighbors.clear();
        Vertex left = null, right = null;
        for (int i = first[v.index]; i >= 0; i = next[i]) {
            var b = corner(i, 1).target;
            var c = corner(i, 2).target;
            if (b == c) continue;
            if (b == target) {
                if (left != null) return false;
                left = c;
            }
            if (c == target) {
                if (right != null) return false;
                right = b;
            }
            neighbors.add(b.index);
            neighbors.add(c.index);
        }
        if (left == null || right == null || left == right) return false;
        neighbors.remove(left.index);
        neighbors.remove(right.index);
        for (int i = first[target.index]; i >= 0; i = next[i]) {
            var b = corner(i, 1).target;
            var c = corner(i, 2).target;
            if (b != c && (neighbors.contains(b.index) || neighbors.contains(c.index))) return false;
        }
        return true;
    }

    private Vertex corner(int i, int offset) {
        return vertices[indices[i - i % 3 + (i + offset) % 3]];
    }
}

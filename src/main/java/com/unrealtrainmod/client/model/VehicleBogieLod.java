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

/** Bounded rounds of disjoint short edge collapses per rigid bogie tile. */
final class VehicleBogieLod {
    private static final double RADIUS_SQUARED = .08 * .08;

    private enum Outcome {
        SEAM, BOUNDARY, EXPOSED_NEIGHBOR, PAIRED, NO_EDGE, MIN_FACES, TOPOLOGY, FOLD, MERGED,
        MERGED_2, MERGED_3, RETRY_MERGED
    }

    private static final Outcome[] MERGES = {Outcome.MERGED, Outcome.MERGED_2, Outcome.MERGED_3};

    static final class Stats {
        private final long[] visibility = new long[BogieVisibility.values().length];
        private final long[] outcomes = new long[Outcome.values().length];

        // Runtime only. Charge all attempts, but count savings only for batches kept after slicing.
        long occlusionNanos;
        private final long[] roundNanos = new long[MERGES.length];
        private final int[] roundTiles = new int[MERGES.length];
        private final long[] previousMerges = new long[MERGES.length];
        private final long[] roundRemoved = new long[MERGES.length];

        void finishBatch(boolean accepted) {
            for (int i = 0; i < MERGES.length; i++) {
                long merges = outcomes[MERGES[i].ordinal()];
                if (accepted) roundRemoved[i] += 2 * (merges - previousMerges[i]);
                previousMerges[i] = merges;
            }
        }

        String timings() {
            var result = new StringBuilder(" occlusionMs=").append(VehicleLod.ms(occlusionNanos));
            for (int i = 0; i < MERGES.length; i++) {
                String prefix = " round" + (i + 1);
                result.append(prefix).append("Ms=").append(VehicleLod.ms(roundNanos[i]))
                        .append(prefix).append("Tiles=").append(roundTiles[i])
                        .append(prefix).append("Removed=").append(roundRemoved[i]);
            }
            return result.toString();
        }

        void clearCachedCounts() {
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
    private final Vertex[] vertices, nextMember;
    private final IntOpenHashSet neighbors = new IntOpenHashSet();

    private VehicleBogieLod(int[] indices, Vertex[] vertices) {
        this.indices = indices;
        this.vertices = vertices;
        nextMember = new Vertex[vertices.length];
        first = new int[vertices.length];
        next = new int[indices.length];
    }

    private void rebuildAdjacency(boolean initial) {
        Arrays.fill(first, -1);
        for (int i = 0; i < indices.length; i += 3) {
            var a = vertices[indices[i]];
            if (VehicleDetailLod.collapsed(a, vertices[indices[i + 1]], vertices[indices[i + 2]])) continue;
            if (initial) a.part.kept++;
            for (int j = i; j < i + 3; j++) {
                var v = vertices[indices[j]].target;
                v.paired = false;
                next[j] = first[v.index];
                first[v.index] = j;
            }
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
        for (int round = 1; round <= MERGES.length; round++) {
            long start = System.nanoTime();
            pass.rebuildAdjacency(round == 1);
            boolean merged = false, retry = false;
            // Keep the first round's source order and single nearest-edge choice as the baseline.
            for (int i = 0; i < vertices.length; i++) {
                var v = vertices[i];
                if (v == null || v.index != i || v.pinned || v.target != v) continue;
                var result = pass.collapse(v, round == 1 ? 1 : 3, stats);
                if (round == 1) {
                    stats.outcomes[result.ordinal()]++;
                    retry |= result == Outcome.FOLD || result == Outcome.TOPOLOGY;
                } else if (result == Outcome.MERGED) {
                    stats.outcomes[MERGES[round - 1].ordinal()]++;
                }
                merged |= result == Outcome.MERGED;
            }
            stats.roundNanos[round - 1] += System.nanoTime() - start;
            stats.roundTiles[round - 1]++;
            if (!merged && !retry) break;
            changed |= merged;
        }
        return changed;
    }

    private Outcome collapse(Vertex v, int attempts, Stats stats) {
        if (v.boundary) return Outcome.BOUNDARY;
        if (v.exposedNeighbor) return Outcome.EXPOSED_NEIGHBOR;
        if (v.paired) return Outcome.PAIRED;
        if (v.part.kept < 6) return Outcome.MIN_FACES;
        Vertex previous = null;
        var result = Outcome.NO_EDGE;
        for (int i = 0; i < attempts; i++) {
            var target = nearest(v, previous);
            if (target == null) break;
            result = tryEdge(v, target);
            if (result == Outcome.MERGED) {
                if (i > 0) stats.outcomes[Outcome.RETRY_MERGED.ordinal()]++;
                break;
            }
            previous = target;
        }
        return result;
    }

    private Outcome tryEdge(Vertex v, Vertex target) {
        if (!validLink(v, target)) return Outcome.TOPOLOGY;

        for (int i = first[v.index]; i >= 0; i = next[i]) {
            var b = corner(i, 1);
            var c = corner(i, 2);
            if (b.target == c.target || b.target == target || c.target == target) continue;
            // Compare against the original face, including corners absorbed in earlier rounds.
            if (!VehicleDetailLod.sameFacing(vertices[indices[i]], b, c, target)) return Outcome.FOLD;
        }
        // Keep every original position mapped directly to its current representative.
        var tail = v;
        for (var member = v; member != null; member = nextMember[member.index]) {
            member.target = target;
            tail = member;
        }
        nextMember[tail.index] = nextMember[target.index];
        nextMember[target.index] = v;
        v.paired = target.paired = true;
        v.part.kept -= 2;
        v.part.removed += 2;
        return Outcome.MERGED;
    }

    private Vertex nearest(Vertex v, Vertex previous) {
        Vertex best = null;
        double limit = RADIUS_SQUARED;
        double lower = previous == null ? -1 : distanceSquared(v, previous);
        for (int i = first[v.index]; i >= 0; i = next[i]) {
            // Each interior edge occurs once in each direction, so its outgoing corner suffices.
            var candidate = corner(i, 1).target;
            if (candidate == corner(i, 2).target) continue;
            if (candidate.pinned || candidate.boundary || candidate.exposedNeighbor || candidate.paired) continue;
            double distance = distanceSquared(v, candidate);
            if (distance > limit || distance == limit && best != null && candidate.index >= best.index) continue;
            if (previous != null && (distance < lower || distance == lower && candidate.index <= previous.index)) continue;
            if (!withinRadius(v, candidate)) continue;
            best = candidate;
            limit = distance;
        }
        return best;
    }

    private boolean withinRadius(Vertex v, Vertex target) {
        for (var member = nextMember[v.index]; member != null; member = nextMember[member.index]) {
            if (distanceSquared(member, target) > RADIUS_SQUARED) return false;
        }
        return true;
    }

    private static double distanceSquared(Vertex a, Vertex b) {
        double x = a.p.x() - b.p.x(), y = a.p.y() - b.p.y(), z = a.p.z() - b.p.z();
        return x * x + y * y + z * z;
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
        boolean targetHasCap = false;
        for (int i = first[target.index]; i >= 0; i = next[i]) {
            var b = corner(i, 1).target;
            var c = corner(i, 2).target;
            if (b != c && (neighbors.contains(b.index) || neighbors.contains(c.index))) return false;
            if (b == left && c == right || b == right && c == left) targetHasCap = true;
        }
        // A tetrahedron can share a vertex with a larger part. Its last two faces would coincide.
        if (targetHasCap) {
            for (int i = first[v.index]; i >= 0; i = next[i]) {
                var b = corner(i, 1).target;
                var c = corner(i, 2).target;
                if (b == left && c == right || b == right && c == left) return false;
            }
        }
        return true;
    }

    private Vertex corner(int i, int offset) {
        return vertices[indices[i - i % 3 + (i + offset) % 3]];
    }
}

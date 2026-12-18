/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.model.IndexedMesh;
import com.unrealtrainmod.track.mesh.RailMeshLod;
import com.unrealtrainmod.track.mesh.RailModuleLayout;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.ModuleFit;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import com.unrealtrainmod.track.model.RailDefinition;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.resources.ResourceLocation;

/** A shared LOD2 for the actual material/part selection of a track or fixed turnout module. */
public final class PackRailProxy {
    private record Module(List<Source> sources, boolean pairedRails) {}
    private final Map<List<Source>, Module> modules = new ConcurrentHashMap<>();
    private record Material(ResourceLocation texture, boolean doubleSided) {}

    /** Turnout exits keep the stricter centered, transverse-sleeper fit. */
    record Fits(RailModuleLayout.Module ordinary, ModuleFit turnout) {}

    private static boolean seat(Piece piece, double x) {
        return Math.abs(Math.abs(x) - RailDefinition.STANDARD_GAUGE / 2) < .12 && piece.max[1] < -.03
                && piece.span(0) > .15 && piece.span(0) < .6 && piece.span(2) < .48
                && Math.abs(piece.min[2] + piece.max[2]) < .002;
    }

    /** Only retain longitudinal intervals, never the connected-component face lists. */
    public static final class ScriptParts {
        private enum Kind { LEFT, RIGHT, SLEEPER, BED, LEFT_SEAT, RIGHT_SEAT, STRIP }
        private record Span(Kind kind, double start, double end, double halfLength) {}
        private final Map<IndexedMesh, List<Span>> spans = new IdentityHashMap<>();

        public record Sleepers(int count, double first, double width, double halfLength) {
            public double last() { return first + (count - 1) * .5; }
        }
        private final Map<String, Sleepers> sleepers;

        public ScriptParts(List<Source> sources) {
            var byPart = new HashMap<String, List<Span>>();
            for (var source : sources) {
                var measured = spans.computeIfAbsent(source.mesh(), ScriptParts::measure);
                byPart.computeIfAbsent(source.part(), ignored -> new ArrayList<>()).addAll(measured);
            }
            // A sleeper and an integral bed move as one object. Never shift a running rail.
            var measuredRows = new HashMap<String, Sleepers>();
            byPart.forEach((name, pieces) -> {
                if (pieces.stream().anyMatch(s -> s.kind() == Kind.LEFT || s.kind() == Kind.RIGHT)) return;
                var rows = rows(pieces);
                if (rows != null) measuredRows.put(name, rows);
            });
            sleepers = Map.copyOf(measuredRows);
        }

        public Map<String, Sleepers> sleepers() { return sleepers; }

        private static List<Span> measure(IndexedMesh mesh) {
            var result = new ArrayList<Span>();
            double gauge = RailDefinition.STANDARD_GAUGE / 2;
            for (var piece : components(mesh)) {
                double x = (piece.min[0] + piece.max[0]) / 2;
                Kind kind;
                if (piece.rail() && Math.abs(Math.abs(x) - gauge) < .12 && Math.abs(piece.max[1]) < .015) {
                    kind = x < 0 ? Kind.LEFT : Kind.RIGHT;
                } else if (piece.min[0] < -gauge && piece.max[0] > gauge && piece.max[1] < -.03) {
                    if (piece.span(2) >= .48) kind = Kind.BED;
                    else if (piece.span(1) > .02 && piece.span(1) < .4) kind = Kind.SLEEPER;
                    else continue;
                } else if (seat(piece, x)) {
                    // Slab track can have two separate rail seats instead of a transverse tie.
                    kind = x < 0 ? Kind.LEFT_SEAT : Kind.RIGHT_SEAT;
                } else if (piece.min[2] <= -.25 && piece.max[2] >= .25
                        && (piece.max[0] < 0 || piece.min[0] > 0)) {
                    // Longitudinal plinths and parapets move with the complete slab.
                    kind = Kind.STRIP;
                } else continue;
                result.add(new Span(kind, piece.min[2], piece.max[2], Math.max(-piece.min[0], piece.max[0])));
            }
            return List.copyOf(result);
        }

        private static Sleepers rows(List<Span> all) {
            all.sort(Comparator.comparingDouble(Span::start));
            int rows = 0;
            double first = 0, width = 0, halfLength = 0;
            for (var span : all) if (span.kind() == Kind.SLEEPER) {
                double center = (span.start() + span.end()) / 2;
                if (rows == 0) first = center;
                if (Math.abs(center - first - .5 * rows) > .001) return null;
                width = Math.max(width, span.end() - span.start());
                halfLength = Math.max(halfLength, span.halfLength());
                rows++;
            }
            return rows == 0 || width >= .49 ? null : new Sleepers(rows, first, width, halfLength);
        }

        public RailModuleLayout.Module fit(List<Source> sources) {
            var all = new ArrayList<Span>();
            for (var source : sources) all.addAll(spans.get(source.mesh()));
            var sleepers = rows(all);
            boolean slab = sleepers == null;
            for (var source : sources) {
                if (!recognized(source, slab) && sources.stream().noneMatch(other ->
                        other.part().equals(source.part()) && recognized(other, slab))) return null;
            }
            if (slab) return slabFit(all);
            double period = sleepers.count() * .5, offset = sleepers.first() + (sleepers.count() - 1) * .25;
            double coverage = Math.min(coverage(all, Kind.BED, offset),
                    Math.min(coverage(all, Kind.LEFT, offset), coverage(all, Kind.RIGHT, offset)));
            if (coverage < period - .0001) return null;
            return new RailModuleLayout.Module(sleepers.count(), offset, sleepers.width(), sleepers.halfLength(),
                    Math.clamp(coverage, period, period + .25));
        }

        // Seat and strip detection must not admit unrelated accessories on conventional track.
        private boolean recognized(Source source, boolean slab) {
            for (var span : spans.get(source.mesh())) {
                if (slab || span.kind() == Kind.LEFT || span.kind() == Kind.RIGHT
                        || span.kind() == Kind.SLEEPER || span.kind() == Kind.BED) return true;
            }
            return false;
        }

        // Only fit a complete repeated assembly. Never move a bridge or a seat on its own.
        private static RailModuleLayout.Module slabFit(List<Span> all) {
            double left = 0, right = 0, reach = coverage(all, Kind.BED, 0);
            for (var span : all) {
                switch (span.kind()) {
                    case SLEEPER -> { return null; }
                    case LEFT_SEAT -> left = Math.max(left, span.end() - span.start());
                    case RIGHT_SEAT -> right = Math.max(right, span.end() - span.start());
                    case STRIP -> reach = Math.min(reach, 2 * Math.min(-span.start(), span.end()));
                }
            }
            if (left == 0 || right == 0) return null;
            reach = Math.min(reach, Math.min(coverage(all, Kind.LEFT, 0), coverage(all, Kind.RIGHT, 0)));
            if (reach < .5 - .0001) return null;
            return new RailModuleLayout.Module(1, 0, Math.max(left, right), 0, Math.clamp(reach, .5, .75));
        }

        private static double coverage(List<Span> all, Kind kind, double offset) {
            double start = Double.POSITIVE_INFINITY, end = Double.NEGATIVE_INFINITY;
            for (var span : all) if (span.kind() == kind) {
                if (start == Double.POSITIVE_INFINITY) start = span.start();
                else if (span.start() > end + .0001) return 0;
                end = Math.max(end, span.end());
            }
            return 2 * Math.min(offset - start, end - offset);
        }
    }

    /** Measure the full model once, before any LOD simplification or gauge scaling. */
    static Fits moduleFit(List<ClientRailModelManager.Batch> batches, double period) {
        double halfGauge = RailDefinition.STANDARD_GAUGE / 2;
        var left = new ArrayList<Piece>();
        var right = new ArrayList<Piece>();
        var rows = new ArrayList<Piece>();
        double bed = Double.POSITIVE_INFINITY, leftSeat = 0, rightSeat = 0;
        var lowerRails = new ArrayList<Piece>();
        for (var batch : batches) {
            for (var piece : components(batch.mesh())) {
                double center = (piece.min[0] + piece.max[0]) / 2;
                if (piece.rail()) {
                    if (Math.abs(Math.abs(center) - halfGauge) >= .12) continue;
                    if (Math.abs(piece.max[1]) < .015) (center < 0 ? left : right).add(piece);
                    else lowerRails.add(piece);
                } else if (piece.min[0] < -halfGauge && piece.max[0] > halfGauge && piece.max[1] < -.03) {
                    if (piece.span(2) >= period * .8) {
                        bed = Math.min(bed, 2 * Math.min(-piece.min[2], piece.max[2]));
                    } else if (piece.span(2) < .48 && piece.span(1) > .02 && piece.span(1) < .4) {
                        rows.add(piece);
                    }
                } else if (seat(piece, center)) {
                    if (center < 0) leftSeat = Math.max(leftSeat, piece.span(2));
                    else rightSeat = Math.max(rightSeat, piece.span(2));
                }
            }
        }
        // A fastener can be the highest point. Use the rail classifier's full height
        // range only for ordinary track when a running rail is missing.
        boolean lower = left.isEmpty() || right.isEmpty();
        if (lower) for (var piece : lowerRails) (piece.max[0] < 0 ? left : right).add(piece);
        double coverage = Math.min(bed, Math.min(centeredRailLength(left), centeredRailLength(right)));
        if (Math.abs(coverage - period) < .0001) coverage = period;
        if (coverage < period) return null;

        boolean seats = rows.isEmpty();
        if (seats && (leftSeat == 0 || rightSeat == 0)) return null;
        rows.sort(Comparator.comparingDouble(piece -> piece.min[2]));
        int count = seats ? 1 : rows.size();
        double pitch = period / count, width = seats ? Math.max(leftSeat, rightSeat) : 0;
        double offset = 0, halfLength = 0;
        boolean centered = true;
        for (int i = 0; i < rows.size(); i++) {
            var piece = rows.get(i);
            double center = (piece.min[2] + piece.max[2]) / 2;
            double delta = center - ((i + .5) * pitch - period / 2);
            if (i == 0) offset = delta;
            centered &= Math.abs(delta) <= .0001;
            if (!centered && Math.abs(delta - offset) > .0001) return null;
            width = Math.max(width, piece.span(2));
            halfLength = Math.max(halfLength, Math.max(-piece.min[0], piece.max[0]));
        }
        if (width + .01 >= pitch || (!centered && 2 * Math.abs(offset) + width > pitch + .0001)) return null;
        var module = new RailModuleLayout.Module(count, centered ? 0 : offset, width, halfLength,
                Math.min(coverage, period + pitch / 2));
        var turnout = centered && !seats && !lower
                ? new ModuleFit(count, module.minimum(period, 0), module.coverage()) : null;
        return new Fits(module, turnout);
    }

    // A running rail may be split at a material boundary or at the middle of the module.
    private static double centeredRailLength(List<Piece> pieces) {
        if (pieces.isEmpty()) return 0;
        pieces.sort(Comparator.comparingDouble(piece -> piece.min[2]));
        double start = pieces.getFirst().min[2], end = start;
        for (var piece : pieces) {
            if (piece.min[2] > end + .0001) return 0;
            end = Math.max(end, piece.max[2]);
        }
        return 2 * Math.min(-start, end);
    }

    List<Source> resolve(List<Source> parts, RailMeshLod lod, double period, boolean fixedSnapshot) {
        var module = modules.computeIfAbsent(List.copyOf(parts), selection -> build(selection, lod, period));
        // A turnout script can draw the rails separately from a static bed or bridge.
        return fixedSnapshot || module.pairedRails() ? module.sources() : List.of();
    }

    private static Module build(List<Source> parts, RailMeshLod lod, double period) {
        var materials = new LinkedHashMap<Material, List<IndexedMesh>>();
        boolean left = false, right = false;
        long references = 0;
        for (var source : parts) {
            var mesh = source.mesh();
            var output = new Builder(mesh);
            for (var piece : components(mesh)) {
                float width = piece.span(0), height = piece.span(1), length = piece.span(2);
                boolean continuous = length >= period * .8;
                if (piece.rail()) {
                    left |= piece.max[0] < 0;
                    right |= piece.min[0] > 0;
                    // Keep running rails and each guard rail separate, even when they share a material.
                    piece.fitHead(mesh);
                    output.face(piece, 1, 1);
                    output.face(piece, 0, -1);
                    output.face(piece, 0, 1);
                } else if (!continuous && width > .85f && length < .48f && height < .4f
                        && piece.min[0] < 0 && piece.max[0] > 0 && piece.max[1] < -.03f) {
                    // Each sleeper has its own longitudinal interval. Never fill the gaps between them.
                    for (int axis = 0; axis < 3; axis++) {
                        output.face(piece, axis, -1);
                        output.face(piece, axis, 1);
                    }
                } else if (continuous || width > .65f || height > .35f) {
                    // Keep the authored ballast, girder, parapet and slab surfaces with their original UVs.
                    // Only drop repeating end caps on narrow strips, not the ends of the main girder.
                    output.copy(piece, continuous && width < .9f);
                }
            }
            if (output.indices.isEmpty()) continue;
            references += output.indices.size();
            materials.computeIfAbsent(new Material(source.texture(), source.doubleSided()), ignored -> new ArrayList<>())
                    .add(output.finish());
        }
        if (materials.isEmpty()) return new Module(List.of(), false);

        // The cost limit scales with the selected module, including all sleepers and script parts.
        long reduced = 0;
        for (var source : parts) reduced += lod.rigid(source.mesh()).indices().length;
        if (references * 10 > reduced * 7) return new Module(List.of(), false);
        var result = new ArrayList<Source>();
        materials.forEach((material, meshes) -> result.add(new Source("", material.texture(), material.doubleSided(),
                ClientRailModelManager.merge(meshes, 0))));
        return new Module(List.copyOf(result), left && right);
    }

    // Coincident vertices at UV and normal seams belong to the same physical piece.
    private record Position(int x, int y, int z) {}

    private static List<Piece> components(IndexedMesh mesh) {
        var vertices = mesh.vertices();
        var indices = mesh.indices();
        var positions = new HashMap<Position, Integer>();
        var parents = new int[mesh.colors().length];
        for (int i = 0; i < parents.length; i++) {
            int p = i * 8;
            var key = new Position(Math.round(vertices[p] * 10000), Math.round(vertices[p + 1] * 10000),
                    Math.round(vertices[p + 2] * 10000));
            var first = positions.putIfAbsent(key, i);
            parents[i] = first == null ? i : first;
        }
        for (int i = 0; i < indices.length; i += 3) {
            int a = root(parents, indices[i]);
            parents[root(parents, indices[i + 1])] = a;
            parents[root(parents, indices[i + 2])] = a;
        }
        var pieces = new LinkedHashMap<Integer, Piece>();
        for (int i = 0; i < indices.length; i += 3) {
            var piece = pieces.computeIfAbsent(root(parents, indices[i]), ignored -> new Piece());
            piece.faces.add(i);
            for (int k = 0; k < 3; k++) piece.include(vertices, indices[i + k] * 8);
        }
        return List.copyOf(pieces.values());
    }

    private static int root(int[] parents, int i) {
        while (i != parents[i]) {
            parents[i] = parents[parents[i]];
            i = parents[i];
        }
        return i;
    }

    private static final class Piece {
        final IntArrayList faces = new IntArrayList();
        final float[] min = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY};
        final float[] max = {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};

        void include(float[] vertices, int p) {
            for (int axis = 0; axis < 3; axis++) {
                min[axis] = Math.min(min[axis], vertices[p + axis]);
                max[axis] = Math.max(max[axis], vertices[p + axis]);
            }
        }

        float span(int axis) { return max[axis] - min[axis]; }

        boolean rail() {
            return Math.abs(max[1]) <= .035f && (max[0] < 0 || min[0] > 0)
                    && span(0) > .005f && span(0) < .28f && span(1) < .4f && span(2) > Math.max(.18f, span(0));
        }

        void fitHead(IndexedMesh mesh) {
            float left = Float.POSITIVE_INFINITY, right = Float.NEGATIVE_INFINITY;
            var v = mesh.vertices();
            for (int i = 0; i < faces.size(); i++) {
                for (int k = 0; k < 3; k++) {
                    int p = mesh.indices()[faces.getInt(i) + k] * 8;
                    if (v[p + 1] < max[1] - .012f) continue;
                    left = Math.min(left, v[p]);
                    right = Math.max(right, v[p]);
                }
            }
            if (right - left > .005f) {
                min[0] = left;
                max[0] = right;
            }
        }
    }

    private static final class Builder {
        final IndexedMesh mesh;
        final float[] v;
        final int[] remap;
        final FloatArrayList vertices = new FloatArrayList();
        final IntArrayList colors = new IntArrayList(), indices = new IntArrayList();

        Builder(IndexedMesh mesh) {
            this.mesh = mesh;
            v = mesh.vertices();
            remap = new int[mesh.colors().length];
            Arrays.fill(remap, -1);
        }

        void copy(Piece piece, boolean omitEnds) {
            int[] src = mesh.indices();
            for (int i = 0; i < piece.faces.size(); i++) {
                int offset = piece.faces.getInt(i);
                if (omitEnds) {
                    float z = v[src[offset] * 8 + 2];
                    if ((Math.abs(z - piece.min[2]) < .001f || Math.abs(z - piece.max[2]) < .001f)
                            && Math.abs(z - v[src[offset + 1] * 8 + 2]) < .001f
                            && Math.abs(z - v[src[offset + 2] * 8 + 2]) < .001f) continue;
                }
                for (int k = 0; k < 3; k++) {
                    int index = src[offset + k];
                    if (remap[index] < 0) {
                        remap[index] = colors.size();
                        vertices.addElements(vertices.size(), v, index * 8, 8);
                        colors.add(mesh.colors()[index]);
                    }
                    indices.add(remap[index]);
                }
            }
        }

        // Project the largest outward face of the same piece onto the box side, keeping its UV orientation.
        void face(Piece piece, int axis, int sign) {
            int u = (axis + 1) % 3, w = (axis + 2) % 3;
            if (piece.span(u) == 0 || piece.span(w) == 0) return;
            int[] src = mesh.indices();
            int best = -1;
            float area = 0, bestScore = 0;
            for (int i = 0; i < piece.faces.size(); i++) {
                int offset = piece.faces.getInt(i);
                int a = src[offset] * 8, b = src[offset + 1] * 8, c = src[offset + 2] * 8;
                float size = sign * ((v[b + u] - v[a + u]) * (v[c + w] - v[a + w])
                        - (v[b + w] - v[a + w]) * (v[c + u] - v[a + u]));
                // Prefer exposed tops over the wider foot or the dark recess under a rail fastener.
                float score = size;
                if (axis == 1 && sign > 0)
                    score /= 1 + 128 * (piece.max[1] - edge(a, b, c, 1, false));
                if (score > bestScore) {
                    bestScore = score;
                    best = offset;
                    area = size;
                }
            }
            if (best < 0) return;
            int a = src[best] * 8, b = src[best + 1] * 8, c = src[best + 2] * 8;
            int first = colors.size();
            for (int i = 0; i < 4; i++) {
                boolean highU = i == 1 || i == 2, highW = i >= 2;
                for (int j = 0; j < 3; j++) {
                    boolean high = j == axis ? sign > 0 : j == u ? highU : highW;
                    vertices.add(high ? piece.max[j] : piece.min[j]);
                }
                float du = edge(a, b, c, u, highU) - v[a + u];
                float dw = edge(a, b, c, w, highW) - v[a + w];
                float s = (du * (v[c + w] - v[a + w]) - dw * (v[c + u] - v[a + u])) / (sign * area);
                float t = (dw * (v[b + u] - v[a + u]) - du * (v[b + w] - v[a + w])) / (sign * area);
                for (int k = 3; k <= 4; k++) {
                    float uv = v[a + k] + (v[b + k] - v[a + k]) * s + (v[c + k] - v[a + k]) * t;
                    vertices.add(Math.clamp(uv, edge(a, b, c, k, false), edge(a, b, c, k, true)));
                }
                for (int j = 0; j < 3; j++) vertices.add(j == axis ? sign : 0);
                colors.add(mesh.colors()[src[best]]);
            }
            indices.add(first); indices.add(first + (sign > 0 ? 1 : 3)); indices.add(first + 2);
            indices.add(first); indices.add(first + 2); indices.add(first + (sign > 0 ? 3 : 1));
        }

        private float edge(int a, int b, int c, int k, boolean high) {
            return high ? Math.max(v[a + k], Math.max(v[b + k], v[c + k]))
                    : Math.min(v[a + k], Math.min(v[b + k], v[c + k]));
        }

        IndexedMesh finish() {
            return new IndexedMesh(vertices.toFloatArray(), colors.toIntArray(), indices.toIntArray());
        }
    }
}

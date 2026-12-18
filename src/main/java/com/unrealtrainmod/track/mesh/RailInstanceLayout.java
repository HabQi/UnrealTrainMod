/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.List;
import org.joml.Matrix4fc;

/** Immutable placements of one segment in one chunk. All detail levels use the same poses. */
public record RailInstanceLayout(TrackVector origin, double scale, List<Placement> placements) {
    public sealed interface Placement permits Chord, Rigid {}
    /** Keep world-space doubles until the vertex writer subtracts the chunk origin. */
    public record Chord(long module, TrackPose pose) implements Placement {}
    /** Frozen final matrix relative to this chunk's origin, including gauge scale. */
    public record Rigid(Matrix4fc transform) implements Placement {}

    /** The mesh and material belong to the selected LOD, not to individual placements. */
    public record Batch(RailInstanceLayout layout, RailTrackMeshBuilder.Source source, TrackMeshData.Bounds bounds) {
        public long triangles() {
            return (long)layout.placements.size() * (source.mesh().indices().length / 3);
        }
    }

    /** One complete chunk appearance. Chord materials share a layout, script selections can differ. */
    public record Group(List<Batch> batches, int placements, long sourceInstances) {
        public Group { batches = List.copyOf(batches); }
        public long triangles() {
            long total = 0;
            for (var batch : batches) total += batch.triangles();
            return total;
        }
        public long payloadBytes() {
            long bytes = 0;
            RailInstanceLayout previous = null;
            for (var batch : batches) {
                if (batch.layout != previous) bytes += batch.layout.payloadBytes();
                previous = batch.layout;
            }
            return bytes;
        }
    }

    public RailInstanceLayout {
        placements = List.copyOf(placements);
    }

    /** Numeric payload only: origin, scale, then module index and four vectors, curvature and gauge. */
    public long payloadBytes() {
        int bytes = !placements.isEmpty() && placements.getFirst() instanceof Rigid
                ? 16 * Float.BYTES : Long.BYTES + 14 * Double.BYTES;
        return 4L * Double.BYTES + (long)placements.size() * bytes;
    }
}

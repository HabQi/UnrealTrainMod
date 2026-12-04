/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import java.util.List;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import net.minecraft.world.level.ChunkPos;

/** Local-to-anchor transforms and immutable model references, never expanded world vertices. */
public record TrackPartSnapshot(List<Part> parts) {
    public TrackPartSnapshot { parts = List.copyOf(parts); }

    public static final class Part {
        private final Source source;
        private final boolean moving;
        private final Matrix4f transform;
        private final Long owner;
        private record Interpolation(Vector3f position, Vector3f scale, Quaternionf rotation) {}
        private Interpolation interpolation;

        public Part(Source source, Matrix4f matrix) { this(source, matrix, false); }

        public Part(Source source, Matrix4f matrix, boolean moving) {
            this(source, matrix, moving, null);
        }

        Part(Source source, Matrix4f matrix, boolean moving, Long owner) {
            this.moving = moving;
            if (!matrix.isFinite()) throw new IllegalArgumentException("Non-finite track part transform");
            this.source = source;
            this.owner = owner;
            transform = new Matrix4f(matrix);
        }

        private Interpolation interpolation() {
            if (interpolation != null) return interpolation;
            var position = transform.getTranslation(new Vector3f());
            var scale = transform.getScale(new Vector3f());
            // Preserve a reflected part when decomposing its matrix for interpolation.
            if (transform.determinant3x3() < 0) scale.x = -scale.x;
            var rotation = new Quaternionf();
            if (scale.x != 0 && scale.y != 0 && scale.z != 0) {
                new Matrix4f(transform).scale(1 / scale.x, 1 / scale.y, 1 / scale.z).getNormalizedRotation(rotation);
            }
            interpolation = new Interpolation(position, scale, rotation);
            return interpolation;
        }
        public Source source() { return source; }
        public boolean moving() { return moving; }
        public Matrix4f transform() { return transform; }
        long chunk(double anchorX, double anchorZ, Matrix4f pose) {
            return owner != null ? owner : ChunkPos.asLong((int)Math.floor((anchorX + pose.m30()) / 16),
                    (int)Math.floor((anchorZ + pose.m32()) / 16));
        }
    }

    public boolean matches(TrackPartSnapshot other) {
        if (other == null || parts.size() != other.parts.size()) return false;
        for (int i = 0; i < parts.size(); i++) {
            if (parts.get(i).source != other.parts.get(i).source) return false;
        }
        return true;
    }

    public Matrix4f interpolate(TrackPartSnapshot previous, int index, float fraction, Matrix4f result) {
        var current = parts.get(index);
        if (previous == null || fraction >= 1) return result.set(current.transform);
        var before = previous.parts.get(index);
        if (fraction <= 0) return result.set(before.transform);
        if (before.transform.equals(current.transform)) return result.set(current.transform);
        var a = before.interpolation(); var b = current.interpolation();
        var position = new Vector3f(a.position()).lerp(b.position(), fraction);
        var scale = new Vector3f(a.scale()).lerp(b.scale(), fraction);
        var rotation = new Quaternionf(a.rotation()).slerp(b.rotation(), fraction);
        return result.translationRotateScale(position, rotation, scale);
    }
}

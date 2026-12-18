/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Hint;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Kind;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Tool;
import com.unrealtrainmod.track.construction.TrackEndpointHints;
import com.unrealtrainmod.track.construction.TrackSnap;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** World-space guides only. The cubes never participate in picking or collision. */
final class TrackEndpointRenderer {
    private static final double HALF_SIZE = 0.15;
    private static final int RANGE_SQUARED = TrackEndpointHints.RANGE * TrackEndpointHints.RANGE;
    private static final int TRACK = 0x33FF33, TURNOUT = 0x3388FF, HOVER = 0xFF9900;
    private static final class Chunk {
        final List<Hint> nodes = new ArrayList<>();
        final BitSet ends = new BitSet();
        BitSet selectable;

        void append(List<Hint> hints) {
            for (var hint : hints) {
                if (hint.kind() != Kind.HIDDEN) ends.set(nodes.size());
                nodes.add(hint);
            }
        }
    }
    private final Map<Long, Chunk> chunks = new HashMap<>();
    private Tool tool = Tool.OFF;

    void accept(TrackEndpointHintsPayload payload) {
        tool = payload.tool();
        if (tool == Tool.OFF) clear();
        for (var change : payload.changes()) {
            long key = change.chunk();
            switch (change.update()) {
                case REPLACE -> {
                    if (change.hints().isEmpty()) chunks.remove(key);
                    else {
                        var chunk = new Chunk();
                        chunk.append(change.hints());
                        chunk.selectable = change.selectable();
                        chunks.put(key, chunk);
                    }
                }
                case APPEND -> chunks.get(key).append(change.hints());
                case ELIGIBILITY -> chunks.get(key).selectable = change.selectable();
            }
        }
    }

    void clear() { chunks.clear(); }

    Tool activeTool() {
        var mc = Minecraft.getInstance();
        return chunks.isEmpty() || mc.player == null || mc.level != ClientTrackCache.INSTANCE.world()
                ? Tool.OFF : TrackEndpointHints.held(mc.player);
    }

    void render(VertexConsumer lines, Vec3 camera, Tool held) {
        var mc = Minecraft.getInstance();
        var player = mc.player;
        UUID nearest = held == tool ? hovered(mc) : null;
        TrackVector hovered = null;
        var pose = new PoseStack();
        for (var chunk : chunks.values()) {
            for (int i = chunk.ends.nextSetBit(0); i >= 0; i = chunk.ends.nextSetBit(i + 1)) {
                var hint = chunk.nodes.get(i);
                var point = hint.point().position();
                if (player.distanceToSqr(point.x(), point.y(), point.z()) > RANGE_SQUARED || !loaded(mc.level, point)) continue;
                if (hint.point().nodeId().equals(nearest) && chunk.selectable.get(i)) hovered = point;
                else box(pose, lines, camera, point, hint.kind() == Kind.TRACK ? TRACK : TURNOUT);
            }
        }
        // Draw the winning node last even if another unconnected node shares the same coordinates.
        if (hovered != null) box(pose, lines, camera, hovered, HOVER);
    }

    private UUID hovered(Minecraft mc) {
        var player = mc.player;
        if (mc.screen != null || !(mc.hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK
                || hit.getDirection() != Direction.UP) return null;
        var block = hit.getBlockPos();
        if (mc.level.getChunkSource().getChunkNow(block.getX() >> 4, block.getZ() >> 4) == null) return null;
        var location = hit.getLocation();
        // Remote use-on packets encode offsets from the block as floats. Local connections pass the hit directly.
        if (!player.connection.getConnection().isMemoryConnection()) {
            location = new Vec3((double)block.getX() + (float)(location.x - block.getX()),
                    (double)block.getY() + (float)(location.y - block.getY()),
                    (double)block.getZ() + (float)(location.z - block.getZ()));
        }
        if (!TrackSnap.withinReach(player, block, location)) return null;
        var target = TrackSnap.target(location);
        if (!loaded(mc.level, target)) return null;
        var snap = new TrackSnap(target);
        snap.forEachChunk(key -> {
            var chunk = chunks.get(key);
            if (chunk != null) for (var hint : chunk.nodes) snap.consider(hint.point().nodeId(), hint.point().position());
        });
        return snap.nearest();
    }

    private static boolean loaded(ClientLevel level, TrackVector point) {
        return TrackSnap.inBounds(level, point)
                && level.getChunkSource().getChunkNow((int)Math.floor(point.x() / 16), (int)Math.floor(point.z() / 16)) != null;
    }

    private static void box(PoseStack pose, VertexConsumer lines, Vec3 camera, TrackVector point, int color) {
        double x = point.x() - camera.x, y = point.y() - camera.y, z = point.z() - camera.z;
        LevelRenderer.renderLineBox(pose, lines, x - HALF_SIZE, y - HALF_SIZE, z - HALF_SIZE,
                x + HALF_SIZE, y + HALF_SIZE, z + HALF_SIZE,
                (color >> 16) / 255f, (color >> 8 & 255) / 255f, (color & 255) / 255f, 1);
    }
}

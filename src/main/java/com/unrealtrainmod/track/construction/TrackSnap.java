/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.geometry.TrackProjection;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.UUID;
import java.util.function.LongConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** The closest node wins before any tool-specific checks, including when it cannot be used. */
public final class TrackSnap {
    private static final double RADIUS = 0.75;
    private final TrackVector target;
    private double best = RADIUS * RADIUS;
    private UUID nearest;

    public TrackSnap(TrackVector target) { this.target = target; }

    public static TrackVector target(Vec3 hit) {
        return new TrackVector(hit.x, hit.y + TrackPlacementGeometry.DEFAULT_RAIL_SURFACE_OFFSET, hit.z);
    }

    public static boolean withinReach(Player player, BlockPos block, Vec3 hit) {
        double reach = player.blockInteractionRange();
        return player.canInteractWithBlock(block, 0) && player.getEyePosition().distanceToSqr(hit) <= reach * reach;
    }

    public static boolean inBounds(Level level, TrackVector point) {
        return Double.isFinite(point.x()) && Double.isFinite(point.y()) && Double.isFinite(point.z())
                && point.y() >= level.getMinBuildHeight() && point.y() < level.getMaxBuildHeight()
                && level.getWorldBorder().isWithinBounds(point.x(), point.z());
    }

    public void consider(UUID id, TrackVector position) {
        double distance = TrackProjection.squaredDistance(position, target);
        if (distance < best || distance == best && (nearest == null || id.compareTo(nearest) < 0)) {
            nearest = id;
            best = distance;
        }
    }

    public UUID nearest() { return nearest; }

    public void forEachChunk(LongConsumer visit) {
        int minX = (int)Math.floor((target.x() - RADIUS) / 16), maxX = (int)Math.floor((target.x() + RADIUS) / 16);
        int minZ = (int)Math.floor((target.z() - RADIUS) / 16), maxZ = (int)Math.floor((target.z() + RADIUS) / 16);
        for (long x = minX; x <= maxX; x++) {
            for (long z = minZ; z <= maxZ; z++) {
                visit.accept(ChunkPos.asLong((int)x, (int)z));
            }
        }
    }

    TrackPlacementEndpoint resolve(TrackGraph graph) {
        forEachChunk(key -> graph.forEachNodeInChunk(key, node -> consider(node.id(), node.position())));
        return new TrackPlacementEndpoint(nearest, nearest == null ? target : graph.node(nearest).position());
    }
}

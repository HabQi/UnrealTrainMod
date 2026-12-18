/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.ServerConfig;
import com.unrealtrainmod.entity.TrainEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;

/** Read-only queries against the existing server view. No ticket ownership or chunk requests. */
final class TrainChunkView {
    private final ServerLevel level;

    TrainChunkView(ServerLevel level) {
        this.level = level;
    }

    void notifyNearby(TrainConsist train, Component message) {
        int distance = ServerConfig.CHUNK_NOTIFICATION_DISTANCE.get();
        for (var player : level.players()) {
            if (nearby(train, player, distance)) player.displayClientMessage(message, true);
        }
    }

    private boolean nearby(TrainConsist train, ServerPlayer player, int distance) {
        if (!player.isAlive() || player.isSpectator()) return false;
        for (var car : train.cars()) {
            if (level.getEntity(car.entityId()) instanceof TrainEntity entity && !entity.isRemoved()
                    && entity.getBoundingBox().distanceToSqr(player.position()) <= distance * distance) return true;
        }
        return false;
    }

    boolean entitiesReady(ChunkPos pos) {
        return ticking(pos.x, pos.z) && level.areEntitiesLoaded(pos.toLong());
    }

    /** Use the outer tracking ring only on exit to avoid alternating at the view boundary. */
    boolean watched(AABB area, boolean entering) {
        if (level.players().isEmpty()) return false;
        var range = new ChunkRange(area);
        for (var player : level.players()) {
            var view = player.getChunkTrackingView();
            for (int x = range.minX; x <= range.maxX; x++) {
                for (int z = range.minZ; z <= range.maxZ; z++) {
                    if (view.contains(x, z, !entering)) return true;
                }
            }
        }
        return false;
    }

    private record ChunkRange(int minX, int maxX, int minZ, int maxZ) {
        ChunkRange(AABB bounds) {
            this((int) Math.floor(bounds.minX / 16), (int) Math.floor(Math.nextDown(bounds.maxX) / 16),
                    (int) Math.floor(bounds.minZ / 16), (int) Math.floor(Math.nextDown(bounds.maxZ) / 16));
        }
    }

    boolean insideWorld(AABB bounds) {
        var border = level.getWorldBorder();
        return bounds.minY >= level.getMinBuildHeight() && bounds.maxY <= level.getMaxBuildHeight()
                && bounds.minX >= border.getMinX() && bounds.maxX <= border.getMaxX()
                && bounds.minZ >= border.getMinZ() && bounds.maxZ <= border.getMaxZ();
    }

    boolean ready(AABB bounds) {
        if (!insideWorld(bounds)) return false;
        var range = new ChunkRange(bounds);
        for (int x = range.minX; x <= range.maxX; x++) {
            for (int z = range.minZ; z <= range.maxZ; z++) {
                if (!ticking(x, z)) return false;
            }
        }
        return true;
    }

    private boolean ticking(int x, int z) {
        return level.getChunkSource().hasChunk(x, z)
                && level.isPositionEntityTicking(new BlockPos(x << 4, level.getMinBuildHeight(), z << 4));
    }
}

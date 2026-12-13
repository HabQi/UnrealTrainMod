/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.track.assembly.TrackReservationManager;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Server-thread only. Each consist owns its footprint, overlapping consists share a single level ticket. */
final class TrainChunkTickets {
    private static final Logger LOGGER = LoggerFactory.getLogger(TrainChunkTickets.class);
    private static final TicketType<ChunkPos> TICKET =
            TicketType.create("unrealtrainmod_consist", Comparator.comparingLong(ChunkPos::toLong));
    // Region ticket distance is measured from FULL (33) to ENTITY_TICKING (31).
    private static final int TICKET_DISTANCE = 2;
    private static final int NEARBY_DISTANCE = 48;
    private static final int RELEASE_DELAY = 200;
    private static final int OPERATION_TICKS = 200;
    private static final int MAX_PER_TRAIN = 128;
    private static final int MAX_PER_LEVEL = 512;

    private static final class Lease {
        LongOpenHashSet chunks = new LongOpenHashSet();
        long expires;
        boolean dirty = true;
        boolean limited;
    }

    private final ServerLevel level;
    private final Map<UUID, Lease> leases = new HashMap<>();
    // One operation per consist. A two-consist request shares a deadline and is cancelled as a unit.
    private record Operation(Map<UUID, LongOpenHashSet> coverage, long expires) {}
    private final Map<UUID, Operation> operations = new HashMap<>();
    private Long2IntOpenHashMap owners = new Long2IntOpenHashMap();
    private LongOpenHashSet scratch = new LongOpenHashSet();

    TrainChunkTickets(ServerLevel level) {
        this.level = level;
    }

    void moved(UUID trainId) {
        var lease = leases.get(trainId);
        if (lease != null) lease.dirty = true;
    }

    void update(TrainConsist train, boolean scanNearby) {
        update(train, scanNearby, null);
    }

    /** A recovery supplies its complete coverage, including origins with no live entity yet. */
    void update(TrainConsist train, boolean scanNearby, List<AABB> recoveryAreas) {
        long now = level.getGameTime();
        var lease = leases.get(train.id());
        if (!level.players().isEmpty() && (train.running() || scanNearby && nearby(train))) {
            if (lease == null) {
                lease = new Lease();
                leases.put(train.id(), lease);
            }
            lease.expires = now + RELEASE_DELAY;
        }
        if (lease == null) return;
        if (now >= lease.expires) {
            releaseBase(train.id());
            return;
        }
        if (lease.limited ? !scanNearby : !lease.dirty) return;
        lease.dirty = false;
        scratch.clear();
        if (recoveryAreas != null) {
            for (var bounds : recoveryAreas) if (!collect(train.id(), lease, bounds)) return;
        } else {
            for (var car : train.cars()) {
                if (!(level.getEntity(car.entityId()) instanceof TrainEntity entity) || entity.isRemoved()) {
                    release(train.id());
                    return;
                }
                if (!collect(train.id(), lease, TrackReservationManager.area(entity))) return;
            }
        }
        if (!scratch.equals(lease.chunks)) replace(train.id(), lease);
    }

    private boolean collect(UUID id, Lease lease, AABB bounds) {
        if (!insideWorld(bounds)) {
            release(id);
            return false;
        }
        if (!include(scratch, bounds)) {
            limit(id, lease, MAX_PER_TRAIN);
            return false;
        }
        return true;
    }

    private static boolean include(LongOpenHashSet chunks, AABB bounds) {
        var range = new ChunkRange(bounds);
        for (int x = range.minX; x <= range.maxX; x++) {
            for (int z = range.minZ; z <= range.maxZ; z++) {
                chunks.add(ChunkPos.asLong(x, z));
                if (chunks.size() > MAX_PER_TRAIN) return false;
            }
        }
        return true;
    }

    private void replace(UUID id, Lease lease) {
        var operation = operations.get(id);
        if (operation != null && (!fitsTrain(scratch, operation.coverage().get(id)) || !fitsLevel(lease))) {
            // A moving train's current footprint takes priority over its previous preview.
            finishOperation(id);
        }
        if (!fitsLevel(lease)) {
            limit(id, lease, MAX_PER_LEVEL);
            return;
        }
        lease.limited = false;
        for (long pos : lease.chunks) if (!scratch.contains(pos)) drop(pos);
        for (long pos : scratch) if (!lease.chunks.contains(pos)) retain(pos);
        var previous = lease.chunks;
        lease.chunks = scratch;
        scratch = previous;
    }

    private boolean fitsLevel(Lease lease) {
        if (owners.size() + scratch.size() <= MAX_PER_LEVEL) return true;
        int total = owners.size();
        for (long pos : scratch) if (!owners.containsKey(pos)) total++;
        for (long pos : lease.chunks) if (!scratch.contains(pos) && owners.get(pos) == 1) total--;
        return total <= MAX_PER_LEVEL;
    }

    private static boolean fitsTrain(LongOpenHashSet base, LongOpenHashSet extra) {
        int size = base.size();
        for (long pos : extra) if (!base.contains(pos) && ++size > MAX_PER_TRAIN) return false;
        return true;
    }

    /** Validate the entire request before retaining anything. No action or player reference is queued. */
    StopReason requestOperation(Map<UUID, List<AABB>> areas) {
        var coverage = new HashMap<UUID, LongOpenHashSet>();
        for (var entry : areas.entrySet()) {
            var chunks = new LongOpenHashSet();
            for (var bounds : entry.getValue()) {
                if (!insideWorld(bounds)) return StopReason.INVALID_POSITION;
                if (!include(chunks, bounds)) return StopReason.OPERATION_CHUNK_LIMIT;
            }
            var base = leases.get(entry.getKey());
            if (base != null && !fitsTrain(base.chunks, chunks)) return StopReason.OPERATION_CHUNK_LIMIT;
            coverage.put(entry.getKey(), chunks);
        }
        var request = new Operation(coverage, level.getGameTime() + OPERATION_TICKS);
        var current = operations.get(coverage.keySet().iterator().next());
        if (current != null && current.coverage().equals(coverage)) {
            for (UUID id : coverage.keySet()) operations.put(id, request);
            return StopReason.OPERATION_LOADING;
        }
        // Simulate replacing the old requests, counting a shared coupling request only once.
        var remaining = new Long2IntOpenHashMap(owners);
        var replaced = new HashSet<Operation>();
        for (UUID id : areas.keySet()) {
            var old = operations.get(id);
            if (old == null || !replaced.add(old)) continue;
            for (var chunks : old.coverage().values()) {
                for (long pos : chunks) if (remaining.addTo(pos, -1) == 1) remaining.remove(pos);
            }
        }
        for (var chunks : coverage.values()) {
            for (long pos : chunks) remaining.addTo(pos, 1);
        }
        if (remaining.size() > MAX_PER_LEVEL) return StopReason.OPERATION_CHUNK_LIMIT;
        // Apply only the difference. Release first so replacing a request never exceeds the budget.
        for (long pos : owners.keySet()) if (!remaining.containsKey(pos)) removeTicket(pos);
        for (long pos : remaining.keySet()) if (!owners.containsKey(pos)) addTicket(pos);
        owners = remaining;
        for (var old : replaced) for (UUID id : old.coverage().keySet()) operations.remove(id);
        for (UUID id : areas.keySet()) operations.put(id, request);
        return StopReason.OPERATION_LOADING;
    }

    void finishOperation(UUID id) {
        var request = operations.get(id);
        if (request == null) return;
        for (var entry : request.coverage().entrySet()) {
            operations.remove(entry.getKey());
            for (long pos : entry.getValue()) drop(pos);
        }
    }

    void expireOperations() {
        long now = level.getGameTime();
        for (var it = operations.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            if (entry.getValue().expires() > now) continue;
            for (long pos : entry.getValue().coverage().get(entry.getKey())) drop(pos);
            it.remove();
        }
    }

    boolean nearby(TrainConsist train) {
        for (var player : level.players()) if (nearby(train, player)) return true;
        return false;
    }

    void notifyNearby(TrainConsist train, Component message) {
        for (var player : level.players()) {
            if (nearby(train, player)) player.displayClientMessage(message, true);
        }
    }

    private boolean nearby(TrainConsist train, ServerPlayer player) {
        if (!player.isAlive() || player.isSpectator()) return false;
        for (var car : train.cars()) {
            if (level.getEntity(car.entityId()) instanceof TrainEntity entity && !entity.isRemoved()
                    && entity.getBoundingBox().distanceToSqr(player.position()) <= NEARBY_DISTANCE * NEARBY_DISTANCE) return true;
        }
        return false;
    }

    boolean active(UUID id) { return leases.containsKey(id) || operations.containsKey(id); }

    boolean awaitingBudget(UUID id) {
        var lease = leases.get(id);
        return lease != null && lease.limited;
    }

    boolean entitiesReady(ChunkPos pos) {
        return ticking(pos.x, pos.z) && level.areEntitiesLoaded(pos.toLong());
    }

    private void limit(UUID id, Lease lease, int limit) {
        if (!lease.limited) LOGGER.warn("Consist {} exceeds chunk ticket budget ({})", id, limit);
        lease.limited = true;
        for (long pos : lease.chunks) drop(pos);
        lease.chunks.clear();
    }

    void release(UUID id) {
        finishOperation(id);
        releaseBase(id);
    }

    private void releaseBase(UUID id) {
        var lease = leases.remove(id);
        if (lease == null) return;
        for (long pos : lease.chunks) drop(pos);
    }

    private void retain(long pos) {
        if (owners.addTo(pos, 1) == 0) addTicket(pos);
    }

    private void addTicket(long pos) {
        var chunk = new ChunkPos(pos);
        level.getChunkSource().addRegionTicket(TICKET, chunk, TICKET_DISTANCE, chunk);
    }

    private void drop(long pos) {
        if (owners.addTo(pos, -1) != 1) return;
        owners.remove(pos);
        removeTicket(pos);
    }

    private void removeTicket(long pos) {
        var chunk = new ChunkPos(pos);
        level.getChunkSource().removeRegionTicket(TICKET, chunk, TICKET_DISTANCE, chunk);
    }

    void close() {
        for (UUID id : List.copyOf(operations.keySet())) finishOperation(id);
        for (var lease : leases.values()) {
            for (long pos : lease.chunks) drop(pos);
        }
        leases.clear();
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

    /** Read-only, including speculative moves. A ticket request does not imply that the chunk is ready. */
    StopReason areaFailure(AABB bounds) {
        if (!insideWorld(bounds)) return StopReason.INVALID_POSITION;
        var range = new ChunkRange(bounds);
        for (int x = range.minX; x <= range.maxX; x++) {
            for (int z = range.minZ; z <= range.maxZ; z++) {
                if (!ticking(x, z)) return StopReason.UNLOADED_AREA;
            }
        }
        return null;
    }

    private boolean ticking(int x, int z) {
        return level.getChunkSource().hasChunk(x, z)
                && level.isPositionEntityTicking(new BlockPos(x << 4, level.getMinBuildHeight(), z << 4));
    }
}

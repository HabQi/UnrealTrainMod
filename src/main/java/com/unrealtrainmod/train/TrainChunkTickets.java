/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import com.unrealtrainmod.ServerConfig;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.assembly.TrackReservationManager;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;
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
    private int activationDistance = ServerConfig.CHUNK_ACTIVATION_DISTANCE.get();
    private int releaseDelay = ServerConfig.CHUNK_RELEASE_DELAY_TICKS.get();
    private int operationTicks = ServerConfig.CHUNK_OPERATION_TICKS.get();
    private int maxPerTrain = ServerConfig.MAX_CHUNKS_PER_TRAIN.get();
    private int maxPerLevel = ServerConfig.MAX_CHUNKS_PER_LEVEL.get();

    private enum Limit { TRAIN, LEVEL }

    private static final class Lease {
        LongOpenHashSet chunks = new LongOpenHashSet();
        long lastActive;
        boolean retained;
        boolean dirty = true;
        Limit limit;
    }

    private final ServerLevel level;
    private final Map<UUID, Lease> leases = new HashMap<>();
    // One operation per consist. A two-consist request shares a deadline and is cancelled as a unit.
    private record Operation(Map<UUID, LongOpenHashSet> coverage, long requestedAt) {}
    private final Map<UUID, Operation> operations = new HashMap<>();
    // Mandatory references are budgeted before any disposable movement coverage.
    private Long2IntOpenHashMap owners = new Long2IntOpenHashMap();
    private final Map<UUID, TrainLookahead> previews = new TreeMap<>();
    private final Map<UUID, LongOpenHashSet> waiting = new TreeMap<>();
    private final Map<UUID, Allocation> movement = new HashMap<>();
    private LongOpenHashSet issued = new LongOpenHashSet();
    private boolean changed;
    private LongOpenHashSet scratch = new LongOpenHashSet();

    TrainChunkTickets(ServerLevel level) {
        this.level = level;
    }

    /** Apply server config on the level thread. Existing deadlines stay relative to the last real request. */
    boolean beginTick(Map<UUID, TrainConsist> trains) {
        int distance = ServerConfig.CHUNK_ACTIVATION_DISTANCE.get();
        int delay = ServerConfig.CHUNK_RELEASE_DELAY_TICKS.get();
        int trainLimit = ServerConfig.MAX_CHUNKS_PER_TRAIN.get();
        int levelLimit = ServerConfig.MAX_CHUNKS_PER_LEVEL.get();
        boolean rescan = activationDistance != distance || releaseDelay != delay;
        activationDistance = distance;
        releaseDelay = delay;
        operationTicks = ServerConfig.CHUNK_OPERATION_TICKS.get();
        expireOperations();
        if (maxPerTrain != trainLimit || maxPerLevel != levelLimit) {
            maxPerTrain = trainLimit;
            maxPerLevel = levelLimit;
            rebalance(trains);
            rescan = true;
        }
        return rescan || level.getGameTime() % 10 == 0;
    }

    /** Keep moving and waiting trains first, then the most recently active leases. Issue only the final delta. */
    private void rebalance(Map<UUID, TrainConsist> trains) {
        long now = level.getGameTime();
        for (var id : List.copyOf(leases.keySet())) {
            var lease = leases.get(id);
            if (now - lease.lastActive >= releaseDelay && !activated(trains.get(id), true)) releaseBase(id);
        }
        var ordered = new ArrayList<>(leases.keySet());
        ordered.sort(Comparator.<UUID>comparingInt(id -> {
            var train = trains.get(id);
            return train.needsMovementCoverage() ? 0 : 1;
        }).thenComparing(Comparator.<UUID>comparingLong(id -> leases.get(id).lastActive).reversed())
                .thenComparing(Comparator.naturalOrder()));
        var total = new LongOpenHashSet();
        for (var id : ordered) {
            var lease = leases.get(id);
            lease.dirty = true;
            if (lease.chunks.size() > maxPerTrain || !fits(total, lease.chunks, maxPerLevel)) {
                limit(id, lease, lease.chunks.size() > maxPerTrain ? Limit.TRAIN : Limit.LEVEL);
                // Only a hard cap reduction can force us to trim an already admitted footprint.
                var positions = lease.chunks.toLongArray();
                java.util.Arrays.sort(positions);
                int kept = 0;
                for (long pos : positions) {
                    if (kept < maxPerTrain && (total.contains(pos) || total.size() < maxPerLevel)) {
                        total.add(pos);
                        kept++;
                    } else {
                        lease.chunks.remove(pos);
                        drop(pos);
                    }
                }
            } else total.addAll(lease.chunks);
        }
        keepOperations(total, null);
        // Slices can have been cut short by the previous per-train cap.
        previews.clear();
        changed = true;
    }

    void moved(UUID trainId) {
        var lease = leases.get(trainId);
        if (lease != null) lease.dirty = true;
    }

    void update(TrainConsist train, boolean scanNearby) {
        update(train, scanNearby, null);
    }

    private boolean activated(TrainConsist train, boolean scanNearby) {
        return !level.players().isEmpty() && (train.needsMovementCoverage() || scanNearby && nearby(train));
    }

    /** A recovery supplies its complete coverage, including origins with no live entity yet. */
    void update(TrainConsist train, boolean scanNearby, List<AABB> recoveryAreas) {
        long now = level.getGameTime();
        var lease = leases.get(train.id());
        if (activated(train, scanNearby)) {
            if (lease == null) {
                lease = new Lease();
                leases.put(train.id(), lease);
            }
            lease.lastActive = now;
            lease.retained = false;
        } else if (lease != null && scanNearby) lease.retained = true;
        if (lease == null) return;
        if (now - lease.lastActive >= releaseDelay) {
            releaseBase(train.id());
            return;
        }
        if (!lease.dirty && !(lease.limit != null && scanNearby)) return;
        lease.dirty = false;
        var areas = recoveryAreas;
        if (areas == null) {
            areas = new ArrayList<>(train.cars().size());
            for (var car : train.cars()) {
                if (!(level.getEntity(car.entityId()) instanceof TrainEntity entity) || entity.isRemoved()) {
                    release(train.id());
                    return;
                }
                areas.add(TrackReservationManager.area(entity));
            }
        }
        scratch.clear();
        boolean oversized = false;
        for (var bounds : areas) {
            if (!insideWorld(bounds)) {
                release(train.id());
                return;
            }
            if (!oversized && include(scratch, bounds)) continue;
            // The collection stopped at the cap. Check the rest against the old lease, never a partial prefix.
            oversized = true;
            var range = new ChunkRange(bounds);
            for (long pos : lease.chunks) {
                int x = ChunkPos.getX(pos), z = ChunkPos.getZ(pos);
                if (x >= range.minX && x <= range.maxX && z >= range.minZ && z <= range.maxZ) scratch.add(pos);
            }
        }
        if (!oversized && replace(train.id(), lease, train.needsMovementCoverage())) return;
        limit(train.id(), lease, oversized ? Limit.TRAIN : Limit.LEVEL);
        for (var it = lease.chunks.iterator(); it.hasNext();) {
            long pos = it.nextLong();
            if (!scratch.contains(pos)) {
                it.remove();
                drop(pos);
            }
        }
    }

    boolean include(LongOpenHashSet chunks, AABB bounds) {
        var range = new ChunkRange(bounds);
        for (int x = range.minX; x <= range.maxX; x++) {
            for (int z = range.minZ; z <= range.maxZ; z++) {
                chunks.add(ChunkPos.asLong(x, z));
                if (chunks.size() > maxPerTrain) return false;
            }
        }
        return true;
    }

    /** Admit a committed move or command startup before its old coverage can be released. */
    boolean reserveFootprint(UUID id, List<AABB> areas, boolean commit) {
        scratch.clear();
        for (var area : areas) if (!include(scratch, area)) return false;
        var lease = leases.get(id);
        boolean fresh = lease == null;
        if (fresh) lease = new Lease();
        if (!commit) return fitsLevel(lease) || prioritizeFootprint(lease, true, false);
        if (!replace(id, lease, true)) return false;
        lease.lastActive = level.getGameTime();
        lease.retained = false;
        lease.dirty = false;
        if (fresh) leases.put(id, lease);
        return true;
    }

    private boolean replace(UUID id, Lease lease, boolean priority) {
        if (scratch.equals(lease.chunks)) {
            lease.limit = null;
            return true;
        }
        var operation = operations.get(id);
        if (!fitsLevel(lease) && !prioritizeFootprint(lease, priority, true)) return false;
        if (operation != null && !fits(scratch, operation.coverage().get(id), maxPerTrain)) finishOperation(id);
        lease.limit = null;
        for (long pos : lease.chunks) if (!scratch.contains(pos)) drop(pos);
        for (long pos : scratch) if (!lease.chunks.contains(pos)) retain(pos);
        var previous = lease.chunks;
        lease.chunks = scratch;
        scratch = previous;
        return true;
    }

    private boolean fitsLevel(Lease lease) {
        if (owners.size() + scratch.size() <= maxPerLevel) return true;
        int total = owners.size();
        for (long pos : scratch) if (!owners.containsKey(pos)) total++;
        for (long pos : lease.chunks) if (!scratch.contains(pos) && owners.get(pos) == 1) total--;
        return total <= maxPerLevel;
    }

    /** Under pressure, displace temporary operations first, then idle leases still in their release delay. */
    private boolean prioritizeFootprint(Lease replacing, boolean priority, boolean commit) {
        if (scratch.size() > maxPerLevel || !priority && operations.isEmpty()) return false;
        var total = new LongOpenHashSet(scratch);
        var idle = new ArrayList<UUID>();
        for (var entry : leases.entrySet()) {
            var lease = entry.getValue();
            if (lease == replacing) continue;
            if (priority && lease.retained) idle.add(entry.getKey());
            else total.addAll(lease.chunks);
            if (total.size() > maxPerLevel) return false;
        }
        if (!commit) return true;
        idle.sort(Comparator.<UUID>comparingLong(id -> leases.get(id).lastActive).reversed()
                .thenComparing(Comparator.naturalOrder()));
        for (var id : idle) {
            var chunks = leases.get(id).chunks;
            if (fits(total, chunks, maxPerLevel)) total.addAll(chunks);
            else releaseBase(id);
        }
        keepOperations(total, replacing);
        return true;
    }

    private void keepOperations(LongOpenHashSet total, Lease replacing) {
        var ordered = new ArrayList<>(operations.keySet());
        ordered.sort(Comparator.<UUID>comparingLong(id -> operations.get(id).requestedAt()).reversed()
                .thenComparing(Comparator.naturalOrder()));
        var seen = new HashSet<Operation>();
        for (var id : ordered) {
            var request = operations.get(id);
            if (request == null || !seen.add(request)) continue;
            var union = new LongOpenHashSet(total);
            boolean allowed = true;
            for (var entry : request.coverage().entrySet()) {
                var lease = leases.get(entry.getKey());
                var chunks = entry.getValue();
                if (chunks.size() > maxPerTrain || lease != null
                        && !fits(lease == replacing ? scratch : lease.chunks, chunks, maxPerTrain)) {
                    allowed = false;
                    break;
                }
                union.addAll(chunks);
            }
            if (allowed && union.size() <= maxPerLevel) total = union;
            else finishOperation(id);
        }
    }

    private static boolean fits(LongOpenHashSet base, LongOpenHashSet extra, int limit) {
        int size = base.size();
        if (size + extra.size() <= limit) return true;
        for (long pos : extra) if (!base.contains(pos) && ++size > limit) return false;
        return true;
    }

    private static void subtract(Long2IntOpenHashMap counts, LongOpenHashSet chunks) {
        for (long pos : chunks) if (counts.addTo(pos, -1) == 1) counts.remove(pos);
    }

    /** A shared operation disappears in full when either of its participants is replaced. */
    private Long2IntOpenHashMap withoutOperations(Iterable<UUID> ids, HashSet<Operation> replaced) {
        var remaining = new Long2IntOpenHashMap(owners);
        for (var id : ids) {
            var old = operations.get(id);
            if (old == null || !replaced.add(old)) continue;
            for (var chunks : old.coverage().values()) subtract(remaining, chunks);
        }
        return remaining;
    }

    boolean canMerge(UUID first, UUID second, List<AABB> finalAreas) {
        scratch.clear();
        for (var area : finalAreas) if (!include(scratch, area)) return false;
        if (owners.size() + scratch.size() <= maxPerLevel) return true;
        var ids = List.of(first, second);
        var remaining = withoutOperations(ids, new HashSet<>());
        for (var id : ids) {
            var lease = leases.get(id);
            if (lease != null) subtract(remaining, lease.chunks);
        }
        for (long pos : scratch) remaining.addTo(pos, 1);
        return remaining.size() <= maxPerLevel;
    }

    void merged(TrainConsist train, boolean inherit) {
        if (inherit) {
            var lease = new Lease();
            lease.lastActive = level.getGameTime();
            leases.put(train.id(), lease);
        }
        update(train, true);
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
            if (base != null && !fits(base.chunks, chunks, maxPerTrain)) return StopReason.OPERATION_CHUNK_LIMIT;
            coverage.put(entry.getKey(), chunks);
        }
        var request = new Operation(coverage, level.getGameTime());
        var current = operations.get(coverage.keySet().iterator().next());
        if (current != null && current.coverage().equals(coverage)) {
            for (UUID id : coverage.keySet()) operations.put(id, request);
            return StopReason.OPERATION_LOADING;
        }
        // Simulate replacing the old requests, counting a shared coupling request only once.
        var replaced = new HashSet<Operation>();
        var remaining = withoutOperations(areas.keySet(), replaced);
        for (var chunks : coverage.values()) {
            for (long pos : chunks) remaining.addTo(pos, 1);
        }
        if (remaining.size() > maxPerLevel) return StopReason.OPERATION_CHUNK_LIMIT;
        owners = remaining;
        changed = true;
        for (var old : replaced) for (UUID id : old.coverage().keySet()) operations.remove(id);
        for (UUID id : areas.keySet()) operations.put(id, request);
        reconcile();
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

    private void expireOperations() {
        long now = level.getGameTime();
        for (var it = operations.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            if (now - entry.getValue().requestedAt() < operationTicks) continue;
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
                    && entity.getBoundingBox().distanceToSqr(player.position()) <= activationDistance * activationDistance) return true;
        }
        return false;
    }

    boolean active(UUID id) { return leases.containsKey(id) || operations.containsKey(id); }

    boolean awaitingBudget(UUID id) {
        var lease = leases.get(id);
        return lease != null && lease.limit != null;
    }

    boolean entitiesReady(ChunkPos pos) {
        return ticking(pos.x, pos.z) && level.areEntitiesLoaded(pos.toLong());
    }

    private void limit(UUID id, Lease lease, Limit limit) {
        if (lease.limit != limit) LOGGER.warn("Consist {} exceeds {} chunk ticket budget ({})", id, limit,
                limit == Limit.TRAIN ? maxPerTrain : maxPerLevel);
        lease.limit = limit;
    }

    void release(UUID id) {
        clearMovement(id);
        finishOperation(id);
        releaseBase(id);
    }

    private void releaseBase(UUID id) {
        var lease = leases.remove(id);
        if (lease == null) return;
        for (long pos : lease.chunks) drop(pos);
    }

    private void retain(long pos) {
        owners.addTo(pos, 1);
        changed = true;
    }

    private void addTicket(long pos) {
        var chunk = new ChunkPos(pos);
        level.getChunkSource().addRegionTicket(TICKET, chunk, TICKET_DISTANCE, chunk);
    }

    private void drop(long pos) {
        if (owners.addTo(pos, -1) == 1) owners.remove(pos);
        changed = true;
    }

    private void removeTicket(long pos) {
        var chunk = new ChunkPos(pos);
        level.getChunkSource().removeRegionTicket(TICKET, chunk, TICKET_DISTANCE, chunk);
    }

    void close() {
        for (long pos : issued) removeTicket(pos);
        issued.clear();
        owners.clear();
        previews.clear();
        waiting.clear();
        movement.clear();
        operations.clear();
        leases.clear();
    }

    void clearMovement(UUID id) {
        if (previews.remove(id) != null) changed = true;
        if (waiting.remove(id) != null) changed = true;
    }

    void invalidatePreviews(Predicate<TrainRouteWindow> affected) {
        if (previews.values().removeIf(preview -> affected.test(preview.window()))) changed = true;
    }

    void waitForStep(TrainConsist train, List<AABB> areas) {
        if (level.players().isEmpty()) return;
        var id = train.id();
        var chunks = new LongOpenHashSet();
        for (var area : areas) {
            if (!include(chunks, area)) {
                // An empty step denotes an oversized request. Never allocate its incomplete prefix.
                chunks.clear();
                break;
            }
        }
        if (!chunks.equals(waiting.put(id, chunks))) changed = true;
    }

    void updatePreview(TrackGraph graph, TrainConsist train, int distance) {
        var id = train.id();
        // Keep the first step loaded through brake release, even with proactive lookahead disabled.
        boolean active = !level.players().isEmpty() && train.needsMovementCoverage();
        if (waiting.containsKey(id) && (train.blockedStep() == 0 || !train.requestingPower() || !active)) {
            waiting.remove(id);
            changed = true;
        }
        if (distance == 0 || !active
                || train.routeDirty() || train.window().refreshRequested()) {
            if (previews.remove(id) != null) changed = true;
            return;
        }
        var preview = previews.get(id);
        try {
            if (preview == null || !preview.reusable(train, distance)) {
                preview = new TrainLookahead(graph, train, distance);
                previews.put(id, preview);
                changed = true;
            }
            if (preview.update(train, this)) changed = true;
        } catch (IllegalArgumentException invalidRoute) {
            // A speculative extension cannot stop the live train.
            if (previews.remove(id) != null) changed = true;
        }
    }

    private static final class Allocation {
        final LongOpenHashSet chunks;
        final int footprint;
        final int beforeStep;
        int beforePreview;
        Limit limit;

        Allocation(UUID id, Lease lease, Operation operation) {
            chunks = lease == null ? new LongOpenHashSet() : new LongOpenHashSet(lease.chunks);
            footprint = chunks.size();
            if (operation != null) chunks.addAll(operation.coverage().get(id));
            beforeStep = beforePreview = chunks.size();
        }
    }

    private Allocation mandatory(UUID id) {
        return new Allocation(id, leases.get(id), operations.get(id));
    }

    private boolean allocate(LongOpenHashSet total, Allocation allocation, LongOpenHashSet layer) {
        if (layer.isEmpty() || !fits(allocation.chunks, layer, maxPerTrain)) allocation.limit = Limit.TRAIN;
        else if (!fits(total, layer, maxPerLevel)) allocation.limit = Limit.LEVEL;
        if (allocation.limit != null) return false;
        allocation.chunks.addAll(layer);
        total.addAll(layer);
        return true;
    }

    private record Pending(Allocation allocation, Iterator<TrainLookahead.Slice> slices) {}

    /** Near layers of every train precede farther ones. Never acquire a partial movement step. */
    void reconcile() {
        if (!changed) return;
        changed = false;
        var total = new LongOpenHashSet(owners.keySet());
        var pending = new ArrayList<Pending>();
        movement.clear();
        for (var entry : waiting.entrySet()) {
            var allocation = mandatory(entry.getKey());
            allocate(total, allocation, entry.getValue());
            allocation.beforePreview = allocation.chunks.size();
            movement.put(entry.getKey(), allocation);
        }
        for (var entry : previews.entrySet()) {
            var allocation = movement.computeIfAbsent(entry.getKey(), this::mandatory);
            if (allocation.limit == null) pending.add(new Pending(allocation, entry.getValue().slices().iterator()));
        }
        while (!pending.isEmpty()) {
            pending.removeIf(p -> !p.slices().hasNext() || !allocate(total, p.allocation(), p.slices().next().chunks()));
        }
        for (long pos : issued) if (!total.contains(pos)) removeTicket(pos);
        for (long pos : total) if (!issued.contains(pos)) addTicket(pos);
        issued = total;
    }

    /** Read the last allocation without acquiring tickets or accessing the chunk contents. */
    void describe(TrainConsist train, List<Component> lines) {
        String key = "commands.unrealtrainmod.train.chunks.";
        var id = train.id();
        var lease = leases.get(id);
        var operation = operations.get(id);
        var allocation = movement.get(id);
        if (allocation == null) allocation = mandatory(id);
        var chunks = allocation.chunks;
        int ready = 0;
        ChunkPos unready = null;
        for (long pos : chunks) {
            var chunk = new ChunkPos(pos);
            if (ticking(chunk.x, chunk.z)) ready++;
            else if (unready == null) unready = chunk;
        }
        lines.add(Component.translatable(key + "summary", chunks.size(), maxPerTrain, ready, chunks.size(),
                issued.size(), maxPerLevel));
        lines.add(Component.translatable(key + "coverage", allocation.footprint, allocation.beforeStep - allocation.footprint,
                allocation.beforePreview - allocation.beforeStep, chunks.size() - allocation.beforePreview));
        if (unready != null) lines.add(Component.translatable(key + "unready", unready.x, unready.z));
        if (!activated(train, true)) {
            if (lease != null && !lease.chunks.isEmpty()) {
                lines.add(Component.translatable(key + "retained", Math.max(0, releaseDelay - (level.getGameTime() - lease.lastActive))));
            } else if (level.players().isEmpty()) lines.add(Component.translatable(key + "empty_level"));
            else lines.add(Component.translatable(key + "outside", activationDistance));
        }
        if (operation != null) lines.add(Component.translatable(key + "operation",
                Math.max(0, operationTicks - (level.getGameTime() - operation.requestedAt()))));
        Limit limit = lease == null ? null : lease.limit;
        if (limit == null) limit = allocation.limit;
        var preview = previews.get(id);
        if (limit == null && preview != null && preview.limited()) limit = Limit.TRAIN;
        if (limit != null) lines.add(Component.translatable(key + (limit == Limit.TRAIN ? "train_limit" : "level_limit")));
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

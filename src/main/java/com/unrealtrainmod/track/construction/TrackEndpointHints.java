/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Change;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Hint;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Kind;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Tool;
import com.unrealtrainmod.network.payload.TrackEndpointHintsPayload.Update;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.neoforge.network.PacketDistributor;

/** Only changed chunks carry node coordinates. Eligibility follows each chunk's node order. */
public final class TrackEndpointHints {
    public static final int RANGE = 32;
    private static final int CHUNKS = RANGE / 16;
    private final Map<Long, Chunk> chunks = new HashMap<>();
    private final List<Change> changes = new ArrayList<>();
    private ChunkPos center;
    private long topology;
    private UUID draft;
    private Tool tool = Tool.OFF;

    public static Tool held(Player player) {
        var held = player.getMainHandItem();
        Tool tool = held.is(UnrealTrainMod.TRACK_BUILDER.get()) ? Tool.TRACK
                : held.is(UnrealTrainMod.TURNOUT_BUILDER.get()) ? Tool.TURNOUT : Tool.OFF;
        return tool != Tool.OFF && player.isAlive() && !player.isSpectator() && player.hasPermissions(2) ? tool : Tool.OFF;
    }

    public void chunkChanged(ChunkPos chunk) {
        if (center != null && nearby(chunk.x, chunk.z)) center = null;
    }

    private boolean nearby(int x, int z) {
        return Math.abs(x - center.x) <= CHUNKS && Math.abs(z - center.z) <= CHUNKS;
    }

    public void update(ServerPlayer player, TrackGraph graph, Set<Long> watched, Tool held) {
        boolean turnout = held == Tool.TURNOUT;
        UUID revision = turnout ? TurnoutConstructionManager.draftRevision(player) : TrackConstructionManager.draftRevision(player);
        boolean switched = tool != held;
        boolean selectionChanged = switched || !Objects.equals(draft, revision);
        boolean refresh = !player.chunkPosition().equals(center) || topology != graph.topologyRevision();
        if (!refresh && !selectionChanged) return;
        tool = held;
        draft = revision;
        if (refresh) {
            center = player.chunkPosition();
            topology = graph.topologyRevision();
            refreshChunks(graph, watched);
        }
        // A remote edit can also remove the selected start, outside the hint window.
        boolean recheck = selectionChanged || !turnout && draft != null;
        Predicate<TrackPlacementEndpoint> filter = null;
        for (var chunk : chunks.values()) {
            if (!chunk.changed && !recheck) continue;
            if (filter == null) filter = turnout ? TurnoutConstructionManager.snapFilter(player, graph)
                    : TrackConstructionManager.snapFilter(player, graph);
            chunk.sync(changes, filter);
        }
        if (!changes.isEmpty() || switched && !chunks.isEmpty()) flush(player);
    }

    private void refreshChunks(TrackGraph graph, Set<Long> watched) {
        chunks.keySet().removeIf(key -> {
            if (nearby(ChunkPos.getX(key), ChunkPos.getZ(key)) && watched.contains(key) && graph.nodeRevision(key) != 0) return false;
            changes.add(new Change(key, Update.REPLACE, List.of(), new BitSet()));
            return true;
        });
        for (int x = center.x - CHUNKS; x <= center.x + CHUNKS; x++) {
            for (int z = center.z - CHUNKS; z <= center.z + CHUNKS; z++) {
                long key = ChunkPos.asLong(x, z);
                long revision = graph.nodeRevision(key);
                if (revision == 0 || !watched.contains(key)) continue;
                var chunk = chunks.computeIfAbsent(key, Chunk::new);
                if (revision == chunk.revision) continue;
                chunk.revision = revision;
                var next = new ArrayList<Hint>();
                graph.forEachNodeInChunk(key, node -> next.add(new Hint(
                        new TrackPlacementEndpoint(node.id(), node.position()), kind(graph, node.id()))));
                chunk.changed = true;
                chunk.replace = !next.equals(chunk.hints);
                chunk.hints = next;
            }
        }
    }

    private static final class Chunk {
        final long key;
        long revision;
        List<Hint> hints = List.of();
        boolean changed, replace;
        final BitSet selectable = new BitSet();

        Chunk(long key) { this.key = key; }

        void sync(List<Change> changes, Predicate<TrackPlacementEndpoint> filter) {
            changed = false;
            if (replace) selectable.clear();
            boolean eligibilityChanged = false;
            for (int i = 0; i < hints.size(); i++) {
                var hint = hints.get(i);
                boolean allowed = hint.kind() != Kind.HIDDEN && filter.test(hint.point());
                if (selectable.get(i) != allowed) {
                    selectable.set(i, allowed);
                    eligibilityChanged = true;
                }
            }
            if (replace) {
                for (int i = 0; i < hints.size(); i += TrackEndpointHintsPayload.MAX_HINTS) {
                    int end = Math.min(i + TrackEndpointHintsPayload.MAX_HINTS, hints.size());
                    changes.add(new Change(key, i == 0 ? Update.REPLACE : Update.APPEND, hints.subList(i, end), selectable));
                }
                replace = false;
            } else if (eligibilityChanged) {
                changes.add(new Change(key, Update.ELIGIBILITY, List.of(), selectable));
            }
        }
    }

    private static Kind kind(TrackGraph graph, UUID id) {
        var connections = graph.connections(id);
        var owners = graph.assembliesAtPort(id);
        if (owners.isEmpty()) {
            return connections.size() == 1 && graph.assemblyForSegment(connections.getFirst().segmentId()) == null
                    ? Kind.TRACK : Kind.HIDDEN;
        }
        if (owners.size() != 1) return Kind.HIDDEN;
        for (var connection : connections) {
            if (graph.assemblyForSegment(connection.segmentId()) != owners.getFirst()) return Kind.HIDDEN;
        }
        return Kind.TURNOUT;
    }

    public void clear(ServerPlayer player) {
        if (!chunks.isEmpty()) send(player, Tool.OFF, List.of());
    }

    private void flush(ServerPlayer player) {
        int start = 0, count = 0;
        for (int i = 0; i < changes.size(); i++) {
            int size = changes.get(i).hints().size();
            if (count + size > TrackEndpointHintsPayload.MAX_HINTS || i - start == TrackEndpointHintsPayload.MAX_CHANGES) {
                send(player, tool, changes.subList(start, i));
                start = i;
                count = 0;
            }
            count += size;
        }
        send(player, tool, changes.subList(start, changes.size()));
        changes.clear();
    }

    private static void send(ServerPlayer player, Tool tool, List<Change> changes) {
        PacketDistributor.sendToPlayer(player, new TrackEndpointHintsPayload(player.serverLevel().dimension().location(), tool, changes));
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.item.RailPlacerItem;
import com.unrealtrainmod.network.payload.ConfirmQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload.Anchor;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload.Span;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackGraphException;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.block.TrackBlockManager;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.model.RailCatalog;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Server-owned open route drafts. All editing and placement take place on the server thread. */
public final class QuickTrackConstructionManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(QuickTrackConstructionManager.class);
    private static final double REACH = 64;
    private static final double MAX_LENGTH = 1024;
    private static final double DEFAULT_GAUGE = 1.435;
    private static final int MAX_HISTORY = 32;
    private static final Preview EMPTY = new Preview(List.of(), List.of(), DEFAULT_GAUGE, 0);
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private QuickTrackConstructionManager() {}

    public static void register(IEventBus bus) {
        bus.addListener(QuickTrackConstructionManager::playerTick);
        bus.addListener(QuickTrackConstructionManager::playerLoggedOut);
        bus.addListener(QuickTrackConstructionManager::playerCloned);
        bus.addListener(QuickTrackConstructionManager::playerChangedDimension);
        bus.addListener(QuickTrackConstructionManager::levelUnloaded);
        bus.addListener(QuickTrackConstructionManager::serverStopped);
    }

    static boolean hasDraft(ServerPlayer player) {
        var session = SESSIONS.get(player.getUUID());
        return session != null && session.matches(player);
    }

    static void cancel(ServerPlayer player) {
        if (hasDraft(player)) clear(player, Feedback.CANCELLED);
    }

    static void hintEdit(ServerPlayer player) {
        publish(player, session(player), Feedback.QUICK_SELECT_ANCHOR);
    }

    public static void use(ServerPlayer player) {
        if (!canUse(player)) return;
        var session = session(player);
        if (session != null && session.points.size() >= QuickTrackDraftPayload.MAX_ANCHORS) {
            publish(player, session, Feedback.QUICK_ANCHOR_LIMIT);
            return;
        }
        var target = target(player, session, ray(player, player.getLookAngle()));
        if (target == null) return;
        var blocks = blocks(player, session);
        if (blocks == null) return;
        if (session == null || session.points.isEmpty()) {
            var first = TrackConstructionManager.snap(blocks.graph(), target);
            if (internal(blocks.graph(), first)) {
                publish(player, session, Feedback.QUICK_INVALID_NODE);
                return;
            }
            if (!TrackConstructionManager.validPosition(player.serverLevel(), first.position())) {
                publish(player, session, Feedback.INVALID_POINT);
                return;
            }
        }
        if (session == null) {
            TrackConstructionManager.cancel(player);
            TurnoutConstructionManager.cancel(player);
            session = new Session(player);
            SESSIONS.put(player.getUUID(), session);
        }
        var next = new ArrayList<>(session.points);
        next.add(new Point(UUID.randomUUID(), target));
        change(player, blocks, session, next, session.selected);
    }

    public static void edit(ServerPlayer player, EditQuickTrackPayload payload) {
        if (!canUse(player)) return;
        var session = session(player);
        if (!matches(player, session, payload.dimension(), payload.revision())) {
            publish(player, session, Feedback.QUICK_STALE_DRAFT);
            return;
        }
        switch (payload.action()) {
            case AIM -> aim(player, session, payload);
            case DELETE -> {
                int index = selectedIndex(session, payload.selected());
                if (index < 0) {
                    publish(player, session, Feedback.QUICK_SELECT_ANCHOR);
                    return;
                }
                var blocks = blocks(player, session);
                if (blocks == null) return;
                var next = new ArrayList<>(session.points);
                next.remove(index);
                change(player, blocks, session, next, null);
            }
            case UNDO -> {
                if (session.undo.isEmpty()) {
                    publish(player, session, Feedback.QUICK_UNDO_EMPTY);
                    return;
                }
                var blocks = blocks(player, session);
                if (blocks == null) return;
                var previous = session.undo.removeLast();
                session.update(previous.points(), previous.selected());
                refresh(player, blocks, session);
            }
        }
    }

    private static void aim(ServerPlayer player, Session session, EditQuickTrackPayload payload) {
        if (!Float.isFinite(payload.pitch()) || Math.abs(payload.pitch()) > 90 || !Float.isFinite(payload.yaw())) return;
        var ray = ray(player, Vec3.directionFromRotation(payload.pitch(), Mth.wrapDegrees(payload.yaw())));
        UUID hit = anchorAt(session.preview.anchors(), ray);
        if (hit != null) {
            session.selected = hit;
            publish(player, session, Feedback.QUICK_SELECTED);
            return;
        }
        int index = selectedIndex(session, payload.selected());
        if (index < 0) {
            publish(player, session, Feedback.QUICK_SELECT_ANCHOR);
            return;
        }
        var target = target(player, session, ray);
        if (target == null) return;
        var previous = session.points.get(index);
        if (previous.raw().equals(target)) return;
        var blocks = blocks(player, session);
        if (blocks == null) return;
        var next = new ArrayList<>(session.points);
        next.set(index, new Point(previous.id(), target));
        change(player, blocks, session, next, previous.id());
    }

    public static void confirm(ServerPlayer player, ConfirmQuickTrackPayload payload) {
        if (!canUse(player)) return;
        var session = session(player);
        if (!matches(player, session, payload.dimension(), payload.revision())) {
            publish(player, session, Feedback.QUICK_STALE_DRAFT);
            return;
        }
        if (session.points.size() < 2) {
            publish(player, session, Feedback.QUICK_NEED_ANCHORS);
            return;
        }
        var blocks = blocks(player, session);
        if (blocks == null) return;
        var evaluated = evaluate(blocks, session.points);
        var previous = session.preview;
        session.preview = evaluated.preview();
        if (!previous.sameGeometry(session.preview)) {
            session.revision = UUID.randomUUID();
            publish(player, session, session.preview.feedback() == Feedback.QUICK_READY
                    ? Feedback.QUICK_STALE_DRAFT : session.preview.feedback());
            return;
        }
        if (session.preview.feedback() != Feedback.QUICK_READY) {
            publish(player, session, session.preview.feedback());
            return;
        }
        var selection = RailPlacerItem.selection(player.getMainHandItem());
        if (!selection.forOrdinaryTrack()) {
            publish(player, session, Feedback.MODEL_UNSUPPORTED);
            return;
        }
        if (RailCatalog.find(selection.modelId()) == null) {
            publish(player, session, selection.modelId() == null ? Feedback.QUICK_SELECT_MODEL : Feedback.MISSING_MODEL);
            return;
        }
        TrackGraph.PreparedRoute route;
        try {
            route = blocks.graph().prepareRoute(session.preview.anchors().stream().map(Anchor::endpoint).toList(),
                    evaluated.geometries(), session.preview.gauge(), selection.modelId().toString());
        } catch (IllegalArgumentException exception) {
            publish(player, session, Feedback.INVALID_GEOMETRY);
            return;
        }
        blocks.commitRoute(route, evaluated.footprint());
        clear(player, Feedback.QUICK_CREATED);
    }

    private static void change(ServerPlayer player, TrackBlockManager blocks, Session session, List<Point> points,
                               UUID selected) {
        if (session.undo.size() == MAX_HISTORY) session.undo.removeFirst();
        session.undo.addLast(new Edit(session.points, session.selected));
        session.update(points, selected);
        refresh(player, blocks, session);
    }

    private static void refresh(ServerPlayer player, TrackBlockManager blocks, Session session) {
        session.preview = evaluate(blocks, session.points).preview();
        publish(player, session, session.preview.feedback());
    }

    private static Evaluation evaluate(TrackBlockManager blocks, List<Point> points) {
        var graph = blocks.graph();
        var anchors = new ArrayList<Anchor>(points.size());
        for (int i = 0; i < points.size(); i++) {
            var point = points.get(i);
            var endpoint = i == 0 || i == points.size() - 1 ? TrackConstructionManager.snap(graph, point.raw())
                    : new TrackPlacementEndpoint(null, point.raw());
            anchors.add(new Anchor(point.id(), endpoint));
        }
        if (anchors.isEmpty()) return new Evaluation(EMPTY, List.of(), null);
        var first = anchors.getFirst().endpoint();
        var last = anchors.getLast().endpoint();
        double gauge = first.nodeId() != null ? graph.node(first.nodeId()).gauge()
                : last.nodeId() != null ? graph.node(last.nodeId()).gauge() : DEFAULT_GAUGE;
        if (anchors.size() == 1) return new Evaluation(new Preview(List.copyOf(anchors), List.of(), gauge, 0), List.of(), null);
        var solution = QuickTrackGeometry.solve(anchors.stream().map(anchor -> anchor.endpoint().position()).toList(),
                gauge, continuation(graph, first, true), continuation(graph, last, false));
        var spans = new ArrayList<Span>(solution.size());
        var geometries = new ArrayList<TrackGeometry>(solution.size());
        var checked = new ArrayList<TrackGeometry>(solution.size());
        double length = 0;
        for (int i = 0; i < solution.size(); i++) {
            var span = solution.get(i);
            var geometry = span.geometry();
            if (geometry != null) length += geometry.getLength();
            Feedback status = span.tooLong() ? Feedback.QUICK_SPAN_TOO_LONG
                    : geometry == null ? Feedback.INVALID_GEOMETRY : Feedback.READY;
            if (i == 0 && internal(graph, first)) status = Feedback.QUICK_INVALID_NODE;
            if (i == solution.size() - 1 && last.nodeId() != null) {
                if (internal(graph, last)) status = Feedback.QUICK_INVALID_NODE;
                else if (last.nodeId().equals(first.nodeId())) status = Feedback.SAME_NODE;
                else if (graph.node(last.nodeId()).gauge() != gauge) status = Feedback.GAUGE_MISMATCH;
            }
            if (status == Feedback.READY && length > MAX_LENGTH) status = Feedback.QUICK_ROUTE_TOO_LONG;
            spans.add(new Span(geometry == null ? null : TrackGeometryDefinition.from(geometry), status));
            geometries.add(geometry);
            checked.add(status == Feedback.READY ? geometry : null);
        }
        var footprint = blocks.checkRoute(checked);
        footprint.failures().forEach((i, reason) -> spans.set(i, new Span(spans.get(i).geometry(), switch (reason) {
            case UNLOADED_VOLUME -> Feedback.UNLOADED_VOLUME;
            case VOLUME_TOO_LARGE -> Feedback.QUICK_FOOTPRINT_LIMIT;
            case VEHICLE_PRESENT -> Feedback.VEHICLE_PRESENT;
            case INVALID_POSITION -> Feedback.INVALID_POINT;
            default -> Feedback.INVALID_GEOMETRY;
        })));
        return new Evaluation(new Preview(List.copyOf(anchors), List.copyOf(spans), gauge, length), geometries, footprint);
    }

    private static boolean internal(TrackGraph graph, TrackPlacementEndpoint endpoint) {
        return endpoint.nodeId() != null && graph.isAssemblyInternalNode(endpoint.nodeId());
    }

    private static QuickTrackGeometry.End continuation(TrackGraph graph, TrackPlacementEndpoint endpoint, boolean start) {
        if (endpoint.nodeId() == null || internal(graph, endpoint)) return QuickTrackGeometry.End.AUTOMATIC;
        var outward = TrackConstructionManager.outwardHorizontal(graph, endpoint);
        var direction = outward == null || start ? outward : new TrackVector(-outward.x(), 0, -outward.z());
        if (TrackConstructionManager.flatPort(graph, endpoint)) return new QuickTrackGeometry.End(direction, 0);
        var vertical = TrackConstructionManager.inferVertical(graph, endpoint, 1);
        return new QuickTrackGeometry.End(direction,
                direction == null || vertical == null ? Double.NaN : vertical.gradeAlong(direction) / 1000);
    }

    private static Ray ray(ServerPlayer player, Vec3 direction) {
        var level = player.serverLevel();
        var eye = player.getEyePosition();
        var end = eye.add(direction.normalize().scale(REACH));
        var context = new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player);
        BlockHitResult hit = BlockGetter.traverseBlocks(eye, end, context, (clip, pos) -> {
            if (!TrackBlockManager.hasLoadedChunk(level, pos)) {
                var boundary = new AABB(pos).clip(eye, end).orElse(eye);
                return BlockHitResult.miss(boundary, Direction.UP, pos.immutable());
            }
            var state = level.getBlockState(pos);
            return level.clipWithInteractionOverride(eye, end, pos, clip.getBlockShape(state, level, pos), state);
        }, clip -> null);
        return new Ray(eye, end, hit);
    }

    private static UUID anchorAt(List<Anchor> anchors, Ray ray) {
        double nearest = ray.eye().distanceToSqr(ray.hit() == null ? ray.end() : ray.hit().getLocation());
        UUID selected = null;
        for (var anchor : anchors) {
            var p = anchor.endpoint().position();
            var bounds = new AABB(p.x() - .4, p.y() - .3, p.z() - .4, p.x() + .4, p.y() + 1.3, p.z() + .4);
            double distance = bounds.contains(ray.eye()) ? 0
                    : bounds.clip(ray.eye(), ray.end()).map(ray.eye()::distanceToSqr).orElse(Double.POSITIVE_INFINITY);
            if (distance <= nearest) {
                nearest = distance;
                selected = anchor.id();
            }
        }
        return selected;
    }

    private static TrackVector target(ServerPlayer player, Session session, Ray ray) {
        var hit = ray.hit();
        if (hit == null) publish(player, session, Feedback.QUICK_SELECT_POINT);
        else if (hit.getType() == HitResult.Type.MISS) publish(player, session, Feedback.QUICK_RAY_UNLOADED);
        else if (hit.getDirection() != Direction.UP) publish(player, session, Feedback.TOP_FACE);
        else {
            var pos = hit.getLocation();
            var point = new TrackVector(pos.x, pos.y + TrackPlacementGeometry.DEFAULT_RAIL_SURFACE_OFFSET, pos.z);
            if (player.serverLevel().mayInteract(player, hit.getBlockPos())
                    && TrackConstructionManager.validPosition(player.serverLevel(), point)) return point;
            publish(player, session, Feedback.INVALID_POINT);
        }
        return null;
    }

    private static int selectedIndex(Session session, UUID selected) {
        if (selected == null || !selected.equals(session.selected)) return -1;
        for (int i = 0; i < session.points.size(); i++) {
            if (selected.equals(session.points.get(i).id())) return i;
        }
        return -1;
    }

    private static boolean canUse(ServerPlayer player) {
        if (!player.isAlive() || player.isSpectator() || !player.getMainHandItem().is(UnrealTrainMod.QUICK_TRACK_BUILDER.get())) return false;
        if (player.hasPermissions(2)) return true;
        clear(player, Feedback.NO_PERMISSION);
        return false;
    }

    private static Session session(ServerPlayer player) {
        var session = SESSIONS.get(player.getUUID());
        if (session != null && !session.matches(player)) {
            SESSIONS.remove(player.getUUID());
            return null;
        }
        return session;
    }

    private static boolean matches(ServerPlayer player, Session session, ResourceLocation dimension, UUID revision) {
        return session != null && session.revision.equals(revision) && player.serverLevel().dimension().location().equals(dimension);
    }

    private static TrackBlockManager blocks(ServerPlayer player, Session session) {
        try {
            return TrackBlockManager.get(player.serverLevel());
        } catch (IllegalStateException exception) {
            LOGGER.error("Cannot load tracks for quick construction in {}: {}",
                    player.serverLevel().dimension().location(), exception.getMessage());
            publish(player, session, Feedback.STORAGE);
            return null;
        }
    }

    private static void publish(ServerPlayer player, Session session, Feedback feedback) {
        var preview = session == null ? EMPTY : session.preview;
        PacketDistributor.sendToPlayer(player, new QuickTrackDraftPayload(player.serverLevel().dimension().location(),
                session == null ? QuickTrackDraftPayload.EMPTY_REVISION : session.revision,
                session == null ? null : session.selected, preview.anchors(), preview.spans(), preview.gauge(),
                preview.length(), feedback));
    }

    private static void clear(ServerPlayer player, Feedback feedback) {
        SESSIONS.remove(player.getUUID());
        publish(player, null, feedback);
    }

    private static void playerTick(PlayerTickEvent.Post event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            var session = SESSIONS.get(player.getUUID());
            if (session != null && !session.matches(player)) clear(player, Feedback.CLEARED);
        }
    }

    private static void playerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) SESSIONS.remove(player.getUUID());
    }

    private static void playerCloned(PlayerEvent.Clone event) {
        if (event.getEntity() instanceof ServerPlayer player) SESSIONS.remove(player.getUUID());
    }

    private static void playerChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && SESSIONS.containsKey(player.getUUID())) clear(player, Feedback.CLEARED);
    }

    private static void levelUnloaded(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) SESSIONS.values().removeIf(session -> session.level == level);
    }

    private static void serverStopped(ServerStoppedEvent event) { SESSIONS.clear(); }

    private record Point(UUID id, TrackVector raw) {}
    private record Ray(Vec3 eye, Vec3 end, BlockHitResult hit) {}
    private record Edit(List<Point> points, UUID selected) {}
    private record Evaluation(Preview preview, List<TrackGeometry> geometries, TrackBlockManager.RouteFootprint footprint) {}

    private record Preview(List<Anchor> anchors, List<Span> spans, double gauge, double length) {
        Feedback feedback() {
            if (anchors.size() < 2) return Feedback.QUICK_ADDED;
            return spans.stream().allMatch(span -> span.status() == Feedback.READY)
                    ? Feedback.QUICK_READY : Feedback.QUICK_SPAN_FAILED;
        }

        boolean sameGeometry(Preview other) {
            if (gauge != other.gauge || !anchors.equals(other.anchors)) return false;
            for (int i = 0; i < spans.size(); i++) {
                if (!Objects.equals(spans.get(i).geometry(), other.spans.get(i).geometry())) return false;
            }
            return true;
        }
    }

    private static final class Session {
        final ServerPlayer player;
        final ServerLevel level;
        final ArrayDeque<Edit> undo = new ArrayDeque<>();
        List<Point> points = List.of();
        UUID revision;
        UUID selected;
        Preview preview = EMPTY;

        Session(ServerPlayer player) {
            this.player = player;
            this.level = player.serverLevel();
        }

        void update(List<Point> points, UUID selected) {
            this.points = List.copyOf(points);
            this.selected = selected;
            revision = UUID.randomUUID();
        }

        boolean matches(ServerPlayer current) {
            return player == current && level == current.serverLevel() && current.isAlive()
                    && !current.isSpectator() && current.hasPermissions(2);
        }
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.blueprint.BlueprintDefinition;
import com.unrealtrainmod.blueprint.BlueprintManager;
import com.unrealtrainmod.item.BlueprintItem;
import com.unrealtrainmod.item.BlueprintPlacerItem;
import com.unrealtrainmod.item.RailPlacerItem;
import com.unrealtrainmod.network.payload.ConfirmQuickTrackPayload;
import com.unrealtrainmod.network.payload.EditQuickTrackPayload;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload.Anchor;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload.Span;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload.Tool;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.block.TrackBlockManager;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.model.NativeTurnoutCatalog;
import com.unrealtrainmod.track.model.RailCatalog;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.item.component.ItemContainerContents;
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
    private static final double REACH = QuickTrackGeometry.HANDLE_REACH;
    private static final double DEFAULT_GAUGE = 1.435;
    private static final int MAX_HISTORY = 32;
    private static final Preview EMPTY = new Preview(List.of(), List.of(), DEFAULT_GAUGE, 0, Double.NaN, Double.NaN);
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

    static void cancel(ServerPlayer player) {
        if (SESSIONS.containsKey(player.getUUID())) clear(player, Feedback.CANCELLED);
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
            TrackConstructionManager.cancel(player);
            TurnoutConstructionManager.cancel(player);
        }
        if (session == null) {
            session = new Session(player);
            SESSIONS.put(player.getUUID(), session);
        }
        var next = new ArrayList<>(session.points);
        next.add(new Point(UUID.randomUUID(), target, QuickTrackGeometry.Manual.AUTOMATIC));
        change(player, blocks, session, next, session.selected);
    }

    public static void configureBlueprint(ServerPlayer player, CompoundTag options) {
        if (!canUse(player)) return;
        var loaded = BlueprintPlacerItem.blueprint(player.getMainHandItem());
        if (loaded.isEmpty() || player.getInventory().selected != options.getInt("Slot")
                || BlueprintItem.definition(loaded).save().hashCode() != options.getInt("BlueprintHash")) {
            publish(player, session(player), Feedback.QUICK_STALE_DRAFT);
            return;
        }
        double spacing = options.getDouble("Spacing");
        if (!Double.isFinite(spacing) || spacing < .01 || spacing > 256) throw new IllegalArgumentException("spacing");
        var session = session(player);
        var blocks = blocks(player, session);
        if (blocks == null) return;
        if (session == null) {
            session = new Session(player);
            SESSIONS.put(player.getUUID(), session);
        }
        session.spacing = spacing;
        session.startB = session.blueprint.alternating() && options.getBoolean("StartB");
        session.revision = UUID.randomUUID();
        refresh(player, blocks, session);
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
            case HANDLE -> editHandle(player, session, payload);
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
            case REFRESH -> {
                var blocks = blocks(player, session);
                if (blocks == null) return;
                session.revision = UUID.randomUUID();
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
        next.set(index, new Point(previous.id(), target, previous.manual()));
        change(player, blocks, session, next, previous.id());
    }

    private static void editHandle(ServerPlayer player, Session session, EditQuickTrackPayload payload) {
        int index = selectedIndex(session, payload.selected());
        if (index < 0) {
            publish(player, session, Feedback.QUICK_SELECT_ANCHOR);
            return;
        }
        var anchor = session.preview.anchors().get(index);
        var current = anchor.controls();
        var edit = payload.handle();
        TrackCurveParameters curve;
        try {
            curve = new TrackCurveParameters(edit.yaw(), edit.length());
        } catch (IllegalArgumentException exception) {
            publish(player, session, Feedback.QUICK_HANDLE_INVALID);
            return;
        }
        if (current == null || current.length(edit.side()) == 0) {
            publish(player, session, Feedback.QUICK_HANDLE_INVALID);
            return;
        }
        var proposed = current.edit(edit.side(), curve.angle(), curve.length());
        var point = proposed.displayPoint(anchor.endpoint().position(), edit.side());
        if (player.getEyePosition().distanceToSqr(point.x(), point.y(), point.z()) > REACH * REACH) {
            publish(player, session, Feedback.QUICK_HANDLE_INVALID);
            return;
        }
        if (proposed.equals(current)) {
            publish(player, session, Feedback.QUICK_SELECTED);
            return;
        }
        var blocks = blocks(player, session);
        if (blocks == null) return;
        var next = new ArrayList<>(session.points);
        var before = next.get(index);
        var manual = before.manual().edit(edit.side(), current.locked() ? before.manual().yaw() : curve.angle(), curve.length());
        next.set(index, new Point(before.id(), before.raw(), manual));
        change(player, blocks, session, next, before.id());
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
        boolean wasReady = status(session) == Feedback.QUICK_READY;
        var evaluated = evaluate(blocks, session);
        var previous = session.preview;
        session.preview = evaluated.preview();
        if (!wasReady || !previous.equals(session.preview)) {
            session.revision = UUID.randomUUID();
            updatePlan(player, blocks, session, evaluated, Feedback.QUICK_STALE_DRAFT);
            return;
        }
        if (session.blueprint != null) {
            confirmBlueprint(player, blocks, session, evaluated);
            return;
        }
        var modelId = session.tool.model();
        TrackGraph.PreparedRoute route;
        try {
            route = blocks.graph().prepareRoute(evaluated.endpoints(),
                    evaluated.geometries(), session.preview.gauge(), modelId.toString());
        } catch (IllegalArgumentException exception) {
            publish(player, session, Feedback.INVALID_GEOMETRY);
            return;
        }
        blocks.commitRoute(route, evaluated.footprint());
        clear(player, Feedback.QUICK_CREATED);
    }

    private static void confirmBlueprint(ServerPlayer player, TrackBlockManager blocks, Session session, Evaluation evaluated) {
        var refreshed = blueprintPlan(player, blocks, session, evaluated);
        if (!refreshed.issue().isEmpty() || !refreshed.samePlan(session.plan)) {
            session.revision = UUID.randomUUID();
            updatePlan(player, blocks, session, evaluated, Feedback.QUICK_STALE_DRAFT);
            return;
        }
        try {
            var route = refreshed.prepareRoute(blocks.graph());
            BlueprintManager.commitQuickPlan(player.serverLevel(), refreshed.structure(),
                    () -> blocks.commitBlueprintRoute(route, refreshed.footprint()));
        } catch (IllegalArgumentException exception) {
            session.plan = refreshed.failedCommit("entity".equals(exception.getMessage()) ? "entity" : "path");
            session.revision = UUID.randomUUID();
            publish(player, session, Feedback.QUICK_BLUEPRINT_FAILED);
            return;
        } catch (RuntimeException exception) {
            LOGGER.warn("Quick blueprint construction failed", exception);
            clear(player, Feedback.STORAGE);
            return;
        }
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
        var evaluated = evaluate(blocks, session);
        session.preview = evaluated.preview();
        updatePlan(player, blocks, session, evaluated, Feedback.QUICK_READY);
    }

    private static void updatePlan(ServerPlayer player, TrackBlockManager blocks, Session session, Evaluation evaluated,
                                   Feedback feedback) {
        session.plan = null;
        if (session.preview.feedback() == Feedback.QUICK_READY && session.blueprint != null) {
            session.plan = blueprintPlan(player, blocks, session, evaluated);
        }
        var status = status(session);
        publish(player, session, status == Feedback.QUICK_READY ? feedback : status);
        if (session.plan != null && session.plan.structure() != null) {
            BlueprintManager.sendQuickPlan(player, session.plan.structure(), session.revision);
        }
    }

    private static QuickTrackBlueprint.Result blueprintPlan(ServerPlayer player, TrackBlockManager blocks, Session session,
                                                             Evaluation evaluated) {
        return QuickTrackBlueprint.plan(player, blocks, session.blueprint, evaluated.endpoints(), evaluated.geometries(),
                session.spacing, session.startB, session.revision);
    }

    private static Evaluation evaluate(TrackBlockManager blocks, Session session) {
        var points = session.points;
        var graph = blocks.graph();
        var anchors = new ArrayList<Anchor>(points.size());
        for (int i = 0; i < points.size(); i++) {
            var point = points.get(i);
            var endpoint = i == 0 || i == points.size() - 1 ? TrackConstructionManager.snap(graph, point.raw())
                    : new TrackPlacementEndpoint(null, point.raw());
            anchors.add(new Anchor(point.id(), endpoint, null));
        }
        if (anchors.isEmpty()) return new Evaluation(EMPTY, List.of(), List.of(), null);
        var first = anchors.getFirst().endpoint();
        var last = anchors.getLast().endpoint();
        double gauge = session.blueprint != null ? session.blueprint.tracks().getFirst().gauge()
                : first.nodeId() != null ? graph.node(first.nodeId()).gauge()
                : last.nodeId() != null ? graph.node(last.nodeId()).gauge() : DEFAULT_GAUGE;
        var start = continuation(graph, first, true);
        var end = continuation(graph, last, false);
        if (anchors.size() == 1) {
            return new Evaluation(new Preview(List.copyOf(anchors), List.of(), gauge, 0, start.grade(), end.grade()),
                    List.of(), List.of(), null);
        }
        var positions = anchors.stream().map(anchor -> anchor.endpoint().position()).toList();
        var controls = QuickTrackGeometry.resolveControls(positions, points.stream().map(Point::manual).toList(), start, end);
        for (int i = 0; i < anchors.size(); i++) {
            var anchor = anchors.get(i);
            anchors.set(i, new Anchor(anchor.id(), anchor.endpoint(), controls.get(i)));
        }
        var solution = QuickTrackGeometry.solve(positions, gauge, start.grade(), end.grade(), controls);
        var spans = new ArrayList<Span>(solution.size());
        var geometries = new ArrayList<TrackGeometry>();
        var endpoints = new ArrayList<TrackPlacementEndpoint>();
        var authoredSpanByPiece = new ArrayList<Integer>();
        endpoints.add(first);
        double length = 0;
        for (int i = 0; i < solution.size(); i++) {
            var span = solution.get(i);
            var geometry = span.geometry();
            if (geometry != null) length += geometry.getLength();
            Feedback status = span.tooLong() ? Feedback.QUICK_ROUTE_TOO_LONG
                    : geometry == null ? Feedback.INVALID_GEOMETRY : Feedback.READY;
            if (i == 0 && first.nodeId() != null) {
                if (internal(graph, first)) status = Feedback.QUICK_INVALID_NODE;
                else if (graph.node(first.nodeId()).gauge() != gauge) status = Feedback.GAUGE_MISMATCH;
            }
            if (i == solution.size() - 1 && last.nodeId() != null) {
                if (internal(graph, last)) status = Feedback.QUICK_INVALID_NODE;
                else if (last.nodeId().equals(first.nodeId())) status = Feedback.SAME_NODE;
                else if (graph.node(last.nodeId()).gauge() != gauge) status = Feedback.GAUGE_MISMATCH;
            }
            if (status == Feedback.READY && length > QuickTrackGeometry.MAX_ROUTE_LENGTH) status = Feedback.QUICK_ROUTE_TOO_LONG;
            if (status == Feedback.READY) {
                try {
                    var pieces = QuickTrackGeometry.constructionPieces(geometry);
                    for (int j = 0; j < pieces.size(); j++) {
                        var piece = pieces.get(j);
                        geometries.add(piece);
                        authoredSpanByPiece.add(i);
                        endpoints.add(j == pieces.size() - 1 ? anchors.get(i + 1).endpoint()
                                : new TrackPlacementEndpoint(null, piece.sample(piece.getLength()).position()));
                    }
                } catch (IllegalArgumentException exception) {
                    status = Feedback.QUICK_SPLIT_FAILED;
                }
            }
            spans.add(new Span(geometry == null ? null : TrackGeometryDefinition.from(geometry), status));
        }
        var footprint = session.blueprint == null ? blocks.checkRoute(geometries) : null;
        for (int i = 0; footprint != null && i < geometries.size(); i++) {
            var reason = footprint.failures().get(i);
            int spanIndex = authoredSpanByPiece.get(i);
            var span = spans.get(spanIndex);
            if (reason == null || span.status() != Feedback.READY) continue;
            spans.set(spanIndex, new Span(span.geometry(), switch (reason) {
                case UNLOADED_VOLUME -> Feedback.UNLOADED_VOLUME;
                case VOLUME_TOO_LARGE -> Feedback.QUICK_FOOTPRINT_LIMIT;
                case VEHICLE_PRESENT -> Feedback.VEHICLE_PRESENT;
                case INVALID_POSITION -> Feedback.INVALID_POINT;
                default -> Feedback.INVALID_GEOMETRY;
            }));
        }
        return new Evaluation(new Preview(List.copyOf(anchors), List.copyOf(spans), gauge, length, start.grade(), end.grade()),
                List.copyOf(endpoints), List.copyOf(geometries), footprint);
    }

    private static boolean internal(TrackGraph graph, TrackPlacementEndpoint endpoint) {
        return endpoint.nodeId() != null && graph.isAssemblyInternalNode(endpoint.nodeId());
    }

    static QuickTrackGeometry.End continuation(TrackGraph graph, TrackPlacementEndpoint endpoint, boolean start) {
        if (endpoint.nodeId() == null || internal(graph, endpoint)) return QuickTrackGeometry.End.AUTOMATIC;
        var joint = TrackConstructionManager.outwardJoint(graph, endpoint);
        var outward = joint == null ? null : joint.direction();
        var direction = outward == null || start ? outward : new TrackVector(-outward.x(), 0, -outward.z());
        double curvature = joint == null ? Double.NaN : start ? joint.curvature() : -joint.curvature();
        if (TrackConstructionManager.flatPort(graph, endpoint)) return new QuickTrackGeometry.End(direction, 0, curvature);
        double grade = joint == null || graph.connections(endpoint.nodeId()).size() != 1 ? Double.NaN
                : (start ? joint.grade() : -joint.grade()) / 1000;
        return new QuickTrackGeometry.End(direction, grade, curvature);
    }

    private static Ray ray(ServerPlayer player, Vec3 direction) {
        var eye = player.getEyePosition();
        var end = eye.add(direction.normalize().scale(REACH));
        return new Ray(eye, end, clipLoaded(player, end));
    }

    static BlockHitResult clipLoaded(ServerPlayer player, Vec3 end) {
        var level = player.serverLevel();
        var eye = player.getEyePosition();
        var context = new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player);
        return BlockGetter.traverseBlocks(eye, end, context, (clip, pos) -> {
            if (!TrackBlockManager.hasLoadedChunk(level, pos)) {
                var boundary = new AABB(pos).clip(eye, end).orElse(eye);
                return BlockHitResult.miss(boundary, Direction.UP, pos.immutable());
            }
            var state = level.getBlockState(pos);
            return level.clipWithInteractionOverride(eye, end, pos, clip.getBlockShape(state, level, pos), state);
        }, clip -> null);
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
        if (session == null) return null;
        if (!session.canRetain(player)) {
            clear(player, Feedback.CLEARED);
            return null;
        }
        if (!player.getMainHandItem().is(UnrealTrainMod.QUICK_TRACK_BUILDER.get())) {
            if (session.tool != null) {
                session.tool = null;
                session.invalidatePreview();
                publish(player, null, Feedback.CLEARED);
            }
        } else if (session.bindTool()) {
            var blocks = blocks(player, session);
            if (blocks != null) refresh(player, blocks, session);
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

    private static Feedback modelStatus(ResourceLocation model) {
        if (model == null) return Feedback.QUICK_SELECT_MODEL;
        if (NativeTurnoutCatalog.contains(model)) return Feedback.MODEL_UNSUPPORTED;
        return RailCatalog.ordinary(model) ? Feedback.QUICK_READY : Feedback.MISSING_MODEL;
    }

    private static Feedback status(Session session) {
        var geometry = session.preview.feedback();
        if (geometry != Feedback.QUICK_READY) return geometry;
        if (session.blueprint == null) return modelStatus(session.tool.model());
        if (session.plan == null) return Feedback.QUICK_STALE_DRAFT;
        return session.plan.issue().isEmpty() ? Feedback.QUICK_READY : Feedback.QUICK_BLUEPRINT_FAILED;
    }

    private static void publish(ServerPlayer player, Session session, Feedback feedback) {
        var preview = session == null ? EMPTY : session.preview;
        QuickTrackDraftPayload.BlueprintPreview blueprint = null;
        if (session != null && session.blueprint != null) {
            var plan = session.plan;
            var structure = plan == null ? null : plan.structure();
            blueprint = new QuickTrackDraftPayload.BlueprintPreview(session.spacing, session.startB,
                    plan == null ? List.of() : plan.preview(), structure == null ? 0 : structure.nodeCount(),
                    structure == null ? 0 : structure.wireCount(), plan == null ? "" : plan.issue());
        }
        PacketDistributor.sendToPlayer(player, new QuickTrackDraftPayload(player.serverLevel().dimension().location(),
                session == null ? QuickTrackDraftPayload.EMPTY_REVISION : session.revision,
                session == null ? null : session.tool,
                session == null ? null : session.selected, preview.anchors(), preview.spans(), preview.gauge(),
                preview.length(), preview.startGrade(), preview.endGrade(),
                session == null ? Feedback.NO_DRAFT : status(session), feedback, blueprint));
    }

    private static void clear(ServerPlayer player, Feedback feedback) {
        SESSIONS.remove(player.getUUID());
        publish(player, null, feedback);
    }

    private static void playerTick(PlayerTickEvent.Post event) {
        if (event.getEntity() instanceof ServerPlayer player) session(player);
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

    private record Point(UUID id, TrackVector raw, QuickTrackGeometry.Manual manual) {}
    private record Ray(Vec3 eye, Vec3 end, BlockHitResult hit) {}
    private record Edit(List<Point> points, UUID selected) {}
    private record Evaluation(Preview preview, List<TrackPlacementEndpoint> endpoints, List<TrackGeometry> geometries,
                              TrackBlockManager.RouteFootprint footprint) {}

    private record Preview(List<Anchor> anchors, List<Span> spans, double gauge, double length, double startGrade,
                           double endGrade) {
        Feedback feedback() {
            if (anchors.size() < 2) return Feedback.QUICK_ADDED;
            return spans.stream().allMatch(span -> span.status() == Feedback.READY)
                    ? Feedback.QUICK_READY : Feedback.QUICK_SPAN_FAILED;
        }
    }

    private static final class Session {
        final ServerPlayer player;
        final ServerLevel level;
        final ArrayDeque<Edit> undo = new ArrayDeque<>();
        Tool tool;
        ItemContainerContents contents;
        BlueprintDefinition blueprint;
        Integer blueprintHash;
        List<Point> points = List.of();
        UUID revision;
        UUID selected;
        Preview preview = EMPTY;
        QuickTrackBlueprint.Result plan;
        double spacing = BlueprintManager.DEFAULT_SPACING;
        boolean startB;

        Session(ServerPlayer player) {
            this.player = player;
            this.level = player.serverLevel();
            bindTool();
        }

        boolean bindTool() {
            var held = player.getMainHandItem();
            var currentContents = held.get(DataComponents.CONTAINER);
            boolean blueprintChanged = false;
            if (contents != currentContents) {
                contents = currentContents;
                var loaded = BlueprintPlacerItem.blueprint(held);
                var currentBlueprint = loaded.isEmpty() ? null : BlueprintItem.definition(loaded);
                blueprintChanged = !Objects.equals(blueprint, currentBlueprint);
                if (blueprintChanged) {
                    blueprint = currentBlueprint;
                    blueprintHash = blueprint == null ? null : blueprint.save().hashCode();
                    spacing = BlueprintManager.DEFAULT_SPACING;
                    startB = false;
                }
            }
            int slot = player.getInventory().selected;
            var model = blueprint == null ? RailPlacerItem.selectedModel(held) : null;
            if (!blueprintChanged && tool != null && tool.slot() == slot && Objects.equals(tool.model(), model)) return false;
            tool = new Tool(slot, blueprintHash, model);
            invalidatePreview();
            return true;
        }

        void invalidatePreview() {
            revision = UUID.randomUUID();
            preview = EMPTY;
            plan = null;
        }

        void update(List<Point> points, UUID selected) {
            this.points = List.copyOf(points);
            this.selected = selected;
            revision = UUID.randomUUID();
        }

        boolean canRetain(ServerPlayer current) {
            return player == current && level == current.serverLevel() && current.isAlive()
                    && !current.isSpectator() && current.hasPermissions(2);
        }
    }
}

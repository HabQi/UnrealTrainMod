/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.unrealtrainmod.track.model.RailCatalog;
import com.unrealtrainmod.track.model.NativeTurnoutCatalog;
import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.item.RailPlacerItem;
import com.unrealtrainmod.network.payload.TrackConstructionPayload;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Phase;
import com.unrealtrainmod.network.payload.OpenTrackCurvePayload;
import com.unrealtrainmod.network.payload.SetTrackCurvePayload;
import com.unrealtrainmod.network.payload.TrackCurveResultPayload;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import com.unrealtrainmod.track.geometry.VerticalTrackGeometry;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackGraphException;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.block.TrackBlockManager;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;

/** Server-thread-only drafts. Neither selecting nor previewing mutates the saved graph. */
public final class TrackConstructionManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(TrackConstructionManager.class);
    private static final double DEFAULT_GAUGE = 1.435;
    private static final double NODE_HIT_RADIUS = 0.2;
    private static final UUID EMPTY_REVISION = new UUID(0, 0);
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();

    private TrackConstructionManager() {}

    public static void register(IEventBus bus) {
        bus.addListener(TrackConstructionManager::rightClickBlock);
        bus.addListener(TrackConstructionManager::playerTick);
        bus.addListener(TrackConstructionManager::playerLoggedOut);
        bus.addListener(TrackConstructionManager::playerCloned);
        bus.addListener(TrackConstructionManager::playerChangedDimension);
        bus.addListener(TrackConstructionManager::levelUnloaded);
        bus.addListener(TrackConstructionManager::serverStopped);
    }

    private static void rightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (event.getHand() == InteractionHand.MAIN_HAND && isConstructionTool(event.getItemStack())) {
            event.setUseBlock(TriState.FALSE);
        }
    }

    public static boolean hasDraft(ServerPlayer player) { return SESSIONS.containsKey(player.getUUID()); }

    public static boolean isConstructionTool(ItemStack stack) {
        return stack.is(UnrealTrainMod.TRACK_BUILDER.get()) || stack.is(UnrealTrainMod.QUICK_TRACK_BUILDER.get())
                || stack.is(UnrealTrainMod.RAIL_PLACER.get()) || stack.is(UnrealTrainMod.TURNOUT_BUILDER.get())
                || stack.is(UnrealTrainMod.TRACK_WRENCH.get());
    }

    public static void interact(ServerPlayer player, UseOnContext context) {
        if (!player.isAlive() || !player.getMainHandItem().is(UnrealTrainMod.TRACK_BUILDER.get())) {
            clear(player, Feedback.INVALID_ITEM);
            return;
        }
        if (!player.hasPermissions(2)) {
            clear(player, Feedback.NO_PERMISSION);
            return;
        }
        Session session = SESSIONS.get(player.getUUID());
        if (session != null && !session.matches(player)) {
            clear(player, Feedback.CLEARED);
            session = null;
        }
        if (context == null) {
            publish(player, session, Feedback.SELECT_POINT);
            return;
        }
        if (context.getClickedFace() != Direction.UP) {
            publish(player, session, Feedback.TOP_FACE);
            return;
        }
        TrackGraph graph = graph(player);
        if (graph == null) return;
        TrackPlacementEndpoint selected = selectPoint(player, context, graph);
        if (selected == null) {
            publish(player, session, Feedback.INVALID_POINT);
            return;
        }
        if (session == null) {
            TurnoutConstructionManager.cancel(player);
            QuickTrackConstructionManager.cancel(player);
            session = new Session(player, selected);
            session.gauge = selected.nodeId() == null ? DEFAULT_GAUGE : graph.node(selected.nodeId()).gauge();
            initializeEndpoint(graph, session, true);
            SESSIONS.put(player.getUUID(), session);
            publish(player, session, Feedback.START);
        } else if (refreshStart(player, graph, session)) {
            session.end = selected;
            initializeEndpoint(graph, session, false);
            session.changed();
            Feedback result = validate(graph, session);
            publish(player, session, result);
        }
    }

    private static void initializeEndpoint(TrackGraph graph, Session session, boolean start) {
        var endpoint = start ? session.start : session.end;
        var joint = outwardJoint(graph, endpoint);
        var contact = joint == null ? null : new TrackCurveFit.Connection(
                TrackVerticalCurveParameters.yaw(joint.direction()), joint.curvature(), joint.grade());
        boolean flat = flatPort(graph, endpoint);
        var saved = savedVertical(graph, endpoint);
        var inherited = TrackCurveFit.automaticVertical(contact, flat, saved == null ? 1 : saved.length());
        var vertical = inherited == null ? saved : inherited;
        // A saved handle belongs to the previous span. Use its actual exit geometry for a new continuation.
        var manual = joint == null && endpoint.nodeId() != null ? graph.node(endpoint.nodeId()).curve() : null;
        if (start) {
            session.startContact = contact;
            session.startManual = manual;
            session.startVertical = vertical;
            session.startVerticalInferred = saved == null;
        } else {
            session.endContact = contact;
            session.endManual = manual;
            session.endEdited = false;
            session.endVertical = vertical;
            session.endVerticalEdited = false;
            session.endVerticalInferred = saved == null;
        }
        session.fit();
        updateInferredVertical(graph, session);
    }

    record Joint(TrackVector direction, double curvature, double grade) {}

    static TrackVector outwardHorizontal(TrackGraph graph, TrackPlacementEndpoint endpoint) {
        var joint = outwardJoint(graph, endpoint);
        return joint == null ? null : joint.direction();
    }

    /** A multi-route port can share a tangent without having a unique signed curvature. */
    static Joint outwardJoint(TrackGraph graph, TrackPlacementEndpoint endpoint) {
        if (endpoint.nodeId() == null) return null;
        Joint result = null;
        for (var connection : graph.connections(endpoint.nodeId())) {
            var geometry = graph.segment(connection.segmentId()).geometry();
            var pose = geometry.sample(connection.fromStart() ? 0 : geometry.getLength());
            var tangent = pose.tangent();
            double sign = connection.fromStart() ? -1 : 1;
            double scale = sign / Math.hypot(tangent.x(), tangent.z());
            var direction = new TrackVector(tangent.x() * scale, 0, tangent.z() * scale);
            if (result != null && result.direction().x() * direction.x() + result.direction().z() * direction.z() < 1 - 1e-12) return null;
            double grade = tangent.y() * scale * 1000;
            if (result != null && (!Double.isFinite(result.grade()) || Math.abs(result.grade() - grade) > 1e-7)) {
                grade = Double.NaN;
            }
            result = new Joint(direction, result == null ? sign * pose.curvature() : Double.NaN, grade);
        }
        return result;
    }

    private static TrackVerticalCurveParameters savedVertical(TrackGraph graph, TrackPlacementEndpoint endpoint) {
        return endpoint.nodeId() == null ? null : graph.node(endpoint.nodeId()).verticalCurve();
    }

    static boolean flatPort(TrackGraph graph, TrackPlacementEndpoint endpoint) {
        return endpoint != null && endpoint.nodeId() != null && !graph.assembliesAtPort(endpoint.nodeId()).isEmpty();
    }

    private static double defaultVerticalLength(Session session) {
        if (session.end == null) return 1;
        try {
            return Math.clamp(TrackPlacementGeometry.horizontal(session.start.position(), session.end.position(),
                    session.gauge, session.startCurve, session.endCurve,
                    session.startContact != null, session.endContact != null).getLength() / 3,
                    TrackCurveParameters.MIN_LENGTH, TrackCurveParameters.MAX_LENGTH);
        } catch (IllegalArgumentException exception) {
            return 1; // The horizontal draft remains editable while invalid.
        }
    }

    private static void updateInferredVertical(TrackGraph graph, Session session) {
        session.startFlatPort = flatPort(graph, session.start);
        session.endFlatPort = flatPort(graph, session.end);
        double length = defaultVerticalLength(session);
        if (session.startVerticalInferred && session.startVertical != null) {
            var curve = session.startVertical;
            session.startVertical = new TrackVerticalCurveParameters(curve.grade(), length, curve.referenceYaw());
        }
        if (session.endVerticalInferred && session.endVertical != null) {
            var curve = session.endVertical;
            session.endVertical = new TrackVerticalCurveParameters(curve.grade(), length, curve.referenceYaw());
        }
        if (session.startFlatPort) session.startVertical = flatVertical(session.startVertical, length);
        if (session.endFlatPort) session.endVertical = flatVertical(session.endVertical, length);
    }

    private static TrackVerticalCurveParameters flatVertical(TrackVerticalCurveParameters curve, double defaultLength) {
        return new TrackVerticalCurveParameters(0, curve == null ? defaultLength : curve.length(),
                curve == null ? 0 : curve.referenceYaw());
    }

    private static TrackVector endpointTangent(Session session, boolean start,
                                                TrackCurveParameters startCurve, TrackCurveParameters endCurve) {
        return TrackPlacementGeometry.endpointTangent(session.start.position(),
                session.end == null ? null : session.end.position(), startCurve, endCurve, start, session.editorYaw,
                session.startContact != null, session.endContact != null);
    }

    private static TrackVerticalCurveParameters editorVertical(Session session, boolean start) {
        var tangent = endpointTangent(session, start, session.startCurve, session.endCurve);
        var curve = start ? session.startVertical : session.endVertical;
        double grade = 0;
        if (curve != null) grade = curve.gradeAlong(tangent);
        else if (session.end != null) {
            try {
                var horizontal = TrackPlacementGeometry.horizontal(session.start.position(), session.end.position(),
                        session.gauge, session.startCurve, session.endCurve,
                        session.startContact != null, session.endContact != null);
                grade = (session.end.position().y() - session.start.position().y()) / horizontal.getLength() * 1000;
                return TrackPlacementGeometry.verticalDefaults(horizontal, session.start.position().y(), session.end.position().y(),
                        session.startVertical, session.endVertical, start);
            } catch (IllegalArgumentException exception) {
                // Invalid drafts still allow editing either page.
            }
        }
        return new TrackVerticalCurveParameters(grade, curve == null ? defaultVerticalLength(session) : curve.length(),
                TrackVerticalCurveParameters.yaw(tangent));
    }

    public static void edit(ServerPlayer player) {
        if (TurnoutConstructionManager.hasDraft(player)) { TurnoutConstructionManager.edit(player); return; }
        if (!player.isAlive() || !player.getMainHandItem().is(UnrealTrainMod.TRACK_WRENCH.get())) {
            publish(player, SESSIONS.get(player.getUUID()), Feedback.INVALID_ITEM);
            return;
        }
        if (!player.hasPermissions(2)) {
            clear(player, Feedback.NO_PERMISSION);
            return;
        }
        Session session = SESSIONS.get(player.getUUID());
        if (session == null || !session.matches(player)) {
            clear(player, Feedback.NO_DRAFT);
            return;
        }
        TrackGraph graph = graph(player);
        if (graph == null || !refreshStart(player, graph, session) || !refreshEnd(player, graph, session)) return;
        updateInferredVertical(graph, session);
        Vec3 eye = player.getEyePosition();
        Vec3 rayEnd = eye.add(player.getLookAngle().scale(player.blockInteractionRange()));
        double startHit = hitDistance(session.start, eye, rayEnd);
        double endHit = session.end == null ? Double.POSITIVE_INFINITY : hitDistance(session.end, eye, rayEnd);
        if (!Double.isFinite(Math.min(startHit, endHit))) {
            publish(player, session, Feedback.AIM_NODE);
            return;
        }
        boolean start = startHit <= endHit;
        TrackPlacementEndpoint selected = start ? session.start : session.end;
        if (!canEditPoint(player, selected)) {
            publish(player, session, Feedback.INVALID_POINT);
            return;
        }
        session.editorId = UUID.randomUUID();
        session.editorYaw = player.getYRot();
        session.editStart = start;
        TrackCurveParameters curve = start ? session.startManual : session.endManual;
        TrackCurveParameters initial = TrackPlacementGeometry.defaults(session.start.position(),
                session.end == null ? null : session.end.position(), session.startCurve, session.endCurve,
                start, player.getYRot(), session.startContact != null, session.endContact != null);
        Feedback feedback = session.end == null ? Feedback.START : validate(graph, session);
        publish(player, session, feedback);
        PacketDistributor.sendToPlayer(player, new OpenTrackCurvePayload(player.serverLevel().dimension().location(),
                session.revision, session.editorId, OpenTrackCurvePayload.ConstructionKind.TRACK, start ? 0 : 1, curve == null, initial,
                start ? session.startVerticalInferred : session.endVerticalInferred,
                TrackCurveFit.gradeLocked(start ? session.startContact : session.endContact, flatPort(graph, selected)),
                editorVertical(session, start), null));
    }

    public static void editOrSwitch(ServerPlayer player, UseOnContext context) {
        Session session = SESSIONS.get(player.getUUID());
        if (context == null || TurnoutConstructionManager.hasDraft(player)
                || (session != null && session.matches(player))) {
            edit(player);
        } else {
            TurnoutConstructionManager.switchAt(player, context);
        }
    }

    public static double hitDistance(TrackPlacementEndpoint endpoint, Vec3 eye, Vec3 end) {
        var p = endpoint.position();
        AABB box = new AABB(p.x() - NODE_HIT_RADIUS, p.y() - NODE_HIT_RADIUS, p.z() - NODE_HIT_RADIUS,
                p.x() + NODE_HIT_RADIUS, p.y() + NODE_HIT_RADIUS, p.z() + NODE_HIT_RADIUS);
        if (box.contains(eye)) return 0;
        return box.clip(eye, end).map(eye::distanceToSqr).orElse(Double.POSITIVE_INFINITY);
    }

    /** Wrench editing targets the point itself, independently of marker placement. */
    static boolean canEditPoint(ServerPlayer player, TrackPlacementEndpoint endpoint) {
        TrackVector position = endpoint.position();
        Vec3 eye = player.getEyePosition();
        Vec3 point = new Vec3(position.x(), position.y(), position.z());
        double reach = player.blockInteractionRange() + NODE_HIT_RADIUS;
        if (eye.distanceToSqr(point) > reach * reach || !validPosition(player.serverLevel(), position)) return false;
        var manager = TrackBlockManager.get(player.serverLevel());
        var hit = player.serverLevel().clip(new ClipContext(eye, point,
                ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player) {
            @Override
            public VoxelShape getBlockShape(BlockState state, BlockGetter level, BlockPos pos) {
                if (endpoint.nodeId() != null && state.is(UnrealTrainMod.TRACK_BLOCK.get())
                        && manager.isNodeTrackBlock(pos, endpoint.nodeId())) {
                    return Shapes.empty();
                }
                return super.getBlockShape(state, level, pos);
            }
        });
        return hit.getType() == HitResult.Type.MISS
                || eye.distanceTo(hit.getLocation()) + 1e-6 >= eye.distanceTo(point);
    }

    /** Reset targets only the visible handle. Its automatic replacement may be farther away or absent. */
    static boolean canUseHandle(ServerPlayer player, TrackHandle from, TrackHandle to) {
        var eye = player.getEyePosition();
        if (from == null || !from.withinReach(eye) || (to != null && !to.withinReach(eye))) return false;
        var tip = from.tip();
        return QuickTrackConstructionManager.clipLoaded(player, new Vec3(tip.x(), tip.y(), tip.z())) == null;
    }

    private static TrackHandle gradeHandle(Session session, boolean start) {
        var a = session.start.position();
        var b = session.end.position();
        var flat = TrackPlacementGeometry.horizontal(a, b, session.gauge, session.startCurve, session.endCurve,
                session.startContact != null, session.endContact != null);
        boolean locked = TrackCurveFit.gradeLocked(start ? session.startContact : session.endContact,
                start ? session.startFlatPort : session.endFlatPort);
        return TrackHandle.vertical(flat, a, b, session.startVertical, session.endVertical, start, locked);
    }

    public static void setCurve(ServerPlayer player, SetTrackCurvePayload payload) {
        if (payload.kind() == OpenTrackCurvePayload.ConstructionKind.TURNOUT) {
            TurnoutConstructionManager.setCurve(player, payload); return;
        }
        Session session = SESSIONS.get(player.getUUID());
        Feedback error = null;
        if (!player.isAlive() || player.isSpectator() || !player.hasPermissions(2)) error = Feedback.NO_PERMISSION;
        else if (!player.getMainHandItem().is(UnrealTrainMod.TRACK_WRENCH.get())) error = Feedback.INVALID_ITEM;
        else if (payload.endpoint() < 0 || payload.endpoint() > 1 || session == null || !session.matches(player)
                || !player.serverLevel().dimension().location().equals(payload.dimension())
                || !session.revision.equals(payload.revision()) || (!payload.start() && session.end == null)
                || (!payload.fromHandle() && (!payload.editorId().equals(session.editorId) || payload.start() != session.editStart))) {
            error = Feedback.STALE_EDIT;
        }
        if (error != null) {
            curveResult(player, payload, false, error);
            return;
        }
        TrackGraph graph = graph(player);
        if (graph == null) {
            curveResult(player, payload, false, Feedback.STORAGE);
            return;
        }
        if (!refreshStart(player, graph, session) || !refreshEnd(player, graph, session)) {
            curveResult(player, payload, false, Feedback.STALE_EDIT);
            return;
        }
        @SuppressWarnings("null") // The stale-edit check above rejects a missing session.
        var endpoint = payload.start() ? session.start : session.end;
        if (!payload.fromHandle() && !canEditPoint(player, endpoint)) {
            curveResult(player, payload, false, Feedback.INVALID_POINT);
            return;
        }
        TrackCurveParameters curve;
        TrackCurveFit.Handles fitted;
        TrackVerticalCurveParameters vertical = null;
        try {
            boolean start = payload.start();
            var contact = start ? session.startContact : session.endContact;
            var current = start ? session.startCurve : session.endCurve;
            curve = payload.horizontalCurve(current, contact == null ? null : contact.yaw());
            fitted = payload.horizontalEdited() ? session.fit(start ? curve : session.startManual,
                    start ? session.endManual : curve) : new TrackCurveFit.Handles(session.startCurve, session.endCurve);
            if (payload.verticalEdited()) {
                boolean flat = flatPort(graph, endpoint);
                var inherited = TrackCurveFit.automaticVertical(contact, flat, 1);
                if (payload.verticalAutomatic()) {
                    vertical = inherited;
                } else {
                    var tangent = endpointTangent(session, start, fitted.start(), fitted.end());
                    double grade = payload.grade();
                    if (inherited != null && (flat || payload.input() != SetTrackCurvePayload.Input.ALT_DRAG)) {
                        var previous = start ? session.startVertical : session.endVertical;
                        // A panel reset followed by a length edit can restore the original grade.
                        double automatic = inherited.gradeAlong(tangent);
                        boolean resetInPanel = !payload.fromHandle() && grade == automatic;
                        grade = flat || previous == null || resetInPanel ? automatic : previous.gradeAlong(tangent);
                    } else if (Math.abs(grade) > TrackVerticalCurveParameters.MAX_EDIT_GRADE) {
                        throw new IllegalArgumentException("Grade outside editor range");
                    }
                    vertical = new TrackVerticalCurveParameters(grade, payload.verticalLength(),
                            TrackVerticalCurveParameters.yaw(tangent));
                }
            }
            if (payload.fromHandle()) {
                if (payload.horizontalEdited() == payload.verticalEdited() || (payload.verticalEdited() && session.end == null)) {
                    curveResult(player, payload, false, Feedback.INVALID_PARAMETERS);
                    return;
                }
                TrackHandle from, to;
                var node = endpoint.position();
                if (payload.verticalEdited()) {
                    from = gradeHandle(session, start);
                    to = payload.verticalAutomatic() ? null : from.withProfile(start, vertical.grade(), vertical.length());
                } else {
                    var other = start ? session.end : session.start;
                    var position = other == null ? null : other.position();
                    from = TrackHandle.horizontal(node, position, current, contact != null);
                    to = curve == null ? null : TrackHandle.horizontal(node, position, curve, contact != null);
                }
                if (!canUseHandle(player, from, to)) {
                    curveResult(player, payload, false, Feedback.INVALID_POINT);
                    return;
                }
            }
        } catch (IllegalArgumentException exception) {
            curveResult(player, payload, false, Feedback.INVALID_PARAMETERS);
            return;
        }
        session.startCurve = fitted.start();
        session.endCurve = fitted.end();
        if (payload.start()) {
            if (payload.horizontalEdited()) {
                session.startManual = curve;
                session.startEdited = true;
            }
            if (payload.verticalEdited()) {
                session.startVertical = vertical;
                session.startVerticalEdited = true;
                session.startVerticalInferred = payload.verticalAutomatic();
            }
        } else {
            if (payload.horizontalEdited()) {
                session.endManual = curve;
                session.endEdited = true;
            }
            if (payload.verticalEdited()) {
                session.endVertical = vertical;
                session.endVerticalEdited = true;
                session.endVerticalInferred = payload.verticalAutomatic();
            }
        }
        updateInferredVertical(graph, session);
        session.changed();
        Feedback feedback = session.end == null ? Feedback.START : validate(graph, session);
        publish(player, session, feedback);
        curveResult(player, payload, true, feedback);
    }

    static void curveResult(ServerPlayer player, SetTrackCurvePayload payload, boolean accepted, Feedback feedback) {
        PacketDistributor.sendToPlayer(player, new TrackCurveResultPayload(payload.editorId(), accepted, feedback));
    }

    public static void place(ServerPlayer player) {
        if (TurnoutConstructionManager.hasDraft(player)) { TurnoutConstructionManager.place(player); return; }
        if (!player.isAlive() || !player.getMainHandItem().is(UnrealTrainMod.RAIL_PLACER.get())) {
            publish(player, SESSIONS.get(player.getUUID()), Feedback.INVALID_ITEM);
            return;
        }
        if (!player.hasPermissions(2)) {
            clear(player, Feedback.NO_PERMISSION);
            return;
        }
        Session session = SESSIONS.get(player.getUUID());
        if (session != null && !session.matches(player)) {
            clear(player, Feedback.CLEARED);
            session = null;
        }
        if (session == null || session.validation != Feedback.READY) {
            publish(player, session, Feedback.LINE_NOT_READY);
            return;
        }
        var modelId = RailPlacerItem.selectedModel(player.getMainHandItem());
        if (NativeTurnoutCatalog.contains(modelId)) {
            publish(player, session, Feedback.MODEL_UNSUPPORTED);
            return;
        }
        if (!RailCatalog.ordinary(modelId)) {
            publish(player, session, modelId == null ? Feedback.SELECT_MODEL : Feedback.MISSING_MODEL);
            return;
        }
        confirm(player, session, modelId.toString());
    }

    private static TrackGraph graph(ServerPlayer player) {
        try {
            return TrackBlockManager.get(player.serverLevel()).graph();
        } catch (IllegalStateException exception) {
            LOGGER.error("Cannot load tracks for construction in {}: {}",
                    player.serverLevel().dimension().location(), exception.getMessage());
            clear(player, Feedback.STORAGE);
            return null;
        }
    }

    /** Both markers use the clicked top face for reach, then snap to the nearest node. */
    static TrackPlacementEndpoint selectPoint(ServerPlayer player, UseOnContext context, TrackGraph graph) {
        var level = player.serverLevel();
        var hit = context.getClickLocation();
        if (!TrackSnap.withinReach(player, context.getClickedPos(), hit)
                || !TrackBlockManager.hasLoadedChunk(level, context.getClickedPos())) return null;
        var target = TrackSnap.target(hit);
        if (!validPosition(level, target)) return null;
        var selected = snap(graph, target);
        return selected.nodeId() == null || validPosition(level, selected.position()) ? selected : null;
    }

    static TrackPlacementEndpoint snap(TrackGraph graph, TrackVector point) {
        return new TrackSnap(point).resolve(graph);
    }

    static UUID draftRevision(ServerPlayer player) {
        var session = SESSIONS.get(player.getUUID());
        return session == null ? null : session.revision;
    }

    static Predicate<TrackPlacementEndpoint> snapFilter(ServerPlayer player, TrackGraph graph) {
        var session = SESSIONS.get(player.getUUID());
        if (session == null) return point -> true;
        var start = currentStart(graph, session);
        if (start == null) return point -> false;
        if (start.nodeId() == null) return point -> true;
        double gauge = graph.node(start.nodeId()).gauge();
        return point -> connectionConflict(start, point, gauge, graph.node(point.nodeId()).gauge()) == null;
    }

    static boolean validPosition(ServerLevel level, TrackVector point) {
        return TrackSnap.inBounds(level, point)
                && TrackBlockManager.hasLoadedChunk(level, BlockPos.containing(point.x(), point.y(), point.z()));
    }

    private static TrackPlacementEndpoint refresh(TrackGraph graph, TrackPlacementEndpoint endpoint) {
        return endpoint.nodeId() == null ? endpoint
                : new TrackPlacementEndpoint(endpoint.nodeId(), graph.node(endpoint.nodeId()).position());
    }

    private static TrackPlacementEndpoint currentStart(TrackGraph graph, Session session) {
        try {
            var start = refresh(graph, session.start);
            return validPosition(session.level, start.position()) ? start : null;
        } catch (TrackGraphException exception) {
            // A command or another player may have removed the selected node.
            return null;
        }
    }

    private static boolean refreshStart(ServerPlayer player, TrackGraph graph, Session session) {
        var start = currentStart(graph, session);
        if (start == null) {
            clear(player, Feedback.STALE_START);
            return false;
        }
        session.start = start;
        return true;
    }

    private static Feedback validate(TrackGraph graph, Session session) {
        session.validation = validateGeometry(graph, session);
        return session.validation;
    }

    private static Feedback connectionConflict(TrackPlacementEndpoint a, TrackPlacementEndpoint b, double gaugeA, double gaugeB) {
        if (a.nodeId() == null || b.nodeId() == null) return null;
        if (a.nodeId().equals(b.nodeId())) return Feedback.SAME_NODE;
        return gaugeA != gaugeB ? Feedback.GAUGE_MISMATCH : null;
    }

    private static Feedback validateGeometry(TrackGraph graph, Session session) {
        var a = session.start;
        var b = session.end;
        double gaugeA = a.nodeId() == null ? DEFAULT_GAUGE : graph.node(a.nodeId()).gauge();
        double gaugeB = b.nodeId() == null ? DEFAULT_GAUGE : graph.node(b.nodeId()).gauge();
        session.gauge = a.nodeId() != null ? gaugeA : gaugeB;
        var conflict = connectionConflict(a, b, gaugeA, gaugeB);
        if (conflict != null) return conflict;
        try {
            var geometry = TrackPlacementGeometry.create(a.position(), b.position(), session.gauge,
                    session.startCurve, session.endCurve, session.startVertical, session.endVertical,
                    session.startContact != null, session.endContact != null);
            return geometry.getLength() <= TrackPlacementGeometry.MAX_LENGTH ? Feedback.READY : Feedback.TOO_LONG;
        } catch (VerticalTrackGeometry.InvalidHandlesException exception) {
            return Feedback.VERTICAL_HANDLES;
        } catch (IllegalArgumentException exception) {
            return Feedback.INVALID_GEOMETRY;
        }
    }

    private static void confirm(ServerPlayer player, Session session, String modelId) {
        TrackGraph graph = graph(player);
        if (graph == null || !refreshStart(player, graph, session) || !refreshEnd(player, graph, session)) return;
        updateInferredVertical(graph, session);
        Feedback result = validate(graph, session);
        if (result != Feedback.READY) {
            publish(player, session, result);
            return;
        }
        // All input validation precedes the graph's atomic commit; sync sees both endpoint nodes.
        UUID id = UUID.randomUUID();
        try {
            graph.addPlacement(id, session.start, session.end, session.gauge, modelId,
                    session.startCurve, session.endCurve, session.startEdited, session.endEdited,
                    session.startVertical, session.endVertical, session.startVerticalEdited, session.endVerticalEdited,
                    session.startContact != null, session.endContact != null, session.startManual, session.endManual);
        } catch (TrackGraphException exception) {
            Feedback feedback = switch (exception.reason()) {
                case UNLOADED_VOLUME -> Feedback.UNLOADED_VOLUME;
                case VOLUME_TOO_LARGE -> Feedback.VOLUME_TOO_LARGE;
                case INVALID_POSITION -> Feedback.INVALID_POINT;
                default -> Feedback.INVALID_GEOMETRY;
            };
            publish(player, session, feedback);
            return;
        } catch (IllegalArgumentException exception) {
            session.validation = Feedback.INVALID_GEOMETRY;
            publish(player, session, Feedback.INVALID_GEOMETRY);
            return;
        }
        clear(player, Feedback.CREATED);
        player.sendSystemMessage(Component.translatable("item.unrealtrainmod.track_builder.created", id.toString()));
    }

    private static boolean refreshEnd(ServerPlayer player, TrackGraph graph, Session session) {
        if (session.end == null) return true;
        try {
            session.end = refresh(graph, session.end);
            if (validPosition(player.serverLevel(), session.end.position())) return true;
        } catch (TrackGraphException exception) {
            // The selected end can disappear while its preview is being edited.
        }
        rejectEnd(player, session, Feedback.STALE_END);
        return false;
    }

    private static void rejectEnd(ServerPlayer player, Session session, Feedback feedback) {
        session.end = null;
        session.endManual = null;
        session.endEdited = false;
        session.endContact = null;
        session.endVertical = null;
        session.endVerticalEdited = false;
        session.endVerticalInferred = false;
        session.endFlatPort = false;
        session.fit();
        session.validation = Feedback.START;
        session.changed();
        publish(player, session, feedback);
    }

    private static void publish(ServerPlayer player, Session session, Feedback feedback) {
        PacketDistributor.sendToPlayer(player, new TrackConstructionPayload(player.serverLevel().dimension().location(),
                session == null ? Phase.EMPTY : session.validation == Feedback.READY ? Phase.READY : Phase.START,
                session == null ? null : session.start, session == null ? null : session.end,
                session == null ? DEFAULT_GAUGE : session.gauge, feedback,
                session == null ? EMPTY_REVISION : session.revision,
                session == null ? null : session.startManual, session == null ? null : session.endManual,
                session == null ? null : session.startContact, session == null ? null : session.endContact,
                session == null ? null : session.startVertical, session == null ? null : session.endVertical,
                session != null && session.startFlatPort, session != null && session.endFlatPort,
                session != null && session.startVerticalInferred, session != null && session.endVerticalInferred,
                session == null ? Feedback.START : session.validation));
    }

    public static void cancelCurrentDraft(ServerPlayer player) {
        if (!player.isAlive() || player.isSpectator() || !player.hasPermissions(2)
                || !isConstructionTool(player.getMainHandItem())) return;
        cancel(player);
        TurnoutConstructionManager.cancel(player);
        QuickTrackConstructionManager.cancel(player);
    }

    public static void cancel(ServerPlayer player) {
        if (SESSIONS.containsKey(player.getUUID())) clear(player, Feedback.CANCELLED);
    }

    private static void clear(ServerPlayer player, Feedback feedback) {
        SESSIONS.remove(player.getUUID());
        publish(player, null, feedback);
    }

    private static void playerTick(PlayerTickEvent.Post event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            Session session = SESSIONS.get(player.getUUID());
            if (session != null && !session.matches(player)) clear(player, Feedback.CLEARED);
        }
    }

    private static void playerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer) SESSIONS.remove(event.getEntity().getUUID());
    }

    private static void playerCloned(PlayerEvent.Clone event) {
        if (event.getEntity() instanceof ServerPlayer) SESSIONS.remove(event.getOriginal().getUUID());
    }

    private static void playerChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && SESSIONS.containsKey(player.getUUID())) {
            clear(player, Feedback.CLEARED);
        }
    }

    private static void levelUnloaded(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) SESSIONS.values().removeIf(session -> session.level == level);
    }

    private static void serverStopped(ServerStoppedEvent event) { SESSIONS.clear(); }

    private static final class Session {
        final ServerPlayer player;
        final ServerLevel level;
        TrackPlacementEndpoint start;
        TrackPlacementEndpoint end;
        TrackCurveParameters startCurve;
        TrackCurveParameters endCurve;
        boolean startEdited;
        boolean endEdited;
        TrackCurveParameters startManual, endManual;
        TrackCurveFit.Connection startContact, endContact;
        TrackVerticalCurveParameters startVertical;
        TrackVerticalCurveParameters endVertical;
        boolean startVerticalEdited;
        boolean endVerticalEdited;
        boolean startVerticalInferred;
        boolean endVerticalInferred;
        boolean startFlatPort;
        boolean endFlatPort;
        UUID revision = UUID.randomUUID();
        UUID editorId;
        boolean editStart;
        double editorYaw;
        double gauge;
        Feedback validation = Feedback.START;

        Session(ServerPlayer player, TrackPlacementEndpoint start) {
            this.player = player;
            level = player.serverLevel();
            this.start = start;
        }

        TrackCurveFit.Handles fit(TrackCurveParameters first, TrackCurveParameters last) {
            return TrackCurveFit.ordinary(start.position(), end == null ? null : end.position(),
                    first, last, startContact, endContact);
        }

        void fit() {
            var handles = fit(startManual, endManual);
            startCurve = handles.start();
            endCurve = handles.end();
        }

        void changed() {
            revision = UUID.randomUUID();
            editorId = null;
        }

        boolean matches(ServerPlayer current) {
            return player == current && level == current.serverLevel() && current.isAlive() && current.hasPermissions(2);
        }
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.item.RailPlacerItem;
import com.unrealtrainmod.network.payload.ConfirmTurnoutPayload;
import com.unrealtrainmod.network.payload.OpenTrackCurvePayload;
import com.unrealtrainmod.network.payload.OpenTrackCurvePayload.ConstructionKind;
import com.unrealtrainmod.network.payload.SetTrackCurvePayload;
import com.unrealtrainmod.network.payload.TrackConstructionPayload.Feedback;
import com.unrealtrainmod.network.payload.TurnoutConstructionPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsPayload;
import com.unrealtrainmod.network.payload.TurnoutSettingsResultPayload.Result;
import com.unrealtrainmod.registry.ModAttachments;
import com.unrealtrainmod.track.AssemblyPlacementGeometry;
import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackGraphException;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import com.unrealtrainmod.track.assembly.SwitchPosition;
import com.unrealtrainmod.track.assembly.TrackAssemblyDefinition;
import com.unrealtrainmod.track.assembly.TrackAssemblyInstance;
import com.unrealtrainmod.track.block.TrackBlockManager;
import com.unrealtrainmod.track.model.NativeTurnoutCatalog;
import com.unrealtrainmod.track.model.RailCatalog;
import com.unrealtrainmod.track.model.RailDefinition;
import com.unrealtrainmod.train.TrainManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.minecraft.ChatFormatting;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Server-owned endpoint drafts and placement of the previewed layout. */
public final class TurnoutConstructionManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(TurnoutConstructionManager.class);
    private static final Map<UUID, Session> SESSIONS = new HashMap<>();
    private TurnoutConstructionManager() {}

    public static void register(IEventBus bus) {
        bus.addListener(TurnoutConstructionManager::tick);
        bus.addListener(TurnoutConstructionManager::logout);
        bus.addListener(TurnoutConstructionManager::clonePlayer);
        bus.addListener(TurnoutConstructionManager::dimensionChanged);
        bus.addListener(TurnoutConstructionManager::unload);
        bus.addListener(TurnoutConstructionManager::stop);
    }

    public static boolean hasDraft(ServerPlayer player) { return SESSIONS.containsKey(player.getUUID()); }

    public static TrackConstructionType draftType(ServerPlayer player) {
        var session = SESSIONS.get(player.getUUID());
        return session != null && session.matches(player) ? session.kind : null;
    }

    public static void cancel(ServerPlayer player) { clear(player, Feedback.CANCELLED); }

    public static void openSettings(ServerPlayer player) {
        if (!player.isAlive() || player.isSpectator() || !player.hasPermissions(2)) {
            clear(player, Feedback.NO_PERMISSION);
            return;
        }
        var session = SESSIONS.get(player.getUUID());
        if (session == null || !session.matches(player)) return;
        publish(player, session, validate(player, session));
    }

    public static Result changeSettings(ServerPlayer player, TurnoutSettingsPayload payload) {
        if (!player.isAlive() || player.isSpectator() || !player.hasPermissions(2)) return Result.NO_PERMISSION;
        if (player.getInventory().selected != payload.hotbarSlot()
                || !player.getMainHandItem().is(UnrealTrainMod.TURNOUT_BUILDER.get())
                || !player.serverLevel().dimension().location().equals(payload.dimension())) return Result.INVALID_ITEM;
        var session = SESSIONS.get(player.getUUID());
        if (payload.kind() == null) {
            return session != null && session.matches(player) && cycleDiagonal(player, session, payload.alternateRevision())
                    ? Result.SUCCESS : Result.ALTERNATE_UNAVAILABLE;
        }
        if (ModAttachments.chosenTurnoutType(player) != payload.kind()) {
            player.setData(ModAttachments.TURNOUT_TYPE, payload.kind());
            if (session != null && session.matches(player)) publish(player, session, validate(player, session));
        }
        return Result.SUCCESS;
    }

    public static void interact(ServerPlayer player, UseOnContext context) {
        if (!player.isAlive() || !player.hasPermissions(2)) { clear(player, Feedback.NO_PERMISSION); return; }
        if (!player.getMainHandItem().is(UnrealTrainMod.TURNOUT_BUILDER.get())) return;
        Session s = SESSIONS.get(player.getUUID());
        if (s != null && !s.matches(player)) { clear(player, Feedback.CLEARED); s = null; }
        if (context.getClickedFace() != Direction.UP) { publish(player, s, Feedback.TOP_FACE); return; }
        try {
            var graph = TrackBlockManager.get(player.serverLevel()).graph();
            var selected = TrackConstructionManager.selectPoint(player, context, graph);
            if (selected == null) {
                publish(player, s, Feedback.INVALID_POINT); return;
            }
            if (selected.nodeId() != null) {
                if (graph.isAssemblyInternalNode(selected.nodeId())) { publish(player, s, Feedback.INVALID_NODE); return; }
                if (!horizontalConnections(graph, selected)) {
                    publish(player, s, Feedback.NON_HORIZONTAL, TurnoutFeedback.message("slope"));
                    return;
                }
            }
            boolean newDraft = s == null;
            if (newDraft) s = new Session(player);
            @SuppressWarnings("null") // A new draft replaces an absent session.
            int index = s.nextIndex();
            Feedback conflict = s.conflict(graph, selected);
            if (conflict != null) {
                if (conflict == Feedback.NON_HORIZONTAL) {
                    publish(player, s, conflict, TurnoutFeedback.message("height",
                            TurnoutFeedback.number(s.points.getFirst().endpoint().position().y()),
                            TurnoutFeedback.number(selected.position().y())));
                } else publish(player, s, conflict);
                return;
            }
            double gauge = selected.nodeId() != null ? graph.node(selected.nodeId()).gauge()
                    : s.hasRetainedGauge() ? s.gauge : RailDefinition.STANDARD_GAUGE;
            var point = new SelectedPoint(selected, connections(graph, selected), Mth.wrapDegrees(player.getYRot()));
            if (index == s.points.size()) {
                s.points.add(point);
            } else {
                var replaced = s.points.set(index, point);
                if (!selected.equals(replaced.endpoint())) s.manual.remove(replaced.endpoint());
            }
            s.gauge = gauge;
            s.preferred = List.of();
            s.invalidate();
            if (newDraft) {
                TrackConstructionManager.cancel(player);
                QuickTrackConstructionManager.cancel(player);
                SESSIONS.put(player.getUUID(), s);
            }
            publish(player, s, validate(player, s));
        } catch (TrackGraphException exception) { publish(player, s, failure(exception)); }
        catch (IllegalStateException exception) {
            LOGGER.error("Cannot select turnout point", exception);
            publish(player, s, Feedback.STORAGE);
        }
    }

    static UUID draftRevision(ServerPlayer player) {
        var session = SESSIONS.get(player.getUUID());
        return session == null ? null : session.revision;
    }

    static Predicate<TrackPlacementEndpoint> snapFilter(ServerPlayer player, TrackGraph graph) {
        var session = SESSIONS.get(player.getUUID());
        return point -> (session == null || session.conflict(graph, point) == null) && horizontalConnections(graph, point);
    }

    private static Set<UUID> connections(TrackGraph graph, TrackPlacementEndpoint point) {
        return point.nodeId() == null ? Set.of() : graph.connections(point.nodeId()).stream()
                .map(value -> value.segmentId()).collect(Collectors.toSet());
    }

    private static boolean horizontalConnections(TrackGraph graph, TrackPlacementEndpoint point) {
        for (var connection : graph.connections(point.nodeId())) {
            var geometry = graph.segment(connection.segmentId()).geometry();
            if (Math.abs(geometry.sample(connection.fromStart() ? 0 : geometry.getLength()).tangent().y()) > 1e-6) return false;
        }
        return true;
    }

    private static Feedback refresh(TrackGraph graph, Session s) {
        try {
            for (var selected : s.points) {
                var point = selected.endpoint();
                if (!TrackConstructionManager.validPosition(s.level, point.position())) return Feedback.INVALID_POINT;
                if (point.nodeId() == null) continue;
                var node = graph.node(point.nodeId());
                if (!node.position().equals(point.position()) || node.gauge() != s.gauge
                        || graph.isAssemblyInternalNode(node.id()) || !connections(graph, point).equals(selected.external())) {
                    return Feedback.INVALID_NODE;
                }
                if (!horizontalConnections(graph, point)) return Feedback.NON_HORIZONTAL;
            }
            return null;
        } catch (TrackGraphException exception) { return Feedback.INVALID_NODE; }
    }

    private static Feedback validate(ServerPlayer player, Session s) {
        try {
            var modelId = RailPlacerItem.constructionModel(player);
            var kind = ModAttachments.turnoutType(player);
            if (kind != s.kind || !Objects.equals(modelId, s.modelId)) {
                if (kind != s.kind) {
                    s.manual.clear();
                    s.preferred = List.of();
                    if (s.points.size() > kind.pointCount()) {
                        s.points.subList(kind.pointCount(), s.points.size()).clear();
                        if (s.points.stream().noneMatch(point -> point.endpoint().nodeId() != null)) {
                            s.gauge = RailDefinition.STANDARD_GAUGE;
                        }
                    }
                }
                s.modelId = modelId;
                s.kind = kind;
                s.invalidate();
            }
            var blocks = TrackBlockManager.get(s.level);
            var graph = blocks.graph();
            var stale = refresh(graph, s);
            if (stale != null) {
                if (!s.input.isEmpty()) s.invalidate();
                return s.validation = stale;
            }
            if (s.points.size() < s.kind.pointCount()) return s.validation = Feedback.TURNOUT_POINTS;
            if (s.modelId == null) return s.validation = Feedback.SELECT_MODEL;
            if (!RailCatalog.contains(s.modelId)) return s.validation = Feedback.MISSING_MODEL;
            if (!RailCatalog.selectable(s.modelId, false, s.kind)) return s.validation = Feedback.TURNOUT_MODEL_MISMATCH;

            var input = s.points.stream().map(selected -> {
                var point = selected.endpoint();
                var saved = point.nodeId() == null ? null : graph.node(point.nodeId()).curve();
                return new TurnoutPlacementSolver.Endpoint(point, TrackConstructionManager.outwardHorizontal(graph, point),
                        saved, s.manual.get(point));
            }).toList();
            if (!input.equals(s.input)) {
                if (!s.input.isEmpty()) s.invalidate();
                s.input = input;
            }
            return s.validation = solve(blocks, s);
        } catch (TrackGraphException exception) { return s.validation = failure(exception); }
        catch (IllegalArgumentException exception) { return s.validation = Feedback.INVALID_GEOMETRY; }
        catch (IllegalStateException exception) {
            LOGGER.error("Cannot validate turnout", exception);
            return s.validation = Feedback.STORAGE;
        }
    }

    private static Feedback solve(TrackBlockManager blocks, Session s) {
        if (s.solveFeedback == null) {
            if (s.pendingSolve == null) {
                var input = s.input;
                var preferred = s.preferred;
                var kind = s.kind;
                double gauge = s.gauge;
                boolean nativeModel = NativeTurnoutCatalog.contains(s.modelId);
                var cancelled = new AtomicBoolean();
                s.solveCancelled = cancelled;
                s.pendingSolve = CompletableFuture.supplyAsync(
                        () -> TurnoutPlacementSolver.solve(kind, nativeModel, gauge, input, preferred, cancelled::get),
                        net.minecraft.Util.backgroundExecutor());
                return Feedback.TURNOUT_SOLVING;
            }
            if (!s.pendingSolve.isDone()) return Feedback.TURNOUT_SOLVING;
            try {
                var result = s.pendingSolve.join();
                s.layout = result.layout();
                s.preferred = s.layout.points();
                s.solveFeedback = result.feedback();
                s.detail = TurnoutFeedback.describe(s.kind, result.diagnostic());
            } catch (CompletionException exception) {
                LOGGER.warn("Cannot resolve turnout draft for {}", s.player.getUUID(), exception.getCause());
                s.solveFeedback = Feedback.INVALID_GEOMETRY;
            } finally {
                s.pendingSolve = null;
                s.solveCancelled = null;
            }
            s.newRevision();
        }
        // Failed hardware checks can still supply a curve for the wireframe and wrench.
        if (s.solveFeedback != Feedback.READY) return s.solveFeedback;
        var layout = s.layout;
        var prepared = blocks.graph().prepareAssembly(s.kind, layout.points(), s.gauge, layout.curves(), layout.edited(),
                s.modelId.toString(), layout.geometry());
        blocks.validatePlacement(prepared.segments());
        return Feedback.READY;
    }

    private static boolean canSwitchDiagonal(Session s) {
        return s.kind == TrackConstructionType.SINGLE_CROSSOVER && s.layout != null
                && s.validation != Feedback.INVALID_NODE && s.validation != Feedback.INVALID_POINT
                && s.validation != Feedback.NON_HORIZONTAL && s.validation != Feedback.STORAGE;
    }

    private static boolean cycleDiagonal(ServerPlayer player, Session s, UUID revision) {
        var feedback = validate(player, s);
        boolean swapped = revision.equals(s.revision) && canSwitchDiagonal(s);
        if (swapped) {
            s.preferred = TurnoutPlacementSolver.otherDiagonal(s.layout.points());
            s.invalidate();
            feedback = validate(player, s);
        }
        publish(player, s, feedback);
        return swapped;
    }

    public static void edit(ServerPlayer player) {
        var s = SESSIONS.get(player.getUUID());
        if (s == null || !s.matches(player)) { clear(player, Feedback.NO_DRAFT); return; }
        if (!player.getMainHandItem().is(UnrealTrainMod.TRACK_WRENCH.get())) { publish(player, s, Feedback.INVALID_ITEM); return; }
        validate(player, s);
        if (s.layout == null || s.validation == Feedback.INVALID_NODE || s.validation == Feedback.INVALID_POINT
                || s.validation == Feedback.NON_HORIZONTAL || s.validation == Feedback.STORAGE) {
            publish(player, s, s.validation); return;
        }
        Vec3 eye = player.getEyePosition(), end = eye.add(player.getLookAngle().scale(player.blockInteractionRange()));
        int selected = -1;
        double nearest = Double.POSITIVE_INFINITY;
        var points = s.layout.points();
        for (int i = 0; i < points.size(); i++) {
            double hit = TrackConstructionManager.hitDistance(points.get(i), eye, end);
            if (hit < nearest) { nearest = hit; selected = i; }
        }
        if (selected < 0) { publish(player, s, Feedback.AIM_NODE); return; }
        var point = points.get(selected);
        if (!TrackConstructionManager.canEditPoint(player, point)) { publish(player, s, Feedback.INVALID_POINT); return; }
        s.editorId = UUID.randomUUID();
        s.editPoint = selected;
        publish(player, s, s.validation);
        var initial = AssemblyPlacementGeometry.defaults(s.kind, points.stream().map(TrackPlacementEndpoint::position).toList(),
                s.layout.curves(), 0).get(selected);
        PacketDistributor.sendToPlayer(player, new OpenTrackCurvePayload(s.dimension(), s.revision, s.editorId,
                ConstructionKind.TURNOUT, selected, !s.manual.containsKey(point), initial, true, true,
                new TrackVerticalCurveParameters(0, 1, 0), s.layout.connections().get(selected)));
    }

    public static void setCurve(ServerPlayer player, SetTrackCurvePayload payload) {
        if (!player.isAlive() || player.isSpectator() || !player.hasPermissions(2)) {
            TrackConstructionManager.curveResult(player, payload, false, Feedback.NO_PERMISSION);
            return;
        }
        if (!player.getMainHandItem().is(UnrealTrainMod.TRACK_WRENCH.get())) {
            TrackConstructionManager.curveResult(player, payload, false, Feedback.INVALID_ITEM);
            return;
        }
        var s = SESSIONS.get(player.getUUID());
        int index = payload.endpoint();
        if (s == null || !s.matches(player) || s.layout == null || !s.dimension().equals(payload.dimension())
                || !s.revision.equals(payload.revision()) || index < 0 || index >= s.layout.points().size()
                || (!payload.fromHandle() && (!payload.editorId().equals(s.editorId) || index != s.editPoint))) {
            TrackConstructionManager.curveResult(player, payload, false, Feedback.STALE_EDIT);
            return;
        }
        validate(player, s);
        var layout = s.layout;
        if (layout == null || !s.revision.equals(payload.revision())) {
            TrackConstructionManager.curveResult(player, payload, false, Feedback.STALE_EDIT);
            return;
        }
        Feedback error = null;
        if (s.validation == Feedback.INVALID_NODE || s.validation == Feedback.INVALID_POINT
                || s.validation == Feedback.NON_HORIZONTAL || s.validation == Feedback.STORAGE) error = s.validation;
        else if (!payload.fromHandle() && !TrackConstructionManager.canEditPoint(player, layout.points().get(index))) error = Feedback.INVALID_POINT;
        else if (payload.verticalEdited() || (payload.fromHandle() && !payload.horizontalEdited())) {
            error = Feedback.INVALID_PARAMETERS;
        }
        TrackCurveParameters curve = null;
        if (error == null && payload.horizontalEdited()) {
            try {
                var connection = layout.connections().get(index);
                curve = payload.horizontalCurve(layout.curves().get(index), connection == null ? null : connection.angle());
                if (payload.fromHandle()) {
                    var positions = layout.points().stream().map(TrackPlacementEndpoint::position).toList();
                    var old = AssemblyPlacementGeometry.defaults(s.kind, positions, layout.curves(), 0).get(index);
                    var node = positions.get(index);
                    boolean locked = connection != null;
                    if (!TrackConstructionManager.canUseHandle(player,
                            TrackHandle.horizontal(node, null, old, locked),
                            curve == null ? null : TrackHandle.horizontal(node, null, curve, locked))) error = Feedback.INVALID_POINT;
                }
            } catch (IllegalArgumentException exception) { error = Feedback.INVALID_PARAMETERS; }
        }
        if (error != null) {
            TrackConstructionManager.curveResult(player, payload, false, error);
            return;
        }
        if (payload.horizontalEdited()) {
            var point = layout.points().get(index);
            if (curve == null) s.manual.remove(point);
            else s.manual.put(point, curve);
            s.invalidate();
        } else {
            s.editorId = null;
        }
        var feedback = validate(player, s);
        publish(player, s, feedback);
        TrackConstructionManager.curveResult(player, payload, true, feedback);
    }

    /** Native item interaction re-syncs the draft when no client revision was supplied. */
    public static void place(ServerPlayer player) {
        var s = SESSIONS.get(player.getUUID());
        if (s == null) return;
        if (!s.matches(player)) { clear(player, Feedback.NO_PERMISSION); return; }
        if (!player.getMainHandItem().is(UnrealTrainMod.RAIL_PLACER.get())) { publish(player, s, Feedback.INVALID_ITEM); return; }
        publish(player, s, validate(player, s));
    }

    public static void confirm(ServerPlayer player, ConfirmTurnoutPayload payload) {
        var s = SESSIONS.get(player.getUUID());
        if (s == null || !s.dimension().equals(payload.dimension())) return;
        if (!s.matches(player)) { clear(player, Feedback.NO_PERMISSION); return; }
        if (!player.getMainHandItem().is(UnrealTrainMod.RAIL_PLACER.get())) return;
        if (!player.canInteractWithBlock(payload.clicked(), 0) || !TrackBlockManager.hasLoadedChunk(s.level, payload.clicked())) {
            publish(player, s, Feedback.INVALID_POINT); return;
        }
        var feedback = validate(player, s);
        if (feedback != Feedback.READY || !s.revision.equals(payload.revision())) {
            publish(player, s, feedback); return;
        }
        try {
            var graph = TrackBlockManager.get(s.level).graph();
            var layout = s.layout;
            var assembly = graph.createAssembly(s.kind, layout.points(), s.gauge, layout.curves(), layout.edited(),
                    s.modelId.toString(), layout.geometry());
            clear(player, Feedback.CREATED);
            player.sendSystemMessage(Component.translatable("item.unrealtrainmod.turnout_builder.created." + s.kind.getSerializedName(),
                    assembly.id().toString()));
        } catch (TrackGraphException exception) { publish(player, s, failure(exception)); }
        catch (IllegalArgumentException exception) { publish(player, s, Feedback.INVALID_GEOMETRY); }
        catch (IllegalStateException exception) {
            LOGGER.error("Cannot place turnout", exception);
            publish(player, s, Feedback.STORAGE);
        }
    }

    private static Feedback failure(TrackGraphException exception) {
        return switch (exception.reason()) {
            case UNKNOWN_NODE, NODE_CONNECTED -> Feedback.INVALID_NODE;
            case UNLOADED_VOLUME -> Feedback.UNLOADED_VOLUME;
            case VOLUME_TOO_LARGE -> Feedback.VOLUME_TOO_LARGE;
            case VEHICLE_PRESENT -> Feedback.VEHICLE_PRESENT;
            case INVALID_POSITION -> Feedback.INVALID_POINT;
            case GAUGE_MISMATCH -> Feedback.GAUGE_MISMATCH;
            default -> Feedback.INVALID_GEOMETRY;
        };
    }

    /** Called only from the server's native item interaction, never from an instance-ID request. */
    public static void switchAt(ServerPlayer player, UseOnContext context) {
        if (!player.isAlive() || !player.hasPermissions(2)) { message(player, Feedback.NO_PERMISSION, ""); return; }
        if (!player.getMainHandItem().is(UnrealTrainMod.TRACK_WRENCH.get()) || context == null
                || !player.canInteractWithBlock(context.getClickedPos(), 0)
                || !TrackBlockManager.hasLoadedChunk(player.serverLevel(), context.getClickedPos())
                || player.getEyePosition().distanceToSqr(context.getClickLocation())
                    > player.blockInteractionRange() * player.blockInteractionRange()) {
            message(player, Feedback.INVALID_POINT, ""); return;
        }
        try {
            var blocks = TrackBlockManager.get(player.serverLevel());
            var graph = blocks.graph();
            var ids = blocks.segmentsAt(context.getClickedPos()).stream().map(t -> graph.assemblyForSegment(t.id()))
                    .filter(Objects::nonNull).map(TrackAssemblyInstance::id).distinct().toList();
            if (ids.size() != 1) {
                player.displayClientMessage(Component.translatable("item.unrealtrainmod.turnout_builder."
                        + (ids.isEmpty() ? "aim_turnout" : "ambiguous")).withStyle(ChatFormatting.RED), true);
                return;
            }
            TrainManager.get(player.serverLevel()).refreshTurnoutOccupancy();
            var assembly = graph.assembly(ids.getFirst());
            if (assembly.state().controls().isEmpty()) {
                player.displayClientMessage(Component.translatable("commands.unrealtrainmod.turnout.no_controls")
                        .withStyle(ChatFormatting.GRAY), true);
                return;
            }
            if (assembly.occupant() != null) {
                player.displayClientMessage(Component.translatable("item.unrealtrainmod.turnout_builder.occupied",
                        assembly.occupant().toString()).withStyle(ChatFormatting.RED), true); return;
            }
            var current = assembly.state();
            if (assembly.definition() == TrackAssemblyDefinition.DOUBLE_SLIP) {
                String path = TrackAssemblyDefinition.nextDoubleSlipPath(current);
                graph.setAssemblyState(assembly.id(), TrackAssemblyDefinition.doubleSlipState(path, current));
                var route = assembly.definition().routes().get(path);
                player.displayClientMessage(Component.translatable("item.unrealtrainmod.turnout_builder.switched",
                        Component.literal(route.entrance() + "↔" + route.exit()))
                        .withStyle(ChatFormatting.GREEN), true);
                return;
            }
            if (!current.controls().containsKey("main")) {
                boolean straight = current.controls().values().stream().allMatch(position -> position == SwitchPosition.NORMAL);
                var next = straight ? SwitchPosition.REVERSE : SwitchPosition.NORMAL;
                var updated = current;
                for (String control : current.controls().keySet()) updated = updated.withControl(control, next);
                graph.setAssemblyState(assembly.id(), updated);
                player.displayClientMessage(Component.translatable("item.unrealtrainmod.turnout_builder.switched",
                        Component.translatable("commands.unrealtrainmod.turnout." + (next == SwitchPosition.NORMAL
                                ? "crossover_straight" : "crossover_diverging")))
                        .withStyle(ChatFormatting.GREEN), true);
                return;
            }
            var next = current.controls().get("main") == SwitchPosition.NORMAL
                    ? SwitchPosition.REVERSE : SwitchPosition.NORMAL;
            graph.setAssemblyState(assembly.id(), current.withControl("main", next));
            player.displayClientMessage(Component.translatable("item.unrealtrainmod.turnout_builder.switched",
                    Component.translatable("commands.unrealtrainmod.turnout." + (next == SwitchPosition.NORMAL ? "line_one" : "line_two")))
                    .withStyle(ChatFormatting.GREEN), true);
        } catch (IllegalStateException exception) { message(player, Feedback.STORAGE, ""); }
    }


    private static void message(ServerPlayer player, Feedback feedback, String detail) {
        player.displayClientMessage(Component.translatable(feedback.translationKey(), detail).withStyle(ChatFormatting.RED), true);
    }
    private static void publish(ServerPlayer player, Session s, Feedback feedback) {
        publish(player, s, feedback, s != null && feedback == s.solveFeedback ? s.detail : null);
    }

    private static void publish(ServerPlayer player, Session s, Feedback feedback, Component detail) {
        var layout = s == null ? null : s.layout;
        List<TrackPlacementEndpoint> points = layout != null ? layout.points()
                : s == null ? List.of() : s.points.stream().map(SelectedPoint::endpoint).toList();
        var yawByEndpoint = s == null ? Map.<TrackPlacementEndpoint, Float>of() : s.points.stream()
                .collect(Collectors.toMap(SelectedPoint::endpoint, SelectedPoint::placementYaw));
        var placementYaws = points.stream().map(yawByEndpoint::get).toList();
        PacketDistributor.sendToPlayer(player, new TurnoutConstructionPayload(player.serverLevel().dimension().location(),
                s == null ? new UUID(0, 0) : s.revision, s == null ? null : s.kind, points, placementYaws,
                s == null ? RailDefinition.STANDARD_GAUGE : s.gauge, layout == null ? List.of() : layout.curves(),
                layout == null ? 0 : layout.lockedPorts(),
                layout != null && layout.geometry() != null, s != null && canSwitchDiagonal(s),
                feedback, s == null ? Feedback.START : s.validation, detail));
    }
    private static void clear(ServerPlayer player, Feedback feedback) {
        var removed = SESSIONS.remove(player.getUUID());
        if (removed != null) removed.cancelSolve();
        if (removed != null || feedback != Feedback.CANCELLED) publish(player, null, feedback);
    }
    private static void tick(PlayerTickEvent.Post event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            var s = SESSIONS.get(player.getUUID());
            if (s != null && !s.matches(player)) clear(player, Feedback.CLEARED);
            else if (s != null && (ModAttachments.turnoutType(player) != s.kind
                    || !Objects.equals(RailPlacerItem.constructionModel(player), s.modelId)
                    || s.pendingSolve != null && s.pendingSolve.isDone())) {
                publish(player, s, validate(player, s));
            }
        }
    }
    private static void discard(UUID id) {
        var removed = SESSIONS.remove(id); if (removed != null) removed.cancelSolve();
    }
    private static void logout(PlayerEvent.PlayerLoggedOutEvent event) { discard(event.getEntity().getUUID()); }
    private static void clonePlayer(PlayerEvent.Clone event) { discard(event.getOriginal().getUUID()); }
    private static void dimensionChanged(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) clear(player, Feedback.CLEARED);
    }
    private static void unload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) SESSIONS.values().removeIf(s -> {
            if (s.level != level) return false; s.cancelSolve(); return true;
        });
    }
    private static void stop(ServerStoppedEvent event) { SESSIONS.values().forEach(Session::cancelSolve); SESSIONS.clear(); }

    private record SelectedPoint(TrackPlacementEndpoint endpoint, Set<UUID> external, float placementYaw) {}

    private static final class Session {
        final ServerPlayer player;
        final ServerLevel level;
        final List<SelectedPoint> points = new ArrayList<>();
        final Map<TrackPlacementEndpoint, TrackCurveParameters> manual = new HashMap<>();
        ResourceLocation modelId;
        TrackConstructionType kind;
        List<TrackPlacementEndpoint> preferred = List.of();
        List<TurnoutPlacementSolver.Endpoint> input = List.of();
        double gauge = RailDefinition.STANDARD_GAUGE;
        UUID revision = UUID.randomUUID(), editorId;
        int editPoint;
        Feedback validation = Feedback.TURNOUT_POINTS;
        Feedback solveFeedback;
        Component detail;
        TurnoutPlacementSolver.Layout layout;
        CompletableFuture<TurnoutPlacementSolver.Result> pendingSolve;
        AtomicBoolean solveCancelled;
        Session(ServerPlayer player) {
            this.player = player;
            level = player.serverLevel();
            kind = ModAttachments.turnoutType(player);
        }
        // The solver can reorder displayed ports. Replacement always uses the original selection order.
        int nextIndex() { return Math.min(points.size(), kind.pointCount() - 1); }
        boolean hasRetainedGauge() {
            for (int i = 0; i < nextIndex(); i++) if (points.get(i).endpoint().nodeId() != null) return true;
            return false;
        }
        Feedback conflict(TrackGraph graph, TrackPlacementEndpoint selected) {
            for (int i = 0; i < nextIndex(); i++) {
                var other = points.get(i).endpoint();
                if (Math.hypot(other.position().x() - selected.position().x(), other.position().z() - selected.position().z()) < 1e-6
                        || selected.nodeId() != null && selected.nodeId().equals(other.nodeId())) return Feedback.SAME_NODE;
                if (Math.abs(other.position().y() - selected.position().y()) > 1e-6) return Feedback.NON_HORIZONTAL;
            }
            return selected.nodeId() != null && hasRetainedGauge() && gauge != graph.node(selected.nodeId()).gauge()
                    ? Feedback.GAUGE_MISMATCH : null;
        }
        void cancelSolve() {
            if (solveCancelled != null) solveCancelled.set(true);
            if (pendingSolve != null) pendingSolve.cancel(false);
            pendingSolve = null;
            solveCancelled = null;
        }
        void invalidate() {
            cancelSolve();
            input = List.of();
            layout = null;
            solveFeedback = null;
            detail = null;
            newRevision();
        }
        void newRevision() {
            revision = UUID.randomUUID();
            editorId = null;
        }
        ResourceLocation dimension() { return level.dimension().location(); }
        boolean matches(ServerPlayer p) {
            return p == player && p.isAlive() && !p.isSpectator() && p.hasPermissions(2) && level == p.serverLevel();
        }
    }
}

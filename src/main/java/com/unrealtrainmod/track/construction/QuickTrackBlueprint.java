/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.blueprint.BlueprintDefinition;
import com.unrealtrainmod.blueprint.BlueprintManager;
import com.unrealtrainmod.blueprint.BlueprintPlacementPlan;
import com.unrealtrainmod.network.payload.QuickTrackDraftPayload;
import com.unrealtrainmod.track.TrackGeometryDefinition;
import com.unrealtrainmod.track.TrackGraph;
import com.unrealtrainmod.track.TrackGraphException;
import com.unrealtrainmod.track.TrackNode;
import com.unrealtrainmod.track.TrackPlacementEndpoint;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.TrackSegment;
import com.unrealtrainmod.track.block.TrackBlockManager;
import com.unrealtrainmod.track.geometry.ParallelTrackGeometry;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.model.NativeTurnoutCatalog;
import com.unrealtrainmod.track.model.RailCatalog;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;

final class QuickTrackBlueprint {
    private static final double NODE_TOLERANCE = 1e-6;

    record Result(List<Line> lines, List<QuickTrackDraftPayload.Piece> preview, TrackBlockManager.RouteFootprint footprint,
                  BlueprintPlacementPlan structure, String issue) {
        TrackGraph.PreparedRoute prepareRoute(TrackGraph graph) {
            var nodes = new ArrayList<TrackNode>();
            var segments = new ArrayList<TrackSegment>();
            for (var line : lines) {
                var prepared = graph.prepareRoute(line.endpoints(), line.pieces().stream().map(ParallelTrackGeometry.Piece::geometry).toList(),
                        line.reference().gauge(), line.reference().railModel().toString());
                nodes.addAll(prepared.newNodes());
                segments.addAll(prepared.segments());
            }
            return new TrackGraph.PreparedRoute(nodes, segments);
        }

        boolean samePlan(Result other) {
            return other != null && preview.equals(other.preview) && Objects.equals(structure, other.structure)
                    && lines.stream().map(Line::endpoints).toList().equals(other.lines.stream().map(Line::endpoints).toList());
        }

        Result failedCommit(String reason) {
            return new Result(lines, preview, footprint, null, reason);
        }
    }

    private record Line(BlueprintDefinition.Reference reference, List<TrackPlacementEndpoint> endpoints,
                        List<ParallelTrackGeometry.Piece> pieces, boolean fitted) {
        TrackPose sample(double station) {
            int lo = 0, hi = pieces.size() - 1;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (station < pieces.get(mid).end()) hi = mid;
                else lo = mid + 1;
            }
            var piece = pieces.get(lo);
            return fitted ? piece.sample(station) : piece.geometry().sample(station - piece.start());
        }
    }

    private QuickTrackBlueprint() {}

    static Result plan(ServerPlayer player, TrackBlockManager blocks, BlueprintDefinition definition,
                       List<TrackPlacementEndpoint> baseEndpoints, List<TrackGeometry> base,
                       double spacing, boolean startB, UUID revision) {
        var lines = new ArrayList<Line>();
        var geometries = new ArrayList<TrackGeometry>();
        var lineByPiece = new ArrayList<Integer>();
        var endNodes = new HashSet<UUID>();
        var baseline = definition.tracks().getFirst();
        var graph = blocks.graph();
        for (int index = 0; index < definition.tracks().size(); index++) {
            var ref = definition.tracks().get(index);
            if (ref.railModel() == null || NativeTurnoutCatalog.contains(ref.railModel()) || RailCatalog.find(ref.railModel()) == null) {
                return failed("line_model@" + index, lines);
            }
            for (var line : lines) {
                var other = line.reference();
                if (Math.abs(ref.y() - other.y()) < TrackPlacementGeometry.DEFAULT_RAIL_SURFACE_OFFSET
                        && Math.abs(ref.x() - other.x()) <= (ref.gauge() + other.gauge()) / 2) {
                    return failed("line_overlap@" + index, lines);
                }
            }
            List<ParallelTrackGeometry.Piece> pieces;
            List<TrackPlacementEndpoint> ends;
            try {
                if (index == 0) {
                    pieces = basePieces(base);
                    ends = baseEndpoints;
                    checkNode(graph, ends.getFirst(), pieces.getFirst().geometry().sample(0), true);
                    var last = pieces.getLast().geometry();
                    checkNode(graph, ends.getLast(), last.sample(last.getLength()), false);
                } else {
                    pieces = ParallelTrackGeometry.fit(base, ref.x() - baseline.x(), ref.y() - baseline.y(),
                            ref.gauge(), QuickTrackDraftPayload.MAX_BLUEPRINT_PIECES - geometries.size());
                    ends = endpoints(graph, pieces);
                }
            } catch (TrackGraphException exception) {
                return failed("line_node@" + index, lines);
            } catch (IllegalArgumentException exception) {
                return failed("line_fit@" + index, lines);
            }
            for (var end : List.of(ends.getFirst(), ends.getLast())) {
                if (end.nodeId() != null && !endNodes.add(end.nodeId())) return failed("line_node@" + index, lines);
            }
            lines.add(new Line(ref, ends, pieces, index != 0));
            for (var piece : pieces) {
                geometries.add(piece.geometry());
                lineByPiece.add(index);
            }
        }
        var footprint = blocks.checkRoute(geometries);
        var occupied = new HashMap<BlockPos, Integer>();
        var preview = new ArrayList<QuickTrackDraftPayload.Piece>();
        String issue = "";
        for (int i = 0; i < geometries.size(); i++) {
            int index = lineByPiece.get(i);
            var line = lines.get(index);
            var geometry = geometries.get(i);
            String failure = switch (footprint.failures().get(i)) {
                case null -> "";
                case UNLOADED_VOLUME -> "line_unloaded";
                case VOLUME_TOO_LARGE -> "line_volume";
                case VEHICLE_PRESENT -> "line_vehicle";
                default -> "line_bounds";
            };
            if (failure.isEmpty()) {
                for (var cell : footprint.volumes().get(i).keySet()) {
                    if (!player.serverLevel().mayInteract(player, cell)
                            || !player.mayUseItemAt(cell, Direction.UP, player.getMainHandItem())) {
                        failure = "line_permission";
                        break;
                    }
                    var previous = occupied.putIfAbsent(cell, index);
                    if ((previous != null && previous != index) || blocks.segmentsAt(cell).stream()
                            .anyMatch(segment -> !allowedAtEnd(line, segment, cell))) {
                        failure = "line_overlap";
                        break;
                    }
                }
            }
            if (issue.isEmpty() && !failure.isEmpty()) issue = failure + "@" + index;
            preview.add(describe(geometry, line.reference().gauge(), failure.isEmpty()));
        }
        if (!issue.isEmpty()) return new Result(lines, List.copyOf(preview), footprint, null, issue);

        BlueprintPlacementPlan structure = null;
        try {
            double length = lines.getFirst().pieces().getLast().end();
            if (definition.a().nodes().isEmpty() && (!definition.alternating() || definition.b().nodes().isEmpty())) {
                structure = new BlueprintPlacementPlan(List.of(), length);
            } else {
                structure = BlueprintPlacementPlan.generateAlong(definition, length, spacing, startB, revision,
                        station -> lines.stream().map(line -> line.sample(station)).toList());
                BlueprintManager.validateQuickPlan(player, structure);
            }
        } catch (IllegalArgumentException exception) {
            var key = exception.getMessage();
            issue = key != null && key.matches("[a-z_]+(@[0-9]+)?") ? key : "path";
        }
        return new Result(List.copyOf(lines), List.copyOf(preview), footprint, structure, issue);
    }

    private static Result failed(String issue, List<Line> lines) {
        var preview = lines.stream().flatMap(line -> line.pieces().stream()
                .map(piece -> describe(piece.geometry(), line.reference().gauge(), false))).toList();
        return new Result(List.of(), preview, null, null, issue);
    }

    private static QuickTrackDraftPayload.Piece describe(TrackGeometry geometry, double gauge, boolean valid) {
        return new QuickTrackDraftPayload.Piece(gauge, geometry.sample(0).position(),
                geometry.sample(geometry.getLength()).position(), TrackGeometryDefinition.from(geometry), valid);
    }

    private static List<ParallelTrackGeometry.Piece> basePieces(List<TrackGeometry> base) {
        var pieces = new ArrayList<ParallelTrackGeometry.Piece>();
        double station = 0;
        for (var geometry : base) {
            double end = station + geometry.getLength();
            pieces.add(new ParallelTrackGeometry.Piece(station, end, geometry));
            station = end;
        }
        return List.copyOf(pieces);
    }

    private static List<TrackPlacementEndpoint> endpoints(TrackGraph graph, List<ParallelTrackGeometry.Piece> pieces) {
        var result = new ArrayList<TrackPlacementEndpoint>();
        result.add(endpoint(graph, pieces.getFirst().geometry().sample(0), true));
        for (int i = 0; i < pieces.size(); i++) {
            var geometry = pieces.get(i).geometry();
            var end = geometry.sample(geometry.getLength());
            result.add(i + 1 == pieces.size() ? endpoint(graph, end, false) : new TrackPlacementEndpoint(null, end.position()));
        }
        return List.copyOf(result);
    }

    private static TrackPlacementEndpoint endpoint(TrackGraph graph, TrackPose pose, boolean first) {
        var raw = pose.position();
        var snapped = TrackConstructionManager.snap(graph, raw);
        var point = snapped.position();
        if (snapped.nodeId() == null || Math.hypot(Math.hypot(point.x() - raw.x(), point.z() - raw.z()), point.y() - raw.y())
                > NODE_TOLERANCE) return new TrackPlacementEndpoint(null, raw);
        checkNode(graph, snapped, pose, first);
        return snapped;
    }

    private static void checkNode(TrackGraph graph, TrackPlacementEndpoint endpoint, TrackPose pose, boolean first) {
        if (endpoint.nodeId() == null) return;
        var id = endpoint.nodeId();
        if (graph.isAssemblyInternalNode(id) || graph.connections(id).size() > 1 || graph.node(id).gauge() != pose.gauge()) {
            throw new TrackGraphException(TrackGraphException.Reason.NODE_CONNECTED);
        }
        var continuation = QuickTrackConstructionManager.continuation(graph, endpoint, first);
        var tangent = pose.tangent();
        double horizontal = Math.hypot(tangent.x(), tangent.z());
        var direction = continuation.direction();
        if ((direction != null && (direction.x() * tangent.x() + direction.z() * tangent.z()) / horizontal < .99999)
                || (Double.isFinite(continuation.grade()) && Math.abs(continuation.grade() - tangent.y() / horizontal) > 1e-5)) {
            throw new TrackGraphException(TrackGraphException.Reason.NODE_CONNECTED);
        }
    }

    private static boolean allowedAtEnd(Line line, TrackSegment segment, BlockPos cell) {
        for (var end : List.of(line.endpoints().getFirst(), line.endpoints().getLast())) {
            var id = end.nodeId();
            if (id == null || !id.equals(segment.startNodeId()) && !id.equals(segment.endNodeId())) continue;
            var position = end.position();
            if (cell.distToCenterSqr(position.x(), position.y(), position.z()) <= 9) return true;
        }
        return false;
    }
}

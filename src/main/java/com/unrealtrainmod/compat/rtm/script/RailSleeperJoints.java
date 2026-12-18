/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import static com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.RtmEndGrid.PITCH;
import static com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.RtmEndGrid.REACH;

import com.unrealtrainmod.client.track.PackRailProxy.ScriptParts;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.joml.Matrix4f;

/** Shared half-block grid for independent sleeper parts on RTM rails and switches. */
final class RailSleeperJoints {
    private static final double HALF = PITCH / 2;
    private record Shift(Matrix4f original, Matrix4f aligned) {}
    private final Map<String, List<Shift>> shifts = new HashMap<>();

    RailSleeperJoints(ScriptParts parts, RailScriptTile tile) {
        var start = tile.getStartPoint();
        boolean turnout = tile.getSwitch() != null;
        for (var map : tile.getAllRailMaps()) {
            int split = map.getSplitCount();
            if (split == 0) continue;
            double limit = Math.min(6, map.getLength() / (turnout ? 4 : 2));
            for (boolean exit : List.of(false, true)) {
                var port = pose(map.sample(split, exit ? split : 0), start);
                parts.sleepers().forEach((name, rows) -> {
                    double offset = exit ? -rows.last() : rows.first();
                    // Use the script's sample number for phase, the real pose for matching.
                    // Each coincident row then has the port's tangent even on a curved branch.
                    for (int i = 0; i * 2 < split && i * PITCH <= limit; i++) {
                        double outer = i * PITCH + offset;
                        if (outer > REACH + .001) break;
                        // At a tie, bring a delayed first module towards the joint. Keep the
                        // remaining rows one full pitch apart, including the forced last sample.
                        double target = outer > .001 && i < rows.count()
                                ? Math.ceil((outer - .001) / PITCH) * PITCH - HALF
                                : Math.floor((outer + .001) / PITCH) * PITCH + HALF;
                        if (target + rows.last() - rows.first() > limit) break;
                        double distance = target - offset;
                        var aligned = new Matrix4f(port).translate(0, 0, (float)(exit ? -distance : distance));
                        var original = i == 0 ? port : pose(map.sample(split, exit ? split - i : i), start);
                        shifts.computeIfAbsent(name, ignored -> new ArrayList<>()).add(new Shift(original, aligned));
                    }
                });
            }
        }
    }

    Matrix4f align(Source source, Matrix4f original) {
        var candidates = shifts.get(source.part());
        if (candidates != null) for (var shift : candidates)
            if (original.equals(shift.original, .0001f)) return shift.aligned;
        return original;
    }

    void add(RailStaticSnapshot snapshot, Matrix4f original, List<Source> sources) {
        // Keep unaffected batches together. Snapshot.add converts its matrix to chunk space.
        int first = 0;
        for (int i = 0; i < sources.size(); i++) {
            var source = sources.get(i);
            var aligned = align(source, original);
            if (aligned == original) continue;
            if (first < i) snapshot.add(new Matrix4f(original), sources.subList(first, i));
            snapshot.add(new Matrix4f(aligned), List.of(source));
            first = i + 1;
        }
        if (first < sources.size()) snapshot.add(original, first == 0 ? sources : sources.subList(first, sources.size()));
    }

    private static Matrix4f pose(TrackPose frame, int[] start) {
        var position = frame.position();
        return new Matrix4f().translation((float)(position.x() - start[0]), (float)(position.y() - start[1]),
                        (float)(position.z() - start[2]))
                .rotateY((float)Math.toRadians(RailScriptMap.yaw(frame)))
                .rotateX((float)Math.toRadians(-RailScriptMap.pitch(frame)));
    }
}

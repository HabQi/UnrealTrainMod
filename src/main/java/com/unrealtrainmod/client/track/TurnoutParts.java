/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.compat.iris.IrisGeometryCache;
import com.unrealtrainmod.track.mesh.RailInstanceLayout;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder.Source;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.joml.Matrix4fc;

/** Rigid, unchanged sources only. Clipping and deformation stay in the owning geometry builder. */
final class TurnoutParts {
    static final String MODE = switch (System.getProperty("unrealtrainmod.turnoutInstancing", "auto")) {
        case "true" -> "true";
        case "false" -> "false";
        case "regional" -> "regional";
        default -> "auto";
    };
    static final boolean ENABLED = RailInstanceBuffer.ENABLED && (MODE.equals("auto") || MODE.equals("true"));
    static final boolean REGIONAL = ENABLED || MODE.equals("regional");
    static final boolean AUTO = MODE.equals("auto");
    private final LinkedHashMap<Source, List<RailInstanceLayout.Placement>> poses = new LinkedHashMap<>();

    boolean capture(Source source, Matrix4fc transform) {
        if (!ENABLED || source.mesh().indices().length == 0 || !transform.isAffine()
                || !IrisGeometryCache.supportsPose(transform)) return false;
        poses.computeIfAbsent(source, ignored -> new ArrayList<>()).add(new RailInstanceLayout.Rigid(transform));
        return true;
    }

    TrackPreparation.Mesh finish(RailTrackMeshData remainder) {
        if (poses.isEmpty()) return new TrackPreparation.Mesh(null, null, remainder);
        var batches = new ArrayList<RailInstanceLayout.Batch>(poses.size());
        int total = 0;
        for (var entry : poses.entrySet()) {
            var layout = new RailInstanceLayout(remainder.origin(), 1, entry.getValue());
            batches.add(RailTrackMeshBuilder.batch(layout, entry.getKey()));
            total += entry.getValue().size();
        }
        return new TrackPreparation.Mesh(null, null, remainder, null, new RailInstanceLayout.Group(batches, total, total));
    }
}

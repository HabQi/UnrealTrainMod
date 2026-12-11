/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.mesh.RailMeshLod;
import com.unrealtrainmod.track.mesh.RailTrackMeshBuilder;
import com.unrealtrainmod.track.mesh.RailTrackMeshData;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;

/** Java-only chunk generation from a normal track or turnout's captured static script commands. */
public final class RailStaticSnapshot {
    private final TrackGeometry geometry;
    private final BlockPos start;
    private final double scale, period;
    private final boolean preview, chordModules;
    private final List<Consumer<RailScriptDrawContext>> commands;

    RailStaticSnapshot(TrackGeometry geometry, BlockPos start, double scale, double period,
                       List<Consumer<RailScriptDrawContext>> commands) {
        this(geometry, start, scale, period, commands, false, false);
    }
    RailStaticSnapshot(TrackGeometry geometry, BlockPos start, double scale, double period,
                       List<Consumer<RailScriptDrawContext>> commands, boolean preview, boolean chordModules) {
        this.geometry = geometry;
        this.start = start;
        this.scale = scale;
        this.period = period;
        this.preview = preview;
        this.chordModules = chordModules;
        this.commands = List.copyOf(commands);
    }

    public RailTrackMeshData build(int chunkX, int chunkZ) {
        return build(chunkX, chunkZ, null);
    }

    public RailTrackMeshData build(int chunkX, int chunkZ, RailMeshLod lod) {
        var context = new RailScriptDrawContext(geometry, start, chunkX, chunkZ, scale, period, preview,
                RailTrackMeshBuilder.Filter.ALL, lod, chordModules);
        try {
            for (var command : commands) command.accept(context);
            return context.finish();
        } finally { context.restore(); }
    }
}

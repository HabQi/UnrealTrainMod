/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.track.assembly.TrackAssemblyDefinition;
import com.unrealtrainmod.track.assembly.TrackAssemblyInstance;
import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.List;
import java.util.UUID;

/** One script instance shares the assembly's immutable geometry and ordered point controls. */
public record RailTurnoutView(UUID owner, TrackAssemblyDefinition definition,
                              TrackAssemblyDefinition.Geometry geometry, List<String> controls) {
    public TrackVector origin() {
        if (definition == TrackAssemblyDefinition.CUSTOM)
            return geometry.paths().get("straight").getFirst().sample(0).position();
        return geometry.ports().get("A").position();
    }

    RailScriptMap map(String path) {
        return new RailScriptMap(geometry.paths().get(path).getFirst());
    }

    public static RailTurnoutView of(TrackAssemblyInstance assembly) {
        var definition = assembly.definition();
        if (definition == TrackAssemblyDefinition.CUSTOM)
            return new RailTurnoutView(assembly.id(), definition, assembly.geometry(), List.of("main"));
        if (assembly.modelId() == null || !assembly.modelId().startsWith("unrealtrainmod:rtm/rail/")) return null;
        return switch (definition) {
            case DIAMOND_CROSSING -> new RailTurnoutView(assembly.id(), definition, assembly.geometry(), List.of());
            case SCISSORS_CROSSOVER -> new RailTurnoutView(assembly.id(), definition, assembly.geometry(),
                    List.of("switch_one", "switch_two", "switch_three", "switch_four"));
            default -> null;
        };
    }
}

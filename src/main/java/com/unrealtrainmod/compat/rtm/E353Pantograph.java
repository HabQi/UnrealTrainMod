/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.unrealtrainmod.model.ModelSource;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.vehicle.VehiclePartRole;

/** E353's two articulated assemblies, where fitted, use the same legacy control. */
public final class E353Pantograph {
    public static final int STEPS = 40;
    private static final String MODELS = "assets/minecraft/models/";
    private static final String SCRIPTS = "assets/minecraft/scripts/E353/";

    private E353Pantograph() {}

    public static boolean equipped(VehicleDefinition vehicle) {
        return vehicle != null && vehicle.parts().stream()
                .anyMatch(part -> part.role() == VehiclePartRole.BODY && equipped(part.source()));
    }

    public static boolean equipped(ModelSource source) {
        if (source.format() != ModelSource.Format.MQO || source.rendererPath() == null) return false;
        String number = switch (source.model().entry()) {
            case MODELS + "E353_2.mqoz" -> "2";
            case MODELS + "E353_5.mqoz" -> "5";
            case MODELS + "E353_7.mqoz" -> "7";
            default -> null;
        };
        if (number == null) return false;
        String script = SCRIPTS + "Render_E353_" + number;
        var entry = source.rendererPath().entry();
        return entry.equals(script + ".js") || entry.equals(script + "_w51.js");
    }
}

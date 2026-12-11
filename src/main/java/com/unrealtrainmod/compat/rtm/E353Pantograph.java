/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.unrealtrainmod.vehicle.VehicleDefinition;
import com.unrealtrainmod.vehicle.VehiclePartRole;

/** E353's two articulated assemblies, where fitted, use the same legacy control. */
public final class E353Pantograph {
    public static final int STEPS = 40;

    private E353Pantograph() {}

    public static boolean equipped(VehicleDefinition vehicle) {
        return vehicle != null && vehicle.parts().stream()
                .anyMatch(part -> part.role() == VehiclePartRole.BODY && part.source().scriptOptions().profile().hasPantograph());
    }
}

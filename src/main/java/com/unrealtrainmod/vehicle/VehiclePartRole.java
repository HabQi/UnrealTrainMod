/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.vehicle;

public enum VehiclePartRole {
    BODY, FRONT_BOGIE, REAR_BOGIE, ADDITIONAL_BOGIE;

    public boolean followsRail() { return this == FRONT_BOGIE || this == REAR_BOGIE; }
}

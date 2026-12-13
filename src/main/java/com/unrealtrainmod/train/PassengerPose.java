/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

/** Standing and sitting heights follow the player and model. Lying height lasts for one ride. */
public enum PassengerPose {
    STANDING, SITTING, LYING;

    public static final int LYING_MIN_HEIGHT_STEP = 3;
    public static final int MAX_HEIGHT_STEP = 26;
    private static final int UPRIGHT_LIMIT = 10;
    public static final float STEP_HEIGHT = 0.1F;

    int clampHeightStep(int step) {
        return this == LYING ? Math.clamp(step, LYING_MIN_HEIGHT_STEP, MAX_HEIGHT_STEP)
                : Math.clamp(step, -UPRIGHT_LIMIT, UPRIGHT_LIMIT);
    }

    public static PassengerPose byId(int id) {
        var poses = values();
        return id >= 0 && id < poses.length ? poses[id] : STANDING;
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.vehicle;

import com.unrealtrainmod.track.geometry.TrackVector;

/** Lamp placement in the owning part's local frame. Direction is +Z or -Z. */
public record VehicleFlare(TrackVector center, float radius, int direction) {}

/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.wiring;

import net.minecraft.world.phys.Vec3;

/** Declared update cadence and placement constraints for a wire model. */
public record WiringScriptPolicy(boolean endpointOnly, double minimumLegacyBeamSpan) {
    public static final WiringScriptPolicy DYNAMIC = new WiringScriptPolicy(false, 0);
    public static final WiringScriptPolicy NATIVE = new WiringScriptPolicy(true, 0);

    public WiringScriptPolicy {
        if (!Double.isFinite(minimumLegacyBeamSpan) || minimumLegacyBeamSpan < 0) {
            throw new IllegalArgumentException("minimumLegacyBeamSpan must be finite and non-negative");
        }
    }

    public boolean validSpan(Vec3 delta) {
        // Legacy beam programs use this effective length, including their authored Y term.
        return minimumLegacyBeamSpan == 0 || delta.x * delta.x + delta.x * delta.y + delta.z * delta.z
                >= minimumLegacyBeamSpan * minimumLegacyBeamSpan;
    }
}

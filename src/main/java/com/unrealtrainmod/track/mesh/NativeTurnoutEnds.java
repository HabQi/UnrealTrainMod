/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.mesh;

import java.util.ArrayList;
import java.util.List;

/** Dimensions of the shared R11 parts, in reference-gauge metres. */
final class NativeTurnoutEnds {
    static final double BED_FRONT = .35, BED_END = 1.85;
    static final double DISTANT_FRONT = .302, DISTANT_END = 1.802;

    private NativeTurnoutEnds() {}

    record Support(double center, boolean pair) {
        String name() { return pair ? "sleeper_point01" : "sleeper_support"; }
        double pivot() { return pair ? .25 : 0; }
        double halfLength() { return NativeDiamondLayout.SLEEPER_HALF_LENGTH - pivot(); }
    }

    // Distances run from the protected boundary toward the external joint.
    static List<Support> supports(double length, double scale) {
        double pitch = .5 * scale;
        int rows = (int)Math.round((length + NativeTurnoutLayout.SOLVE_TOLERANCE * scale) / pitch);
        if (rows < 2) return List.of();
        // 3k+1 uses two pairs, 3k+2 uses one. Never split the authored sleeper groups.
        int pairs = (3 - rows % 3) % 3;
        int groups = pairs + (rows - pairs * 2) / 3;
        double rest = length - rows * pitch;
        double gap = groups == 1 ? 0 : Math.clamp(rest / (groups - 1), -pitch / 4, pitch / 4);
        double cursor = (rest - gap * (groups - 1)) / 2;
        var result = new ArrayList<Support>(groups);
        for (int i = 0; i < groups; i++) {
            boolean pair = i < pairs;
            double span = (pair ? 2 : 3) * pitch;
            result.add(new Support(cursor + span / 2, pair));
            cursor += span + gap;
        }
        return result;
    }

    interface BedSink { void place(String name, double station); }

    static String bedName(int index) { return "ballast0" + (Math.floorMod(index, 4) + 1); }

    // Preserve the interior two-metre phase. Fit by the longest LOD, cover by the shortest.
    static void beds(double length, double scale, BedSink sink) {
        int last = (int)Math.floor((length / scale - BED_END) / 2);
        if (last < 1) {
            caps(length, scale, sink);
            return;
        }
        caps((2 - DISTANT_FRONT) * scale, scale, sink);
        for (int i = 1; i <= last; i++) sink.place(bedName(i), 2 * i * scale);
        caps(length - (2 * last + DISTANT_END) * scale, scale,
                (name, inset) -> sink.place(name, length - inset));
    }

    // Measure inward from the joint. Each short piece has 10 cm of overlap at its inner edge.
    static void caps(double uncovered, double scale, BedSink sink) {
        double gap = uncovered / scale;
        // Two full caps reach 2.10 m including the lip. Only an oblique row can require more.
        int count = gap <= 2.05 ? 2 : (int)Math.ceil(gap);
        for (int i = 0; i < count && gap > i + NativeTurnoutLayout.SOLVE_TOLERANCE; i++) {
            boolean half = gap <= i + .5 + NativeTurnoutLayout.SOLVE_TOLERANCE;
            sink.place(half ? "ballast_end50" : "ballast_end100", (i + (half ? .30 : .55)) * scale);
        }
    }
}

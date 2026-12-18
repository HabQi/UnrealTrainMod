/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.track.mesh.NativeLayoutDiagnostic;
import java.util.Locale;
import net.minecraft.network.chat.Component;

/** Report the requested layout, never the last discarded search candidate. */
final class TurnoutFeedback {
    private TurnoutFeedback() {}

    static Component message(String key, Object... arguments) {
        return Component.translatable("item.unrealtrainmod.turnout_builder.detail." + key, arguments);
    }

    static String number(double value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    static Component describe(TrackConstructionType kind, NativeLayoutDiagnostic d) {
        if (d == null) return null;
        var reason = switch (d.stage()) {
            case "frog_entrance_margin", "frog_exit_margin", "diamond_margin", "double_slip_approach_space" ->
                    message(d.stage(), number(d.to() - d.from()), number(d.required()));
            case "inner_blade_heels" -> message("inner_blade_heels", number(d.to()), number(d.required()));
            case "path_length", "double_slip_path_length" -> message("path_length", number(d.to()));
            case "frog_angle", "nose_angle", "crossing_angle", "diamond_angle" ->
                    message(d.stage(), number(d.to()));
            case "central_crossing" -> message("central_crossing", (int) d.to());
            case "core_connection_space" -> message("connection", number(d.to()-d.from()), number(d.required()));
            case "missing_center", "missing_joint", "multiple_crossings",
                    "route_intersection", "turnout_frog", "sleeper_pair", "double_slip_inner_rail",
                    "double_slip_tangent_order", "blade_room", "curve_constraints" -> message(d.stage());
            case "self_intersection", "offset_self_intersection", "offset_cusp" -> message("loop");
            case "blade_motion_interference", "blade_hardware_interference", "core_hardware_interference" ->
                    message("interference");
            case "ordinary_boundary", "core_boundary", "fixed_rail_order", "blade_connector", "blade_root_space" ->
                    message("closure");
            case "blade_motion", "blade_travel", "short_rail_travel" -> message("travel");
            case "railhead_clearance", "main_rail_cuts", "railhead_projection" -> message("clearance");
            default -> d.stage().startsWith("blade_") ? message("blade") : null;
        };
        if (reason == null) return null;
        Component location = switch (d.control()) {
            case "diamond" -> message("center");
            case "switch_one" -> Component.literal("A");
            case "switch_two" -> Component.literal(kind == TrackConstructionType.SINGLE_CROSSOVER ? "D" : "B");
            case "switch_three" -> Component.literal("C");
            case "switch_four" -> Component.literal("D");
            default -> switch (d.path()) {
                case "main", "first_straight", "straight", "line_one" -> Component.literal("A–B");
                case "branch", "diverging" -> Component.literal("A–C");
                case "second_straight", "line_two" -> Component.literal("C–D");
                case "crossover", "first_crossover" -> Component.literal("A–D");
                case "second_crossover" -> Component.literal("C–B");
                case "A", "B", "C", "D" -> Component.literal(d.path());
                case "switch_one", "switch_four" -> Component.literal("A–D");
                case "switch_two", "switch_three" -> Component.literal("C–B");
                default -> Component.translatable(kind.translationKey());
            };
        };
        return location.copy().append(" · ").append(reason);
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.vehicle;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Both RTM pantograph groups follow the same vehicle control. */
public record VehicleActions(List<VehicleAction> leftDoors, List<VehicleAction> rightDoors,
                             List<VehicleAction> pantographs) {
    public static final VehicleActions NONE = new VehicleActions(List.of(), List.of(), List.of());

    public VehicleActions {
        leftDoors = List.copyOf(leftDoors);
        rightDoors = List.copyOf(rightDoors);
        pantographs = List.copyOf(pantographs);
    }

    public boolean isEmpty() { return leftDoors.isEmpty() && rightDoors.isEmpty() && pantographs.isEmpty(); }

    public List<VehicleAction> doors(VehicleDoor side) {
        return side == VehicleDoor.LEFT ? leftDoors : rightDoors;
    }

    /** Lower-case trimmed object names of every action node, including children. */
    public Set<String> partNames(boolean includeDoors) {
        var names = new HashSet<String>();
        collect(pantographs, names);
        if (includeDoors) {
            collect(leftDoors, names);
            collect(rightDoors, names);
        }
        return Set.copyOf(names);
    }

    private static void collect(List<VehicleAction> actions, Set<String> destination) {
        for (var action : actions) {
            for (String name : action.objects()) destination.add(key(name));
            collect(action.children(), destination);
        }
    }

    public static String key(String name) { return name.trim().toLowerCase(Locale.ROOT); }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.track.assembly.TrackAssemblyDefinition;

/** Stable map identities shared by both ends of each script route. */
public final class RailScriptSwitch {
    public static final class Point {
        public final RailScriptMap.Position rpRoot;
        public final RailScriptMap rmMain, rmBranch;
        public final boolean mainDirIsPositive, branchDirIsPositive;
        public final RailDir branchDir;
        private float movement;

        private Point(RailScriptMap main, boolean positive, RailScriptMap branch, RailDir direction) {
            rpRoot = positive ? main.getStartRP() : main.getEndRP();
            rmMain = main;
            rmBranch = branch;
            branchDir = direction;
            mainDirIsPositive = positive;
            // Both routes run out of A/C and into B/D.
            branchDirIsPositive = branch != null && positive;
        }

        private static Point through(RailScriptMap route, boolean positive) {
            return new Point(route, positive, null, RailDir.NONE);
        }

        private static Point crossover(RailScriptMap main, boolean positive, RailScriptMap branch) {
            var root = positive ? main.getStartRP() : main.getEndRP();
            var straight = positive ? main.getEndRP() : main.getStartRP();
            var diagonal = positive ? branch.getEndRP() : branch.getStartRP();
            double side = (straight.posZ - root.posZ) * (diagonal.posX - root.posX)
                    - (straight.posX - root.posX) * (diagonal.posZ - root.posZ);
            return new Point(main, positive, branch, side > 0 ? RailDir.LEFT : RailDir.RIGHT);
        }

        public float getMovement() { return movement; }
    }

    public final byte id;
    private final Point[] points;
    private final RailScriptMap[] maps;

    RailScriptSwitch(RailTurnoutView view) {
        if (view.definition() == TrackAssemblyDefinition.DIAMOND_CROSSING) {
            id = 3;
            var ab = view.map("line_one");
            var cd = view.map("line_two");
            maps = new RailScriptMap[]{ab, cd};
            points = new Point[]{Point.through(ab, true), Point.through(ab, false),
                    Point.through(cd, true), Point.through(cd, false)};
        } else if (view.definition() == TrackAssemblyDefinition.SCISSORS_CROSSOVER) {
            id = 2;
            var ab = view.map("first_straight");
            var cd = view.map("second_straight");
            var ad = view.map("first_crossover");
            var cb = view.map("second_crossover");
            // Keep the two diagonals together in the middle of the combined static buffer.
            maps = new RailScriptMap[]{ab, ad, cb, cd};
            // UTM's normal selection is always the through route, even on asymmetric layouts.
            points = new Point[]{Point.crossover(ab, true, ad), Point.crossover(ab, false, cb),
                    Point.crossover(cd, true, cb), Point.crossover(cd, false, ad)};
        } else {
            id = 0;
            var main = view.map("straight");
            var branch = view.map("diverging");
            maps = new RailScriptMap[]{main, branch};
            var mainEnd = main.geometry().sample(main.getLength());
            var branchEnd = branch.geometry().sample(branch.getLength()).position();
            double dx = branchEnd.x() - mainEnd.position().x(), dz = branchEnd.z() - mainEnd.position().z();
            double side = dx * mainEnd.lateral().x() + dz * mainEnd.lateral().z();
            points = new Point[]{new Point(main, true, branch, side > 0 ? RailDir.LEFT : RailDir.RIGHT),
                    Point.through(main, false), Point.through(branch, false)};
        }
    }

    public Point[] getPoints() { return points.clone(); }

    boolean fourPoint() { return points.length == 4; }

    RailScriptMap[] maps() { return maps.clone(); }

    RailScriptMap.Position[] positions(RailScriptMap.Position anchor) {
        var result = new RailScriptMap.Position[points.length];
        result[0] = anchor;
        for (int i = 1; i < points.length; i++) result[i] = points[i].rpRoot;
        return result;
    }

    void movement(float[] values) {
        for (int i = 0; i < values.length; i++) points[i].movement = values[i];
    }
}

/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.track.AssemblyPlacementGeometry;
import com.unrealtrainmod.track.assembly.TrackAssemblyDefinition;
import com.unrealtrainmod.track.construction.TrackConstructionType;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackPose;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.mesh.NativeTurnoutBladeChain.Node;
import com.unrealtrainmod.track.mesh.NativeTurnoutBladeChain.Stroke;
import com.unrealtrainmod.track.mesh.NativeTurnoutConnections.Policy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.joml.Matrix4f;

import static com.unrealtrainmod.track.mesh.NativeTurnoutBladeChain.CONNECTION_STEP;
import static com.unrealtrainmod.track.mesh.NativeTurnoutEnds.BED_END;
import static com.unrealtrainmod.track.mesh.NativeTurnoutEnds.bedName;

/** A resource-independent, immutable assembly of rigid r11 parts. Sampling ends when build returns. */
public record NativeTurnoutLayout(TrackVector origin, double scale, List<Part> parts, int samples) {
    public NativeTurnoutLayout { parts = List.copyOf(parts); }

    // Connection sections measured from the normalized r11 OBJ, not its object origins.
    private static final double RAIL_X = 0.74875, STOCK_WORK_X = 0.7234168;
    private static final double HEAD_HALF = 0.0354982;
    /** Inner head face of the authored ordinary rail, relative to its track centreline. */
    public static final double RAIL_WORK_X = RAIL_X - HEAD_HALF;
    private static final double BLADE_TIP = -1.572079, BLADE_JOIN = 0.65;
    private static final double WING_X = 0.0311652, WING_REAR = -1.000215, NOSE_END = 1.999626;
    private static final double RAIL_STEP = 1.45;
    static final double SOLVE_TOLERANCE = 0.00001;

    public enum Problem { FROG, SPACE, ANGLE }
    public static final class InvalidLayout extends IllegalArgumentException {
        private final Problem problem;
        private final NativeLayoutDiagnostic diagnostic;
        public InvalidLayout(Problem problem) {
            this(problem, NativeLayoutDiagnostic.at("turnout_"+problem.name().toLowerCase(java.util.Locale.ROOT), "layout", 0,
                    Double.NaN, Double.NaN, Double.NaN));
        }
        public InvalidLayout(Problem problem, NativeLayoutDiagnostic diagnostic) {
            super(problem.name()+" "+diagnostic); this.problem = problem; this.diagnostic = diagnostic;
        }
        public NativeLayoutDiagnostic diagnostic() { return diagnostic; }
        public Problem problem() { return problem; }
    }

    /** Connection in world/model space; visibleLength clips rails during source or static page preparation. */
    public record Part(String name, TrackVector position, double yaw, double pitch,
                       double localX, double localZ, double visibleLength, float bladeLength,
                       BladeContact bladeContact, RailBend railBend, BedCut bedCut, Motion motion) {
        public boolean moving() { return motion != null; }
        public Matrix4f transform(TrackVector anchor, double scale, float movement) {
            if (motion != null) return motion.transform(anchor, scale, movement);
            return new Matrix4f().translation((float)(position.x() - anchor.x()),
                    (float)(position.y() - anchor.y()), (float)(position.z() - anchor.z()))
                    .rotateY((float)yaw).rotateX((float)-pitch)
                    .translate((float)(-localX * scale), 0, (float)(-localZ * scale)).scale((float)scale);
        }
    }

    /** Connected rigid links evaluated from the fixed root toward the tip. No geometry/path access. */
    public static final class Motion {
        private final Motion next;
        private final TrackVector root;
        private final double horizontal, rise, yaw, travel;
        private final double pitchSine, pitchCosine, offsetX, offsetY, offsetZ;
        private final boolean reverse;
        private final boolean tapered;
        private final float visibleFrom;
        private float cachedMovement = Float.NaN;
        private TrackVector cachedStart;
        private double cachedSine, cachedCosine;

        private Motion(Motion next, TrackVector end, double length, double yaw, double pitch,
                       double travel, boolean reverse, double localX, double localZ, boolean tapered, float visibleFrom) {
            this.next = next; root = end;
            pitchSine = Math.sin(pitch); pitchCosine = Math.cos(pitch);
            horizontal = length * pitchCosine; rise = length * pitchSine;
            offsetX = -localX; offsetY = -localZ * pitchSine; offsetZ = -localZ * pitchCosine;
            this.yaw = yaw; this.travel = travel; this.reverse = reverse;
            this.tapered = tapered;
            this.visibleFrom = visibleFrom;
        }

        public static Motion horizontal(Motion next, TrackVector end, double length, double yaw,
                                        double travel, boolean opensInNormal) {
            return horizontal(next, end, length, yaw, travel, opensInNormal, false, 0);
        }

        public static Motion horizontal(Motion next, TrackVector end, double length, double yaw,
                                        double travel, boolean opensInNormal, boolean tapered, float visibleFrom) {
            return new Motion(next, end, length, yaw, 0, travel, opensInNormal, 0, 0, tapered, visibleFrom);
        }
        public Motion next() { return next; }
        public TrackVector root() { return root; }
        public boolean tapered() { return tapered; }
        public float visibleFrom() { return visibleFrom; }
        /** Worker-side sampling takes the downstream endpoint explicitly and leaves the live pose cache alone. */
        public TrackVector startFrom(TrackVector end, float movement) {
            double angle = direction(movement);
            return new TrackVector(end.x() - Math.sin(angle) * horizontal, end.y() - rise, end.z() - Math.cos(angle) * horizontal);
        }

        public TrackVector partOrigin(TrackVector start, double scale, float movement) {
            double angle = direction(movement), sine = Math.sin(angle), cosine = Math.cos(angle);
            return new TrackVector(start.x() + scale * (cosine*offsetX + sine*offsetZ), start.y() + scale*offsetY,
                    start.z() + scale * (-sine*offsetX + cosine*offsetZ));
        }

        public double direction(float movement) { return yaw + travel * (reverse ? 1 - movement : movement); }
        public TrackVector start(float movement) {
            if (cachedMovement != movement) {
                var end = next == null ? root : next.start(movement);
                double angle = direction(movement);
                cachedSine = Math.sin(angle); cachedCosine = Math.cos(angle);
                cachedStart = new TrackVector(end.x() - cachedSine * horizontal,
                        end.y() - rise, end.z() - cachedCosine * horizontal);
                cachedMovement = movement;
            }
            return cachedStart;
        }
        private Matrix4f transform(TrackVector anchor, double scale, float movement) {
            var point = start(movement);
            double sine = cachedSine, cosine = cachedCosine;
            // Ry(yaw) * Rx(-pitch) * scale, sharing yaw trig with the endpoint calculation.
            return new Matrix4f().set(
                    (float)(cosine * scale), 0, (float)(-sine * scale), 0,
                    (float)(-sine * pitchSine * scale), (float)(pitchCosine * scale), (float)(-cosine * pitchSine * scale), 0,
                    (float)(sine * pitchCosine * scale), (float)(pitchSine * scale), (float)(cosine * pitchCosine * scale), 0,
                    (float)(point.x() - anchor.x() + scale * (cosine * offsetX + sine * offsetZ)),
                    (float)(point.y() - anchor.y() + scale * offsetY),
                    (float)(point.z() - anchor.z() + scale * (-sine * offsetX + cosine * offsetZ)), 1);
        }
    }

    private static final class Path {
        final TrackGeometry geometry;
        final Map<Double, TrackPose> poses = new HashMap<>();
        Path(TrackGeometry geometry) { this.geometry = geometry; }
        double length() { return geometry.getLength(); }
        TrackPose at(double s) { return poses.computeIfAbsent(Math.clamp(s, 0, length()), geometry::sample); }
        TrackVector edge(double s, double offset) { return edge(at(s), offset); }
        static TrackVector edge(TrackPose p, double offset) {
            return new TrackVector(p.position().x() + p.lateral().x() * offset, p.position().y(),
                    p.position().z() + p.lateral().z() * offset);
        }
        TrackPose extended(double s) {
            var pose = at(s);
            double extra = s - Math.clamp(s, 0, length());
            if (extra == 0) return pose;
            var p = pose.position(); var t = pose.tangent();
            return new TrackPose(new TrackVector(p.x() + extra * t.x(), p.y(), p.z() + extra * t.z()),
                    t, pose.lateral(), pose.normal(), pose.curvature(), pose.gauge());
        }
    }
    /** Constructor compatibility only; native layouts leave this unused descriptor null. */
    public record BedCut(double x, double z, double offset) {}
    public record BladeEdge(float distance, float offset) {}
    public record BladeContact(List<BladeEdge> edges, NativeRailCurve curve, double side, double tipHeight) {
        public BladeContact(List<BladeEdge> edges) { this(edges, null, 0, 0); }
        public BladeContact { edges = List.copyOf(edges); }
    }
    public record RailBend(float start, float end, NativeRailCurve curve, boolean longSection) {
        public RailBend(float start,float end,NativeRailCurve curve) { this(start,end,curve,false); }
        public RailBend(float start, float end) { this(start, end, null); }
    }
    public record RowFrame(int index, double mainDistance, double branchDistance,
                           TrackVector main, TrackVector branch, double yaw) {}
    private record Edge(double distance, TrackVector point) {}
    private record Crossing(double main, double branch, TrackVector point) {}
    record Frame(TrackVector start, TrackVector end, double yaw, double pitch, double length, boolean longSection) {
        Frame(TrackVector start, TrackVector end, double yaw, double pitch, double length) {
            this(start, end, yaw, pitch, length, false);
        }

        static Frame between(TrackVector a, TrackVector b) {
            return between(a, b, false);
        }

        static Frame between(TrackVector a, TrackVector b, boolean longSection) {
            double dx = b.x() - a.x(), dy = b.y() - a.y(), dz = b.z() - a.z();
            double horizontal = Math.hypot(dx, dz);
            return new Frame(a, b, Math.atan2(dx, dz), Math.atan2(dy, horizontal), Math.hypot(horizontal, dy), longSection);
        }
    }
    private record Frog(TrackVector incoming, TrackVector outgoing) {}
    private record Wings(TrackVector mainIncoming, TrackVector branchIncoming) {}
    private record TipSample(double distance, double offset, TrackVector point, double stockDistance) {}
    private record BladeSolution(double tipStation, double heelStation, double root,
                                 TrackVector anchor, NativeTurnoutBladeChain chain, List<Double> boundaries,
                                 NativeRailCurve spine, NativeRailCurve bladeCurve, BladeContact contact) {}

    public static NativeTurnoutLayout build(TrackAssemblyDefinition.Geometry geometry, double gauge) {
        return build(geometry.paths().get("straight").getFirst(), geometry.paths().get("diverging").getFirst(), gauge);
    }

    public static NativeTurnoutLayout build(TrackAssemblyDefinition.Geometry geometry, double gauge, NativeLayoutProfile profile) {
        try (var stage = profile == null ? null : profile.open("turnout/layout")) {
            try { return build(geometry, gauge); }
            catch (RuntimeException | Error failure) { if (stage != null) stage.failure(failure); throw failure; }
        }
    }

    public static NativeTurnoutLayout example() {
        double length = 20;
        var points = List.of(new TrackVector(0, 0, 0), new TrackVector(0, 0, length), new TrackVector(2.5, 0, length));
        return build(AssemblyPlacementGeometry.create(TrackConstructionType.SIMPLE_TURNOUT,
                points, 1.435, java.util.Collections.nCopies(3, null), 0), 1.435);
    }

    /** Core exits use the caller's directed path, before any ordinary module is added. */
    public record Exit(int side, double distance, TrackVector point, double yaw, double protectedEnd) {}
    public record SleeperGroup(Part part, boolean branch, double distance, TrackVector rowOrigin) {}
    public record BladeZone(boolean branch, int inner, double tip, double heel, double frog) {}
    public record Core(NativeTurnoutLayout layout, List<Exit> main, List<Exit> branch, List<SleeperGroup> sleepers,
                       List<BladeZone> blades) {}
    public static Core core(TrackGeometry main, TrackGeometry branch, double gauge) {
        return core(main, branch, gauge, Policy.CROSSOVER_CORE);
    }

    static Core core(TrackGeometry main, TrackGeometry branch, double gauge, Policy connectionPolicy) {
        var exits = new ArrayList<List<Exit>>();
        var sleepers = new ArrayList<SleeperGroup>();
        var blades = new ArrayList<BladeZone>();
        var layout = build(main, branch, gauge, connectionPolicy, exits, sleepers, blades);
        return new Core(layout, exits.get(0), exits.get(1), List.copyOf(sleepers), List.copyOf(blades));
    }
    public static Core core(TrackGeometry main, TrackGeometry branch, double gauge, NativeLayoutProfile profile) {
        try (var stage = profile == null ? null : profile.open("turnout/core")) {
            try { return core(main, branch, gauge); }
            catch (RuntimeException | Error failure) { if (stage != null) stage.failure(failure); throw failure; }
        }
    }
    private static NativeTurnoutLayout build(TrackGeometry mainGeometry, TrackGeometry branchGeometry, double gauge) {
        return build(mainGeometry, branchGeometry, gauge, Policy.STANDALONE, null, null, null);
    }
    private static NativeTurnoutLayout build(TrackGeometry mainGeometry, TrackGeometry branchGeometry, double gauge,
                                            Policy connectionPolicy, List<List<Exit>> exits, List<SleeperGroup> sleepers, List<BladeZone> bladeZones) {
        var main = new Path(mainGeometry);
        var branch = new Path(branchGeometry);
        double scale = gauge / 1.435;
        var end = main.at(main.length()); var branchEnd = branch.at(branch.length()).position();
        double separation = (branchEnd.x() - end.position().x()) * end.lateral().x()
                + (branchEnd.z() - end.position().z()) * end.lateral().z();
        double side = Math.copySign(1, separation);
        Crossing crossing;
        try (var stage = NativeLayoutProfile.stage("turnout/pathIntersection")) {
            crossing = crossing(main, branch, side * gauge / 2, scale);
            if (stage != null) { stage.value("mainFrog", crossing.main()); stage.value("branchFrog", crossing.branch()); }
        }
        for (int index = 0; index < 2; index++) {
            double distance = index == 0 ? crossing.main() : crossing.branch();
            double length = index == 0 ? main.length() : branch.length();
            String label = index == 0 ? "main" : "branch";
            if (distance < 6*scale) throw new InvalidLayout(Problem.SPACE,
                    NativeLayoutDiagnostic.at("frog_entrance_margin", label, (int)side, 0, distance, 6*scale));
            if (length-distance < 3*scale) throw new InvalidLayout(Problem.SPACE,
                    NativeLayoutDiagnostic.at("frog_exit_margin", label, (int)side, distance, length, 3*scale));
        }
        var parts = new LinkedHashSet<Part>();
        double mainYaw = yaw(main.at(crossing.main())), branchYaw = yaw(branch.at(crossing.branch()));
        double angle = Math.abs(Math.toDegrees(wrap(mainYaw - branchYaw)));
        if (angle < 0.5 || angle > 45) throw new InvalidLayout(Problem.ANGLE,
                NativeLayoutDiagnostic.angle("frog_angle", angle));
        double mainFront = direction(main, crossing.main(), crossing.main() + 2 * scale);
        double branchFront = direction(branch, crossing.branch(), crossing.branch() + 2 * scale);
        double noseAngle = Math.abs(Math.toDegrees(wrap(mainFront - branchFront)));
        if (noseAngle < 0.5 || noseAngle > 45) throw new InvalidLayout(Problem.ANGLE,
                NativeLayoutDiagnostic.angle("nose_angle", noseAngle));
        String nose = noseAngle < 5 ? "2_5" : noseAngle < 10 ? "5" : noseAngle < 20 ? "10" : "20";
        String mainNose = side > 0 ? "noseR" : "noseL", branchNose = side > 0 ? "noseL" : "noseR";
        fixed(parts, mainNose + nose, crossing.point(), mainFront);
        fixed(parts, branchNose + nose, crossing.point(), branchFront);
        var wings = wings(parts,main,branch,crossing,side,mainFront,branchFront,scale);
        var mainFrog = new Frog(wings.mainIncoming(), shifted(crossing.point(), mainFront, side * WING_X * scale, NOSE_END * scale));
        var branchFrog = new Frog(wings.branchIncoming(), shifted(crossing.point(), branchFront, -side * WING_X * scale, NOSE_END * scale));
        double toe = crossing.main()/8+0.042*main.length();
        double branchToe = transverseStation(branch, main.at(toe));
        var bladeRow = bladeReference(main, branch, toe, scale);
        var mainTip = edgeOnRow(branch, bladeRow, side*RAIL_WORK_X*scale, scale);
        var branchTip = edgeOnRow(main, bladeRow, -side*RAIL_WORK_X*scale, scale);
        var mainBlade = solveBlade(main, branch, crossing.main(), toe, side, mainFrog,
                branch.edge(branchToe, side*STOCK_WORK_X*scale), mainTip.point(), scale, "main", connectionPolicy);
        var branchBlade = solveBlade(branch, main, crossing.branch(), branchToe, -side, branchFrog,
                main.edge(toe, -side*STOCK_WORK_X*scale), branchTip.point(), scale, "branch", connectionPolicy);
        if (bladeZones != null) {
            bladeZones.add(new BladeZone(false, (int)side, mainBlade.tipStation(), mainBlade.heelStation(), crossing.main()));
            bladeZones.add(new BladeZone(true, (int)-side, branchBlade.tipStation(), branchBlade.heelStation(), crossing.main()));
        }
        var mainCore = exits == null ? List.<Exit>of() : coreExits(parts, main, side, mainFrog, crossing.main(), scale);
        var branchCore = exits == null ? List.<Exit>of() : coreExits(parts, branch, -side, branchFrog, crossing.branch(), scale);
        var rows = new ArrayList<RowFrame>();
        var lastMain = main.at(main.length()); var lastBranch = branch.at(branch.length());
        double extra = Math.max(0, (lastBranch.position().x() - lastMain.position().x()) * lastMain.tangent().x()
                + (lastBranch.position().z() - lastMain.position().z()) * lastMain.tangent().z());
        int rowCount = (int)Math.ceil((main.length() + extra) / (2 * scale)) + 2;
        double mainOut = station(main, mainFrog.outgoing(), main.at(crossing.main()).tangent());
        double branchOut = station(branch, branchFrog.outgoing(), branch.at(crossing.branch()).tangent());
        double mainLimit = exits == null ? main.length() : mainCore.stream().mapToDouble(Exit::protectedEnd).max().orElseThrow();
        double branchLimit = exits == null ? branch.length() : branchCore.stream().mapToDouble(Exit::protectedEnd).max().orElseThrow();
        RowFrame normal = null;
        try (var stage = NativeLayoutProfile.stage("turnout/sleeperRows")) {
            for (int index = 0; index < rowCount; index++) {
                var row = row(main, branch, index * 2 * scale, index, scale);
                if (normal == null && row.mainDistance() - 0.5 * scale > mainOut
                        && row.branchDistance() - 0.5 * scale > branchOut) normal = row;
                if (exits != null && row.mainDistance()-0.5*scale > mainLimit && row.branchDistance()-0.5*scale > branchLimit) break;
                if (exits == null) {
                    if (normal != null) break;
                    rows.add(row);
                }
                double s = row.mainDistance();
                for (int pair = 0; pair < 2; pair++) {
                    var sleeperRow = row(main, branch, s + (-0.25 + pair) * scale, index * 2 + pair, scale);
                    boolean onMain = exits == null ? sleeperRow.mainDistance()-0.25*scale < mainLimit
                            : sleeperRow.mainDistance()+0.25*scale*Math.abs(Math.cos(sleeperRow.yaw()-yaw(main.at(sleeperRow.mainDistance())))) <= mainLimit+SOLVE_TOLERANCE*scale;
                    boolean onBranch = exits == null ? sleeperRow.branchDistance()-0.25*scale < branchLimit
                            : sleeperRow.branchDistance()+0.25*scale*Math.abs(Math.cos(sleeperRow.yaw()-yaw(branch.at(sleeperRow.branchDistance())))) <= branchLimit+SOLVE_TOLERANCE*scale;
                    if (onMain) {
                        String kind = sleeperKind(s,crossing.main(),sleeperRow.mainDistance(),mainBlade.tipStation(),mainBlade.heelStation(),scale);
                        var part = pairedSleeper(parts, kind + (kind.endsWith("01") ? "" : side > 0 ? "R" : "L"), sleeperRow.main(),
                                sleeperRow.branchDistance()-0.25*scale < branch.length() ? sleeperRow.yaw() : yaw(main.at(sleeperRow.mainDistance())));
                        if (sleepers != null) sleepers.add(new SleeperGroup(part, false, sleeperRow.mainDistance(), sleeperRow.main()));
                    }
                    if (onBranch) {
                        String kind = sleeperKind(s,crossing.main(),sleeperRow.branchDistance(),branchBlade.tipStation(),branchBlade.heelStation(),scale);
                        var part = pairedSleeper(parts, kind + (kind.endsWith("01") ? "" : side > 0 ? "L" : "R"), sleeperRow.branch(),
                                sleeperRow.mainDistance()-0.25*scale < main.length() ? sleeperRow.yaw() : yaw(branch.at(sleeperRow.branchDistance())));
                        if (sleepers != null) sleepers.add(new SleeperGroup(part, true, sleeperRow.branchDistance(), sleeperRow.main()));
                    }
                }
            }
        }
        if (normal == null && exits == null) throw new InvalidLayout(Problem.SPACE, NativeLayoutDiagnostic.at("ordinary_boundary", "layout", 0, 0, main.length(), mainOut));
        try (var stage = NativeLayoutProfile.stage("turnout/railsAndMotion")) {
            rails(parts, main, crossing.main(), side, false, mainFrog, mainBlade,
                    normal, false, scale, mainCore);
            rails(parts, branch, crossing.branch(), -side, true, branchFrog, branchBlade,
                    normal, true, scale, branchCore);
            if (stage != null) stage.value("placedParts", parts.size());
        }
        if (exits != null) { exits.add(mainCore); exits.add(branchCore); }
        if (exits == null) {
            try (var stage = NativeLayoutProfile.stage("turnout/ballast")) {
                beds(parts, main, branch, rows, scale);
            }
        }
        return new NativeTurnoutLayout(main.at(0).position(), scale, new ArrayList<>(parts),
                main.poses.size() + branch.poses.size());
    }

    private static Edge edgeOnRow(Path path, RowFrame row, double offset, double scale) {
        double lo = 0, hi = path.length();
        double sine = Math.sin(row.yaw()), cosine = Math.cos(row.yaw());
        while (hi - lo > SOLVE_TOLERANCE * scale) {
            double mid = (lo + hi) / 2; var p = path.edge(mid, offset);
            double along = (p.x() - row.main().x()) * sine + (p.z() - row.main().z()) * cosine;
            if (along < 0) lo = mid; else hi = mid;
        }
        double s = (lo + hi) / 2;
        return new Edge(s, path.edge(s, offset));
    }

    private static RowFrame row(Path main, Path branch, double s, int index, double scale) {
        var a = main.extended(s);
        double range = main.length() + branch.length(), lo = -range, hi = branch.length() + range;
        for (int iteration = 0; iteration < 40; iteration++) {
            double mid = (lo + hi) / 2; var b = branch.extended(mid);
            double along = (b.position().x() - a.position().x()) * (a.tangent().x() + b.tangent().x())
                    + (b.position().z() - a.position().z()) * (a.tangent().z() + b.tangent().z());
            if (along < 0) lo = mid; else hi = mid;
        }
        double other = (lo + hi) / 2; var b = branch.extended(other);
        if (a.tangent().x() * b.tangent().x() + a.tangent().z() * b.tangent().z() < 0.5) throw new InvalidLayout(Problem.SPACE);
        double direction = yaw(a) + wrap(yaw(b) - yaw(a)) / 2;
        double across = (b.position().x() - a.position().x()) * Math.cos(direction)
                - (b.position().z() - a.position().z()) * Math.sin(direction);
        var paired = shifted(a.position(), direction, across, 0);
        if (distance(paired, b.position()) > 1e-5 * scale) throw new InvalidLayout(Problem.SPACE);
        return new RowFrame(index, s, other, a.position(), paired, direction);
    }

    private static void beds(LinkedHashSet<Part> parts, Path main, Path branch, List<RowFrame> rows, double scale) {
        double mainEnd = 0, branchEnd = 0;
        int mainIndex = 0, branchIndex = 0;
        for (var row : rows) {
            String name = bedName(row.index());
            double mainYaw = yaw(main.at(row.mainDistance())), branchYaw = yaw(branch.at(row.branchDistance()));
            boolean coincident = distance(row.main(), row.branch()) < 1e-6 * scale && Math.abs(wrap(mainYaw - branchYaw)) < 1e-6;
            if (row.mainDistance() + BED_END * scale <= main.length()) {
                fixed(parts, name, row.main(), mainYaw);
                mainEnd = row.mainDistance() + BED_END * scale;
                mainIndex = row.index() + 1;
            }
            if (row.branchDistance() >= -1e-6 * scale && row.branchDistance() + BED_END * scale <= branch.length()) {
                if (!coincident) fixed(parts, name, row.branch(), branchYaw);
                branchEnd = row.branchDistance() + BED_END * scale;
                branchIndex = row.index() + 1;
            }
        }
        exitBed(parts, main, mainEnd, mainIndex, scale);
        exitBed(parts, branch, branchEnd, branchIndex, scale);
    }

    private static void exitBed(LinkedHashSet<Part> parts, Path path, double covered, int index, double scale) {
        // Beyond the paired rows each exit has its own length and tangent.
        double remaining = (path.length() - covered) / scale;
        while (remaining >= 2) {
            covered += 2 * scale;
            var pose = path.at(covered - BED_END * scale);
            fixed(parts, bedName(index++), pose.position(), yaw(pose));
            remaining -= 2;
        }
        var end = path.at(path.length());
        double angle = yaw(end);
        NativeTurnoutEnds.caps((remaining + BED_END - NativeTurnoutEnds.DISTANT_END) * scale, scale,
                (name, inset) -> fixed(parts, name, shifted(end.position(), angle, 0, -inset), angle));
    }

    private static Wings wings(LinkedHashSet<Part> parts, Path main, Path branch, Crossing crossing,
                               double side, double mainFront, double branchFront, double scale) {
        double mainYaw = yaw(main.at(crossing.main())), branchYaw = yaw(branch.at(crossing.branch()));
        double angle = Math.abs(wrap(mainYaw-branchYaw));
        // Offset toward the incoming side, shared by standalone and scissors turnouts.
        double offset = .0625*scale/Math.sin(angle);
        var branchIncoming = wing(parts,side > 0 ? "wingR" : "wingL",shifted(crossing.point(),branchYaw,0,-offset),
                mainFront,direction(branch,crossing.branch()-scale,crossing.branch()),-side*WING_X,scale);
        var mainIncoming = wing(parts,side > 0 ? "wingL" : "wingR",shifted(crossing.point(),mainYaw,0,-offset),
                branchFront,direction(main,crossing.main()-scale,crossing.main()),side*WING_X,scale);
        return new Wings(mainIncoming,branchIncoming);
    }
    private static TrackVector wing(LinkedHashSet<Part> parts, String name, TrackVector origin,
                                    double front, double rear, double localX, double scale) {
        fixed(parts, name + "f", origin, front);
        var joint = shifted(origin, front, localX * scale, 0);
        var rearOrigin = shifted(joint, rear, -localX * scale, 0);
        fixed(parts, name + "r", rearOrigin, rear);
        return shifted(joint, rear, 0, WING_REAR * scale);
    }

    private static List<Exit> coreExits(LinkedHashSet<Part> parts, Path path, double inner, Frog frog,
                                        double crossing, double scale) {
        double outgoing = station(path, frog.outgoing(), path.at(crossing).tangent());
        double protectedEnd = outgoing; var frame = path.at(outgoing);
        // Only crossing cores request these exits; ordinary turnouts retain the complete unsuffixed wings.
        for (var part : parts) if (part.name().startsWith("nose") || part.name().startsWith("wing")) {
            var names = part.name().equals("wingLf") || part.name().equals("wingRf")
                    ? List.of("guard"+part.name().charAt(4)+"_short", "wingFront"+part.name().charAt(4)+"_short") : List.of(part.name());
            for (String name : names) {
                var fixed = new NativeDiamondLayout.Part(name, part.position(), part.yaw(), part.localX(), part.localZ(), 0);
                for (var point : NativeDiamondLayout.coreFootprint(fixed, scale).hull())
                    protectedEnd = Math.max(protectedEnd, outgoing+projection(point, frame.position(), frame.tangent()));
            }
        }
        if (protectedEnd > path.length()) throw new InvalidLayout(Problem.SPACE,
                NativeLayoutDiagnostic.at("core_boundary", "layout", (int)inner, protectedEnd, path.length(), 0));
        return List.of(new Exit((int)inner, outgoing, frog.outgoing(), direction(path, crossing, crossing+2*scale), protectedEnd),
                new Exit((int)-inner, protectedEnd, path.edge(protectedEnd, -inner*RAIL_X*scale), yaw(path.at(protectedEnd)), protectedEnd));
    }

    /** Continuous reference retains the old row phase's average offset without two-meter jumps. */
    private static RowFrame bladeReference(Path main, Path branch, double toe, double scale) {
        return row(main, branch, Math.max(0, toe-2*scale), -1, scale);
    }

    private static BladeSolution solveBlade(Path path, Path stock, double frog, double toe, double inner,
                                            Frog ports, TrackVector oldTip, TrackVector referenceTip,
                                            double scale, String label, Policy connectionPolicy) {
        try (var stage = NativeLayoutProfile.stage("turnout/solveBlade/"+label)) {
            if (stage != null) {
                stage.value("path", label); stage.value("side", inner); stage.value("toe", toe); stage.value("scale", scale);
                stage.value("pathLength", path.length());
                stage.value("candidateAttempts", 0L); stage.value("candidateFailures", 0L);
                stage.value("positionRefinements", 0L); stage.value("motionRefinements", 0L);
            }
            try {
                var result = solveBladeInternal(path, stock, frog, toe, inner, ports, oldTip, referenceTip, scale, label, connectionPolicy);
                if (stage != null) {
                    stage.value("tip", result.tipStation()); stage.value("heel", result.heelStation());
                    stage.value("root", result.root()); stage.value("links", result.chain().frames().size());
                }
                return result;
            } catch (RuntimeException | Error failure) { if (stage != null) stage.failure(failure); throw failure; }
        }
    }
    private static BladeSolution solveBladeInternal(Path path, Path stock, double frog, double toe, double inner,
                                             Frog ports, TrackVector oldTip, TrackVector referenceTip,
                                             double scale, String label, Policy connectionPolicy) {
        var profile = NativeLayoutProfile.current();
        double incoming = station(path, ports.incoming(), path.at(frog).tangent());
        double offset = inner*RAIL_X*scale, tolerance = SOLVE_TOLERANCE*scale;
        double nominalEnd;
        try { nominalEnd = chordStation(path, offset, oldTip, (BLADE_JOIN-BLADE_TIP)*scale, toe, incoming, tolerance); }
        catch (InvalidLayout failure) { throw new InvalidLayout(Problem.SPACE,
                NativeLayoutDiagnostic.at("blade_nominal_length", label, (int)inner, toe, incoming, (BLADE_JOIN-BLADE_TIP)*scale)); }
        double length = distance(referenceTip, path.edge(nominalEnd, offset));
        if (profile != null) profile.value("targetLength", length);
        double referenceStation = contactStation(path, offset, referenceTip, 0, incoming, tolerance);
        var referenceEdge = path.edge(referenceStation, offset);
        double nominalHeel = distance(referenceEdge, path.edge(incoming, offset)) < length*2/3 ? incoming
                : chordStation(path, offset, referenceEdge, length*2/3, referenceStation, incoming, tolerance);
        double preferredTip = backwardChordStation(path, offset, path.edge(nominalHeel, offset),
                length, 0, referenceStation, tolerance);
        double preferredRoot = frog*(1-0.4*frog/path.length());
        int count = Math.max(1, (int)Math.ceil(incoming/(0.1*scale)));
        var samples = new ArrayList<TipSample>(); var candidates = new ArrayList<TipSample>();
        try {
            var preferred = tipSample(path, stock, preferredTip, inner, scale);
            if (Math.abs(preferred.offset()) < HEAD_HALF) candidates.add(preferred);
        } catch (InvalidLayout failure) { /* The nominal tip is only a preference. */ }
        for (int i = 0; i <= count; i++) {
            try {
                var sample = tipSample(path, stock, incoming*i/count, inner, scale);
                samples.add(sample);
                if (Math.abs(sample.offset()) < HEAD_HALF) candidates.add(sample);
            } catch (InvalidLayout failure) { /* This section has no stock working-edge intersection. */ }
        }
        for (int i = 1; i < samples.size(); i++) {
            var a = samples.get(i-1); var b = samples.get(i);
            if (b.distance()-a.distance() > incoming/count*1.01) continue;
            for (double target : new double[]{0, -HEAD_HALF+SOLVE_TOLERANCE, HEAD_HALF-SOLVE_TOLERANCE}) {
                if ((a.offset()-target)*(b.offset()-target) > 0) continue;
                double lo = a.distance(), hi = b.distance(), start = a.offset()-target;
                while (hi-lo > tolerance) {
                    double mid = (lo+hi)/2, value = tipSample(path, stock, mid, inner, scale).offset()-target;
                    if (start*value <= 0) hi = mid; else { lo = mid; start = value; }
                }
                var sample = tipSample(path, stock, (lo+hi)/2, inner, scale);
                if (Math.abs(sample.offset()) < HEAD_HALF) candidates.add(sample);
            }
        }
        candidates.sort(java.util.Comparator.comparingDouble((TipSample value) -> Math.abs(value.distance()-preferredTip))
                .thenComparingDouble(TipSample::distance));
        if (profile != null) { profile.value("candidates", candidates.size()); profile.value("samples", samples.size()); }
        var failures = new ArrayList<TipSample>(); InvalidLayout closestFailure = null;
        for (var tip : candidates) {
            if (profile != null) profile.count("candidateAttempts");
            BladeSolution result;
            try { result = bladeCandidate(path, stock, tip, length, preferredRoot, incoming, inner, scale, label, connectionPolicy); }
            catch (InvalidLayout failure) {
                if (profile != null) profile.count("candidateFailures");
                failures.add(tip); if (closestFailure == null) closestFailure = failure; continue;
            }
            if (!failures.isEmpty()) {
                var failed = failures.stream().min(java.util.Comparator.comparingDouble(value -> Math.abs(value.distance()-tip.distance()))).orElseThrow();
                double valid = tip.distance(), invalid = failed.distance();
                var best = tip;
                while (Math.abs(valid-invalid) > tolerance) {
                    if (profile != null) { profile.count("positionRefinements"); profile.count("candidateAttempts"); }
                    double distance = (valid+invalid)/2;
                    try {
                        var middle = tipSample(path, stock, distance, inner, scale);
                        var candidate = bladeCandidate(path, stock, middle, length, preferredRoot, incoming, inner, scale, label, connectionPolicy);
                        if (Math.abs(middle.distance()-preferredTip) < Math.abs(best.distance()-preferredTip)) { valid = middle.distance(); best = middle; result = candidate; }
                        else invalid = middle.distance();
                    } catch (InvalidLayout failure) { if (profile != null) profile.count("candidateFailures"); invalid = distance; }
                }
            }
            return result;
        }
        if (closestFailure != null) throw closestFailure;
        throw new InvalidLayout(Problem.SPACE, NativeLayoutDiagnostic.at("blade_contact_interval", label, (int)inner, 0, incoming, HEAD_HALF));
    }

    private static TipSample tipSample(Path path, Path stock, double station, double inner, double scale) {
        double offset = inner*RAIL_X*scale; var pose = path.at(station);
        if (1-offset*pose.curvature() <= 0) throw new InvalidLayout(Problem.SPACE);
        var center = path.edge(station, offset);
        double stockStation = projectedStation(stock, inner*RAIL_WORK_X*scale, center,
                spineKnot(path, offset, station, scale).first(), 0, stock.length(), SOLVE_TOLERANCE*scale);
        var point = stock.edge(stockStation, inner*RAIL_WORK_X*scale);
        double across = projection(point, center, pose.lateral())/scale;
        return new TipSample(station, across, point, stockStation);
    }

    private static BladeSolution bladeCandidate(Path path, Path stock, TipSample tip, double length,
                                                double preferredRoot, double incoming, double inner,
                                                double scale, String label, Policy connectionPolicy) {
        double offset = inner*RAIL_X*scale, tolerance = SOLVE_TOLERANCE*scale;
        if (Math.abs(tip.offset()) >= HEAD_HALF) throw new InvalidLayout(Problem.SPACE,
                NativeLayoutDiagnostic.at("blade_tip_width", label, (int)inner, 0, Math.abs(tip.offset()), HEAD_HALF));
        double tipStation = tip.distance(), heelStation, connectorStation;
        var spineTip = path.edge(tipStation, offset);
        try { heelStation = chordStation(path, offset, spineTip, length, tipStation, incoming, tolerance); }
        catch (InvalidLayout failure) { throw new InvalidLayout(Problem.SPACE,
                NativeLayoutDiagnostic.at("blade_full_length", label, (int)inner, tipStation, incoming, length)); }
        var rear = path.edge(heelStation, offset);
        try { connectorStation = chordStation(path, offset, rear, RAIL_STEP*scale, heelStation, incoming-CONNECTION_STEP*scale, tolerance); }
        catch (InvalidLayout failure) { throw new InvalidLayout(Problem.SPACE,
                NativeLayoutDiagnostic.at("blade_connector", label, (int)inner, heelStation, incoming-CONNECTION_STEP*scale, RAIL_STEP*scale)); }
        double low = connectorStation+CONNECTION_STEP*scale, high = incoming-tolerance;
        if (low > high) throw new InvalidLayout(Problem.SPACE,
                NativeLayoutDiagnostic.at("blade_root_space", label, (int)inner, connectorStation, incoming, CONNECTION_STEP*scale));
        double root = Math.clamp(preferredRoot, low, high); var anchor = path.edge(root, offset);
        var tipOffset = NativeRailCurve.add(tip.point(), spineTip, -1);
        var stroke = new Stroke(path.at(tipStation).lateral(), tipOffset, inner, scale);
        NativeTurnoutBladeChain reference;
        try {
            reference = NativeTurnoutBladeChain.reference(tipStation, heelStation, connectorStation, root,
                    station -> bladeNode(path, offset, station), stroke);
        } catch (InvalidLayout failure) {
            throw new InvalidLayout(failure.problem(),
                    NativeLayoutDiagnostic.at("blade_motion", label, (int)inner, tipStation, root, stroke.targetOpening()));
        }
        for (int i = 1; i < reference.frames().size(); i++) {
            double segmentLength = reference.frames().get(i).length();
            if (segmentLength > 1.58 * scale)
                throw new InvalidLayout(Problem.SPACE,
                        NativeLayoutDiagnostic.at("blade_source_coverage", label, (int)inner, 0, segmentLength, 1.58 * scale));
        }
        var boundaries = new ArrayList<Double>(); boundaries.add(tipStation); boundaries.add(heelStation);
        for (var node : reference.nodes()) boundaries.add(node.distance());
        var fitting = new ArrayList<Double>(); fitting.add(tipStation);
        for (int i = 1; i < boundaries.size(); i++) {
            double a = boundaries.get(i-1), b = boundaries.get(i);
            int count = Math.max(1, (int)Math.ceil((b-a)/(0.1*scale)));
            for (int j = 1; j <= count; j++) fitting.add(j == count ? b : a+(b-a)*j/count);
        }
        var spine = NativeRailCurve.fit(s -> {
            double factor = 1-offset*path.at(s).curvature();
            if (factor <= 0) throw new InvalidLayout(Problem.SPACE,
                    NativeLayoutDiagnostic.at("blade_offset_curve", label, (int)inner, s, s, 0));
            return spineKnot(path, offset, s, scale);
        }, fitting, tolerance);
        var chain = NativeTurnoutConnections.merge(reference, spine, stroke, connectionPolicy);
        if (chain != reference) {
            boundaries.subList(2,boundaries.size()).clear();
            for (var node : chain.nodes()) boundaries.add(node.distance());
        }
        var frame = chain.frames().getFirst();
        var bladeCurve = spine.local(tipStation, heelStation, spineTip, frame.yaw(), frame.pitch(), scale, frame.length()/scale);
        var edges = new ArrayList<BladeEdge>(); double search = Math.max(0, tip.stockDistance()-tolerance);
        int count = Math.max(2, (int)Math.ceil(length/(0.1*scale)));
        for (int i = 0; i <= count; i++) {
            double s = tipStation+(heelStation-tipStation)*i/count; var sample = spine.at(s); var pose = path.at(s);
            double stockStation = i == 0 ? tip.stockDistance() : projectedStation(stock, inner*RAIL_WORK_X*scale,
                    sample.point(), sample.first(), search, stock.length(), tolerance);
            search = Math.max(0, stockStation-tolerance);
            var edge = i == 0 ? tip.point() : stock.edge(stockStation, inner*RAIL_WORK_X*scale);
            double across = projection(edge, sample.point(), pose.lateral())/scale;
            double t = (double)i/count, smooth = t*t*t*(10+t*(-15+6*t));
            double lower = -HEAD_HALF+(inner*tip.offset()+HEAD_HALF)*(1-smooth);
            if (inner*across < lower-SOLVE_TOLERANCE) throw new InvalidLayout(Problem.SPACE,
                    NativeLayoutDiagnostic.at("blade_taper", label, (int)inner, lower, inner*across, 0));
            edges.add(new BladeEdge((float)(frame.length()/scale*i/count), (float)across));
        }
        if (inner*edges.getLast().offset() < 1.2*HEAD_HALF) throw new InvalidLayout(Problem.SPACE,
                NativeLayoutDiagnostic.at("blade_heel_width", label, (int)inner, 0, inner*edges.getLast().offset(), 1.2*HEAD_HALF));
        var normal = NativeRailCurve.cross(spine.at(tipStation).first(), path.at(tipStation).lateral());
        double height = NativeRailCurve.dot(tipOffset, normal)/Math.sqrt(NativeRailCurve.dot(normal, normal))/scale;
        return new BladeSolution(tipStation, heelStation, root, anchor, chain, List.copyOf(boundaries),
                spine, bladeCurve, new BladeContact(edges, bladeCurve, inner, height));
    }

    private static void rails(LinkedHashSet<Part> parts, Path path, double frog,
                              double inner, boolean reverse, Frog ports, BladeSolution blade,
                              RowFrame normal, boolean branch, double scale, List<Exit> exits) {
        double incoming = station(path, ports.incoming(), path.at(frog).tangent());
        double outgoing = station(path, ports.outgoing(), path.at(frog).tangent());
        double root = blade.root(); var anchor = blade.anchor(); double fixedYaw = yaw(path.at(root));
        var chain = blade.chain(); var spine = blade.spine(); var bladeCurve = blade.bladeCurve();
        var boundaries = blade.boundaries(); var bladeContact = blade.contact();
        Motion next = null;
        var chainParts = new ArrayList<Part>();
        for (int i = chain.frames().size() - 1; i >= 0; i--) {
            var frame = chain.frames().get(i);
            float derivedLength = i == 0 ? (float)(frame.length() / scale) : 0;
            double localZ = i == 0 ? BLADE_JOIN - derivedLength : -frame.length() / (2 * scale);
            double travel = chain.travel() * chain.weights().get(i);
            Motion motion = null;
            // A zero-rotation suffix is fixed; the remaining chain anchors to its start.
            if (next != null || travel != 0) {
                next = new Motion(next, frame.end(), frame.length(), frame.yaw(), frame.pitch(), travel, reverse,
                        inner * RAIL_X, localZ, i == 0, 0);
                motion = next;
            }
            double startYaw = chain.tangents().get(i), endYaw = chain.tangents().get(i + 1);
            double from = boundaries.get(i), to = boundaries.get(i + 1);
            var localCurve = i == 0 ? bladeCurve : spine.local(from, to, frame.start(), frame.yaw(), frame.pitch(), scale, frame.length() / scale);
            chainParts.add(new Part(i == 0 ? (inner > 0 ? "L1" : "R1") : (inner > 0 ? "railL" : "railR"),
                    frame.start(), frame.yaw(), frame.pitch(), inner * RAIL_X, localZ,
                    i == 0 ? 0 : (float)(frame.length() / scale), derivedLength,
                    i == 0 ? bladeContact : null, i == 0 ? null : new RailBend((float)wrap(startYaw - frame.yaw()),
                            (float)wrap(endYaw - frame.yaw()),localCurve,frame.longSection()), null, motion));
        }
        for (var part : chainParts.reversed()) parts.add(part);

        // The rail junction stays at its original station regardless of the exit sleeper count.
        TrackVector innerEnd = path.edge(path.length(), inner * RAIL_X * scale);
        TrackVector outerEnd = path.edge(path.length(), -inner * RAIL_X * scale);
        double boundary = path.length(), boundaryYaw = yaw(path.at(path.length()));
        if (exits.isEmpty()) {
            double normalStart = branch ? normal.branchDistance() : normal.mainDistance();
            var normalPoint = branch ? normal.branch() : normal.main();
            if (normalStart <= path.length() + SOLVE_TOLERANCE * scale)
                exitSleepers(parts, path, normalStart, scale);
            if (normalStart < path.length()) {
                var firstFrame = new Frame(normalPoint, normalPoint, yaw(path.at(normalStart)), 0, 0);
                innerEnd = localPoint(firstFrame, inner * RAIL_X * scale, -0.75 * scale);
                outerEnd = localPoint(firstFrame, -inner * RAIL_X * scale, -0.75 * scale);
                boundary = station(path, innerEnd, path.at(normalStart).tangent());
                boundaryYaw = firstFrame.yaw();
                railRun(parts,path,boundary,path.length(),innerEnd,path.edge(path.length(),inner*RAIL_X*scale),
                        inner,scale,firstFrame.yaw(),true);
                railRun(parts,path,boundary,path.length(),outerEnd,path.edge(path.length(),-inner*RAIL_X*scale),
                        -inner,scale,firstFrame.yaw(),true);
            }
        }
        if (!exits.isEmpty()) {
            innerEnd = exits.get(0).point(); outerEnd = exits.get(1).point(); boundary = exits.get(1).distance();
        }
        // Scissors cores share their stock rails with the global connection generator.
        if (exits.isEmpty()) railRun(parts,path,0,boundary,path.edge(0,-inner*RAIL_X*scale),outerEnd,-inner,scale,yaw(path.at(0)),boundaryYaw);
        railRun(parts, path, root, incoming, anchor, ports.incoming(), inner, scale, fixedYaw);
        if (exits.isEmpty()) railRun(parts, path, outgoing, boundary, ports.outgoing(), innerEnd, inner, scale,
                direction(path, frog, frog + 2 * scale),boundaryYaw);
    }

    private static double projectedStation(Path path, double offset, TrackVector origin, TrackVector direction,
                                           double low, double high, double tolerance) {
        if (projection(path.edge(low, offset), origin, direction) > 0
                || projection(path.edge(high, offset), origin, direction) < 0) throw new InvalidLayout(Problem.SPACE);
        while (high - low > tolerance) {
            double mid = (low + high) / 2;
            if (projection(path.edge(mid, offset), origin, direction) < 0) low = mid; else high = mid;
        }
        return (low + high) / 2;
    }

    private static double projection(TrackVector point, TrackVector origin, TrackVector direction) {
        return (point.x()-origin.x())*direction.x() + (point.y()-origin.y())*direction.y() + (point.z()-origin.z())*direction.z();
    }

    private static double chordStation(Path path, double offset, TrackVector point, double length,
                                       double low, double high, double tolerance) {
        if (high <= low || distance(point, path.edge(high, offset)) < length) throw new InvalidLayout(Problem.SPACE);
        while (high - low > tolerance) {
            double mid = (low + high) / 2;
            if (distance(point, path.edge(mid, offset)) < length) low = mid; else high = mid;
        }
        return (low + high) / 2;
    }

    private static double contactStation(Path path, double offset, TrackVector point,
                                         double low, double high, double tolerance) {
        while (high-low > tolerance) {
            double mid = (low+high)/2; var pose = path.at(mid);
            double along = projection(path.edge(mid, offset), point, pose.tangent())*(1-offset*pose.curvature());
            if (along < 0) low = mid; else high = mid;
        }
        return (low+high)/2;
    }

    private static double backwardChordStation(Path path, double offset, TrackVector point, double length,
                                               double low, double high, double tolerance) {
        // A nominal extension before the entry is clamped; the candidate search still checks the full blade.
        if (distance(point, path.edge(low, offset)) < length) return low;
        while (high-low > tolerance) {
            double mid = (low+high)/2;
            if (distance(point, path.edge(mid, offset)) > length) low = mid; else high = mid;
        }
        return (low+high)/2;
    }

    private static NativeRailCurve.Knot spineKnot(Path path, double offset, double s, double scale) {
        var pose = path.at(s); var t = pose.tangent(); var lateral = pose.lateral();
        double horizontal = Math.hypot(t.x(), t.z()), curvature = pose.curvature();
        double factor = 1 - offset * curvature;
        double lo = Math.max(0, s - 0.001 * scale), hi = Math.min(path.length(), s + 0.001 * scale);
        double curvatureDerivative = (path.at(hi).curvature() - path.at(lo).curvature()) / (hi - lo);
        var first = new TrackVector(t.x()*factor, t.y(), t.z()*factor);
        double normal = curvature * horizontal * horizontal * factor;
        var second = new TrackVector(lateral.x()*normal-t.x()*offset*curvatureDerivative, 0,
                lateral.z()*normal-t.z()*offset*curvatureDerivative);
        return new NativeRailCurve.Knot(s, path.edge(s, offset), first, second);
    }

    private static Node bladeNode(Path path, double offset, double station) {
        var pose = path.at(station);
        return new Node(station, Path.edge(pose, offset), yaw(pose));
    }

    private static void railRun(LinkedHashSet<Part> parts, Path path, double a, double b,
                                TrackVector start, TrackVector end, double side, double scale, double startYaw) {
        railRun(parts,path,a,b,start,end,side,scale,startYaw,false);
    }
    private static void railRun(LinkedHashSet<Part> parts, Path path, double a, double b,
                                TrackVector start, TrackVector end, double side, double scale, double startYaw, boolean pathEndTangent) {
        int oldCount = Math.max(1,(int)Math.ceil((b-a)/(RAIL_STEP*scale)));
        double endYaw = pathEndTangent ? yaw(path.at(b))
                : direction(path.edge(b-(b-a)/oldCount,side*RAIL_X*scale),end);
        railRun(parts,path,a,b,start,end,side,scale,startYaw,endYaw);
    }
    private static void railRun(LinkedHashSet<Part> parts, Path path, double a, double b,
                                TrackVector start, TrackVector end, double side, double scale, double startYaw, double endYaw) {
        if (distance(start,end) < 1e-6*scale) return;
        if (b <= a) throw new InvalidLayout(Problem.SPACE,NativeLayoutDiagnostic.at("fixed_rail_order","rail",(int)side,a,b,0));
        var reference = NativeFixedRails.reference(path.geometry,a,b,side*RAIL_X*scale,start,end,startYaw,endYaw,scale);
        var cuts = NativeFixedRails.cuts(reference,scale);
        for (int i = 1; i < cuts.size(); i++) {
            double from = cuts.get(i-1), to = cuts.get(i), length = (to-from)/scale;
            var first = reference.at(from); double heading = Math.atan2(first.first().x(),first.first().z());
            var curve = reference.local(from,to,first.point(),heading,0,scale,length);
            parts.add(new Part(side > 0 ? "railL" : "railR",first.point(),heading,0,side*RAIL_X,-length/2,length,0,null,
                    new RailBend(0,0,curve),null,null));
        }
    }

    private static void exitSleepers(LinkedHashSet<Part> parts, Path path, double normalStart, double scale) {
        double start = normalStart - .75 * scale;
        for (var support : NativeTurnoutEnds.supports(path.length() - start, scale)) {
            var pose = path.at(start + support.center());
            if (support.pair()) pairedSleeper(parts, support.name(), pose.position(), yaw(pose));
            else fixed(parts, support.name(), pose.position(), yaw(pose));
        }
    }
    private static TrackVector localPoint(Frame f, double x, double z) {
        var center = new TrackVector((f.start().x() + f.end().x()) / 2,
                (f.start().y() + f.end().y()) / 2, (f.start().z() + f.end().z()) / 2);
        double forward = z * Math.cos(f.pitch());
        return new TrackVector(center.x() + Math.cos(f.yaw()) * x + Math.sin(f.yaw()) * forward,
                center.y() + Math.sin(f.pitch()) * z, center.z() - Math.sin(f.yaw()) * x + Math.cos(f.yaw()) * forward);
    }
    static double distance(TrackVector a, TrackVector b) {
        return Math.hypot(Math.hypot(b.x() - a.x(), b.z() - a.z()), b.y() - a.y());
    }
    private static double direction(Path path, double a, double b) {
        return direction(path.at(a).position(), path.at(b).position());
    }
    static double direction(TrackVector a, TrackVector b) {
        return Math.atan2(b.x() - a.x(), b.z() - a.z());
    }
    static String sleeperKind(double row, double frog, double station, double tip, double heel, double scale) {
        return row >= frog ? "sleeper_point01"
                : station >= tip-0.5*scale && station <= heel+0.5*scale ? "sleeper_point03" : "sleeper_point02";
    }

    /** Authored sleeper centers are Z=0 and Z=0.5; place their midpoint on the paired row. */
    private static Part pairedSleeper(LinkedHashSet<Part> parts, String name, TrackVector p, double yaw) {
        var part = new Part(name, p, yaw, 0, 0, 0.25, 0, 0, null, null, null, null);
        parts.add(part); return part;
    }
    private static void fixed(LinkedHashSet<Part> parts, String name, TrackVector p, double yaw) {
        parts.add(new Part(name, p, yaw, 0, 0, 0, 0, 0, null, null, null, null));
    }
    private static double yaw(TrackPose p) { return Math.atan2(p.tangent().x(), p.tangent().z()); }
    static double wrap(double value) { return Math.atan2(Math.sin(value), Math.cos(value)); }
    private static TrackVector shifted(TrackVector p, double yaw, double x, double z) {
        return new TrackVector(p.x() + Math.cos(yaw) * x + Math.sin(yaw) * z, p.y(),
                p.z() - Math.sin(yaw) * x + Math.cos(yaw) * z);
    }
    private static double transverseStation(Path path, TrackPose reference) {
        return station(path, reference.position(), reference.tangent());
    }
    private static double station(Path path, TrackVector point, TrackVector tangent) {
        double lo = 0, hi = path.length();
        for (int i = 0; i < 16; i++) {
            double s = (lo + hi) / 2;
            var p = path.at(s).position();
            double along = (p.x() - point.x()) * tangent.x() + (p.z() - point.z()) * tangent.z();
            if (along < 0) lo = s; else hi = s;
        }
        double result = (lo + hi) / 2;
        if (path.at(result).tangent().x() * tangent.x() + path.at(result).tangent().z() * tangent.z() < 0.5) {
            throw new InvalidLayout(Problem.SPACE);
        }
        return result;
    }

    private static Crossing crossing(Path main, Path branch, double offset, double scale) {
        var a = flatten(main, offset, scale); var b = flatten(branch, -offset, scale);
        Crossing result = null;
        for (int i = 1; i < a.size(); i++) for (int j = 1; j < b.size(); j++) {
            var p = a.get(i - 1); var q = b.get(j - 1);
            var pe = a.get(i); var qe = b.get(j);
            double rx = pe.point().x() - p.point().x(), rz = pe.point().z() - p.point().z();
            double sx = qe.point().x() - q.point().x(), sz = qe.point().z() - q.point().z();
            double denominator = rx * sz - rz * sx;
            if (Math.abs(denominator) < 1e-12) continue;
            double dx = q.point().x() - p.point().x(), dz = q.point().z() - p.point().z();
            double t = (dx * sz - dz * sx) / denominator, u = (dx * rz - dz * rx) / denominator;
            if (t < 0 || t > 1 || u < 0 || u > 1) continue;
            var candidate = new Crossing(p.distance() + t * (pe.distance() - p.distance()),
                    q.distance() + u * (qe.distance() - q.distance()),
                    new TrackVector(p.point().x() + t * rx, p.point().y(), p.point().z() + t * rz));
            if (result != null && Math.abs(result.main() - candidate.main()) > 0.01 * scale) {
                throw new InvalidLayout(Problem.SPACE);
            }
            result = candidate;
        }
        if (result == null) throw new InvalidLayout(Problem.FROG);
        return result;
    }

    private static List<Edge> flatten(Path path, double offset, double scale) {
        var result = new ArrayList<Edge>();
        var first = new Edge(0, path.edge(0, offset));
        result.add(first);
        flatten(path, offset, scale, first, new Edge(path.length(), path.edge(path.length(), offset)), 0, result);
        return result;
    }
    private static void flatten(Path path, double offset, double scale, Edge a, Edge b, int depth, List<Edge> output) {
        double s = (a.distance() + b.distance()) / 2;
        var middle = new Edge(s, path.edge(s, offset));
        double dx = middle.point().x() - (a.point().x() + b.point().x()) / 2;
        double dz = middle.point().z() - (a.point().z() + b.point().z()) / 2;
        if (depth < 16 && (b.distance() - a.distance() > 2 * scale || Math.hypot(dx, dz) > 0.0005 * scale)) {
            flatten(path, offset, scale, a, middle, depth + 1, output);
            flatten(path, offset, scale, middle, b, depth + 1, output);
        } else output.add(b);
    }
}

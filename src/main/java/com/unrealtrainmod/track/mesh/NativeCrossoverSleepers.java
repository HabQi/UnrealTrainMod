/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.mesh;

import com.unrealtrainmod.track.geometry.TrackVector;
import java.util.ArrayList;
import java.util.List;
import static com.unrealtrainmod.track.mesh.NativeRailCurve.*;

/** Shared interior rows and one paired approach per physical port. */
final class NativeCrossoverSleepers {
    private static final double HALF_WIDTH = 1.23913071;
    private NativeCrossoverSleepers() {}
    private record Placement(int path, NativeCrossoverLayout.Node node) {}

    static List<NativeCrossoverLayout.Sleeper> build(NativeCrossoverLayout.Kind kind, List<NativeCrossoverLayout.Path> paths,
                                                  List<NativeCrossoverLayout.SleeperZone> zones, double scale) {
        var reference = paths.getFirst(); var output = new ArrayList<NativeCrossoverLayout.Sleeper>();
        var range = NativeCrossoverLayout.referenceRange(paths); double first = range[0], last = range[1];
        // Keep the shared interior rows. Refit only the last two metres of each physical port.
        double[] starts = {paths.get(0).length(), paths.get(1).length()};
        double[] ends = starts.clone();
        double[] stations = new double[paths.size()];
        for (double s = Math.floor(first/scale)*scale-.25*scale; s-.25*scale < last; s += scale) {
            var row = reference.extended(s);
            for (int p = 0; p < paths.size(); p++)
                stations[p] = NativeCrossoverLayout.rowStation(paths.get(p), row);
            var pending = new ArrayList<Placement>();
            for (int p = 0; p < paths.size(); p++) {
                var path = paths.get(p);
                if (!onPath(path, stations[p], scale)) continue;
                if (p < 2) {
                    double fromEnd = path.length() - stations[p];
                    if (Math.min(stations[p], fromEnd) < 2 * scale) continue;
                    starts[p] = Math.min(starts[p], stations[p]);
                    ends[p] = Math.min(ends[p], fromEnd);
                } else {
                    // Use the owner's cut on the same transverse row, even when the diagonal is longer.
                    boolean terminal = false;
                    for (var core : kind.cores) if (core.branch() == p) {
                        double main = stations[core.main()];
                        double distance = core.reversed() ? paths.get(core.main()).length() - main : main;
                        if (distance < 2 * scale) terminal = true;
                    }
                    if (terminal) continue;
                }
                pending.add(new Placement(p,path.extended(stations[p])));
            }
            placeRow(output, pending, kind, paths, zones, scale);
        }
        for (int main = 0; main < 2; main++) {
            port(output, main, false, starts[main], kind, paths, zones, scale);
            port(output, main, true, ends[main], kind, paths, zones, scale);
        }
        return List.copyOf(output);
    }

    private static void port(List<NativeCrossoverLayout.Sleeper> output, int main, boolean end, double anchor,
                             NativeCrossoverLayout.Kind kind, List<NativeCrossoverLayout.Path> paths,
                             List<NativeCrossoverLayout.SleeperZone> zones, double scale) {
        var path = paths.get(main);
        int branch = kind.branchAt(main, end);
        // Each pair has centers at +/-0.25 m. Keep the outer center near a half pitch from the port.
        int count = (int)Math.round(anchor / scale - .5);
        double error = anchor - (count + .5) * scale;
        // First absorb up to 12.5 cm per gap, as on the ordinary exit. Only then shift the end row.
        double allowance = .125 * count * scale;
        double residual = error - Math.clamp(error, -allowance, allowance);
        double first = .5 * scale + Math.clamp(residual, -.075 * scale, .075 * scale);
        double step = (anchor - first) / count;
        for (int i = 0; i < count; i++) {
            double distance = first + i * step;
            var node = path.at(end ? path.length() - distance : distance);
            var pending = new ArrayList<Placement>(2);
            pending.add(new Placement(main, node));
            if (branch >= 0) {
                var other = paths.get(branch);
                pending.add(new Placement(branch, other.at(NativeCrossoverLayout.rowStation(other, node))));
            }
            placeRow(output, pending, kind, paths, zones, scale);
        }
    }

    private static void placeRow(List<NativeCrossoverLayout.Sleeper> output, List<Placement> pending,
                                 NativeCrossoverLayout.Kind kind, List<NativeCrossoverLayout.Path> paths,
                                 List<NativeCrossoverLayout.SleeperZone> zones, double scale) {
        while (!pending.isEmpty()) {
            int a = -1, b = -1; double closest = Math.pow(2*HALF_WIDTH*scale,2);
            for (int i = 0; i < pending.size(); i++) for (int j = i+1; j < pending.size(); j++) {
                if (pending.get(i).path() < 2 && pending.get(j).path() < 2) continue;
                var delta = add(pending.get(i).node().point(),pending.get(j).node().point(),-1);
                double distance = dot(delta,delta);
                if (distance < closest) { a = i; b = j; closest = distance; }
            }
            if (a < 0) {
                var item = pending.removeFirst();
                place(output,item,Math.atan2(item.node().tangent().x(),item.node().tangent().z()),-1,0,kind,paths,zones,scale);
                continue;
            }
            var own = pending.get(a); var other = pending.get(b); var path = paths.get(other.path());
            // Solve the same transverse bisector as the turnout and diamond, with end extension.
            double radius = paths.get(own.path()).length()+path.length(), lo = -radius, hi = path.length()+radius;
            for (int iteration = 0; iteration < 40; iteration++) {
                double mid = (lo+hi)/2; var pose = path.extended(mid);
                if (dot(add(pose.point(),own.node().point(),-1),add(pose.tangent(),own.node().tangent(),1)) < 0) lo = mid; else hi = mid;
            }
            double station = (lo+hi)/2;
            pending.remove(b); pending.remove(a);
            if (!onPath(path,station,scale)) {
                for (var item : List.of(own,other)) place(output,item,Math.atan2(item.node().tangent().x(),item.node().tangent().z()),-1,0,kind,paths,zones,scale);
                continue;
            }
            other = new Placement(other.path(),path.extended(station));
            var tangent = add(own.node().tangent(),other.node().tangent(),1);
            double yaw = Math.atan2(tangent.x(),tangent.z());
            var lateral = new TrackVector(Math.cos(yaw),0,-Math.sin(yaw));
            var delta = add(other.node().point(),own.node().point(),-1); double across = dot(delta,lateral);
            var residual = add(delta,lateral,-across);
            if (dot(own.node().tangent(),other.node().tangent()) < .5 || dot(residual,residual) > 1e-10*scale*scale)
                throw new NativeCrossoverLayout.InvalidLayout(NativeCrossoverLayout.Problem.SPACE,
                        NativeLayoutDiagnostic.at("sleeper_pair",paths.get(own.path()).name(),0,own.node().station(),station,1e-5*scale));
            place(output,own,yaw,other.path(),across,kind,paths,zones,scale);
            place(output,other,yaw,own.path(),-across,kind,paths,zones,scale);
        }
    }
    private static boolean onPath(NativeCrossoverLayout.Path path, double station, double scale) {
        return station+.25*scale >= -1e-5*scale && station-.25*scale < path.length();
    }
    private static void place(List<NativeCrossoverLayout.Sleeper> output, Placement item, double yaw, int partner,
                              double across, NativeCrossoverLayout.Kind layoutKind, List<NativeCrossoverLayout.Path> paths,
                              List<NativeCrossoverLayout.SleeperZone> zones, double scale) {
        double length = paths.get(item.path()).length(), station = item.node().station();
        var forward = new TrackVector(Math.sin(yaw),0,Math.cos(yaw));
        double halfPair = .25*scale*Math.abs(dot(forward,item.node().tangent()));
        boolean centralMain = layoutKind == NativeCrossoverLayout.Kind.SCISSORS && item.path() < 2;
        for (var zone : zones) if (zone.path() == item.path()) {
            double directed = zone.reversed() ? length-station : station;
            // Both sleeper centers must be on the central side of each turnout's main-line guard.
            centralMain &= directed-halfPair >= zone.mainGuardEnd()-1e-5*scale;
            var reference = paths.get(zone.reference());
            double referenceStation = NativeCrossoverLayout.station(reference,item.node().point(),forward);
            var frame = reference.at(referenceStation);
            referenceStation += dot(add(item.node().point(),frame.point(),-1),forward)/dot(frame.tangent(),forward);
            double directedReference = zone.reversed() ? reference.length()-referenceStation : referenceStation;
            // Both branches change to point01 on the main line's same reference row.
            double row = Math.floor((directedReference+(.25+1e-5)*scale)/(2*scale))*2*scale;
            String kind = NativeTurnoutLayout.sleeperKind(row,zone.frog(),directed,zone.tip(),zone.heel(),scale);
            if (!kind.endsWith("01")) {
                output.add(new NativeCrossoverLayout.Sleeper(kind+(zone.inner() > 0 ? "R" : "L"),
                        item.node().point(),yaw+(zone.reversed() ? Math.PI : 0)));
                return;
            }
        }
        boolean diamond = item.path() >= 2 && partner >= 2;
        // Coincident rows use the same stable path order as NativeDiamondLayout.
        boolean right = across > 1e-5*scale || Math.abs(across) <= 1e-5*scale && item.path() < partner;
        String name = diamond ? "sleeper_point02"+(right ? "R" : "L") : centralMain ? "sleeper_point02L" : "sleeper_point01";
        output.add(new NativeCrossoverLayout.Sleeper(name,item.node().point(),yaw));
    }
}

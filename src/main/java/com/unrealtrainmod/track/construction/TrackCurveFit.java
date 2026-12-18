/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.track.construction;

import com.unrealtrainmod.track.TrackCurveParameters;
import com.unrealtrainmod.track.TrackPlacementGeometry;
import com.unrealtrainmod.track.TrackVerticalCurveParameters;
import com.unrealtrainmod.track.geometry.TrackVector;

/** Horizontal draft fitting only. Stored control points are never passed through the fitter. */
public final class TrackCurveFit {
    /** Values face out of the existing rail. Shared exits can lack a unique curvature or grade. */
    public record Connection(double yaw, double curvature, double grade) {}

    public static boolean gradeLocked(Connection contact, boolean flatPort) {
        return flatPort || contact != null && Double.isFinite(contact.grade());
    }

    public static TrackVerticalCurveParameters automaticVertical(Connection contact, boolean flatPort, double length) {
        if (!gradeLocked(contact, flatPort)) return null;
        return new TrackVerticalCurveParameters(flatPort ? 0 : contact.grade(), length, contact == null ? 0 : contact.yaw());
    }
    public record Handles(TrackCurveParameters start, TrackCurveParameters end) {}

    private TrackCurveFit() {}

    public static Handles ordinary(TrackVector a, TrackVector b, TrackCurveParameters first, TrackCurveParameters last,
                                   Connection start, Connection end) {
        if (b == null || (a.x() == b.x() && a.z() == b.z())) {
            if (first == null && start != null) first = new TrackCurveParameters(start.yaw(), 1);
            return new Handles(first, last);
        }
        if (first != null && last != null) return new Handles(first, last);
        if (first == null && last == null && start == null && end == null) return new Handles(null, null);
        double from = yaw(a, b, first, start);
        double to = yaw(b, a, last, end) + 180;
        var span = new Span(a, b, from, to, first == null ? 0 : first.length(), last == null ? 0 : last.length(),
                start == null ? Double.NaN : start.curvature(), end == null ? Double.NaN : -end.curvature());
        fit(new Span[]{span});
        return new Handles(first != null ? first : new TrackCurveParameters(span.startYaw(), span.outgoing()),
                last != null ? last : new TrackCurveParameters(span.endYaw() + 180, span.incoming()));
    }

    private static double yaw(TrackVector a, TrackVector b, TrackCurveParameters manual, Connection contact) {
        if (manual == null) return contact == null ? Double.NaN : contact.yaw();
        if (contact != null) return manual.angle();
        return TrackPlacementGeometry.facing(manual, new TrackVector(b.x() - a.x(), 0, b.z() - a.z())).angle();
    }

    // Alternate sweep order so an interior joint can adjust both sides. Compare physical curvatures
    // over the shorter chord. Never build arc-length tables or sample a world during the search.
    static void fit(Span[] spans) {
        for (int pass = 0; pass < 18; pass++) {
            double step = Math.scalb(1.0, -3 - pass / 2);
            for (int j = 0; j < spans.length; j++) {
                int i = (pass & 1) == 0 ? j : spans.length - 1 - j;
                var span = spans[i];
                if (span == null || span.straight || (!span.autoOut && !span.autoIn)) continue;
                var before = i > 0 ? spans[i - 1] : null;
                var after = i + 1 < spans.length ? spans[i + 1] : null;
                span.improve(before, after, step);
            }
        }
    }

    /** All directions follow travel. NaN means a free terminal heading, zero length means automatic. */
    static final class Span {
        private static final int SAMPLES = 8;
        private static final double JOINT_WEIGHT = 16;
        private final double chord, yaw, nominal, lower, upper;
        private final boolean freeStart, freeEnd, autoOut, autoIn, straight;
        private final double startTarget, endTarget;
        private double a, b, out, in;
        private double startK, endK, best;

        Span(TrackVector p, TrackVector q, double from, double to, double outgoing, double incoming,
             double startTarget, double endTarget) {
            double dx = q.x() - p.x(), dz = q.z() - p.z();
            chord = Math.hypot(dx, dz);
            yaw = Math.toDegrees(Math.atan2(-dx, dz));
            this.startTarget = startTarget;
            this.endTarget = endTarget;
            freeStart = Double.isNaN(from);
            freeEnd = Double.isNaN(to);
            autoOut = outgoing == 0;
            autoIn = incoming == 0;
            a = freeStart ? 0 : Math.toRadians(Math.IEEEremainder(from - yaw, 360));
            b = freeEnd ? 0 : Math.toRadians(Math.IEEEremainder(to - yaw, 360));
            if (freeStart) a = freeAngle(-b);
            if (freeEnd) b = freeAngle(-a);
            straight = Math.abs(a) + Math.abs(b) < 1e-12;
            // Circular cubic: 4 R tan(turn/4) / 3 divided by the chord 2 R sin(turn/2).
            double cos = Math.cos(Math.min(Math.PI, Math.abs(a - b)) / 4);
            nominal = 1 / (3 * cos * cos);
            upper = Math.min(.75, TrackCurveParameters.MAX_LENGTH / chord);
            lower = Math.min(upper, Math.max(.15, TrackCurveParameters.MIN_LENGTH / chord));
            out = autoOut ? Math.clamp(nominal, lower, upper) : outgoing / chord;
            in = autoIn ? Math.clamp(nominal, lower, upper) : incoming / chord;
            updateCurvatures();
        }

        double outgoing() { return Math.clamp(out * chord, TrackCurveParameters.MIN_LENGTH, TrackCurveParameters.MAX_LENGTH); }
        double incoming() { return Math.clamp(in * chord, TrackCurveParameters.MIN_LENGTH, TrackCurveParameters.MAX_LENGTH); }
        double startYaw() { return yaw + Math.toDegrees(a); }
        double endYaw() { return yaw + Math.toDegrees(b); }

        private static double freeAngle(double angle) {
            return Math.clamp(angle, -Math.PI / 2 + 1e-6, Math.PI / 2 - 1e-6);
        }

        private void updateCurvatures() {
            double cross = Math.sin(b - a);
            startK = 2 * (Math.sin(a) + in * cross) / (3 * out * out * chord);
            endK = 2 * (-Math.sin(b) + out * cross) / (3 * in * in * chord);
        }

        private void improve(Span before, Span after, double step) {
            best = evaluate(before, after, a, b, out, in);
            if (autoOut) {
                double base = out;
                consider(before, after, a, b, Math.max(lower, base - step), in);
                consider(before, after, a, b, Math.min(upper, base + step), in);
            }
            if (autoIn) {
                double base = in;
                consider(before, after, a, b, out, Math.max(lower, base - step));
                consider(before, after, a, b, out, Math.min(upper, base + step));
            }
            if (freeStart) {
                double base = a;
                consider(before, after, freeAngle(base - 2 * step), b, out, in);
                consider(before, after, freeAngle(base + 2 * step), b, out, in);
            }
            if (freeEnd) {
                double base = b;
                consider(before, after, a, freeAngle(base - 2 * step), out, in);
                consider(before, after, a, freeAngle(base + 2 * step), out, in);
            }
            updateCurvatures();
        }

        private void consider(Span before, Span after, double a, double b, double out, double in) {
            double score = evaluate(before, after, a, b, out, in);
            if (score >= best) return;
            best = score;
            this.a = a;
            this.b = b;
            this.out = out;
            this.in = in;
        }

        // Analytic signed curvature in a unit chord frame (+Y here means increasing Minecraft yaw).
        // Penalize sharp peaks and curvature changes as well as mismatches at the two joints.
        private double evaluate(Span before, Span after, double a, double b, double out, double in) {
            double x0 = out * Math.cos(a), y0 = out * Math.sin(a);
            double x2 = in * Math.cos(b), y2 = in * Math.sin(b);
            double x1 = 1 - x0 - x2, y1 = -y0 - y2;
            double score = .1 * (square(out - nominal) + square(in - nominal));
            // Opposite sides of the chord allow a single turn. Same-side tangents need an S bend.
            boolean singleTurn = a * b <= 0;
            double previous = 0, first = 0;
            for (int i = 0; i <= SAMPLES; i++) {
                double t = (double)i / SAMPLES, u = 1 - t;
                double lx = u * x0 + t * x1, ly = u * y0 + t * y1;
                double rx = u * x1 + t * x2, ry = u * y1 + t * y2;
                double x = u * lx + t * rx, y = u * ly + t * ry;
                double speed2 = x * x + y * y;
                if (speed2 < 1e-20) return Double.POSITIVE_INFINITY;
                double k = (2.0 / 3) * (y * (rx - lx) - x * (ry - ly)) / (speed2 * Math.sqrt(speed2));
                if (i == 0) first = k / chord;
                else score += square(k - previous);
                if (singleTurn && k * (a - b) < 0) score += square(k);
                score += .002 * k * k;
                previous = k;
            }
            return score + mismatch(first, before == null ? startTarget : before.endK, before)
                    + mismatch(previous / chord, after == null ? endTarget : after.startK, after);
        }

        private double mismatch(double k, double target, Span neighbor) {
            if (!Double.isFinite(target)) return 0;
            double scale = neighbor == null ? chord : Math.min(chord, neighbor.chord);
            return JOINT_WEIGHT * square((k - target) * scale);
        }

        private static double square(double x) { return x * x; }
    }
}

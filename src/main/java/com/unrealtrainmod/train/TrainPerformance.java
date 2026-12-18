/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.train;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import net.minecraft.network.chat.Component;

/** Per-level server-thread samples. Sorting, aggregation and formatting happen only on request. */
final class TrainPerformance {
    enum Phase {
        PREPARE, ROUTE, DYNAMICS, POSE, OCCUPANCY, TURNOUT, COUPLING, WAIT, VISIBILITY, ENTITIES, SYNC
    }

    private static final int RECENT = 20;
    private static final int WINDOW = 200;
    private static final String KEY = "commands.unrealtrainmod.train.stats.";
    private static final Phase[] PHASES = Phase.values();

    private static final class Sample {
        final long[] nanos = new long[PHASES.length];
        long total, mapNanos;
        int tick, probes, fast, steps, poses, created, recycled, rejected, mapPackets;

        void reset(int tick) {
            Arrays.fill(nanos, 0);
            this.tick = tick;
            total = mapNanos = 0;
            probes = fast = steps = poses = created = recycled = rejected = mapPackets = 0;
        }
    }

    private final Sample[] history = new Sample[WINDOW];
    private Sample current = new Sample();
    private int cursor, size;
    private Phase phase;
    private long started, changed;

    TrainPerformance() {
        Arrays.setAll(history, i -> new Sample());
    }

    void begin(int tick) {
        current.reset(tick);
        phase = Phase.TURNOUT;
        started = changed = System.nanoTime();
    }

    /** Exclusive timing. Calls from commands outside the normal manager tick are ignored. */
    Phase enter(Phase next) {
        var previous = phase;
        if (previous != null && previous != next) {
            long now = System.nanoTime();
            current.nanos[previous.ordinal()] += now - changed;
            changed = now;
            phase = next;
        }
        return previous;
    }

    void finish() {
        enter(null);
        current.total = changed - started;
        var spare = history[cursor];
        history[cursor] = current;
        current = spare;
        cursor = (cursor + 1) % WINDOW;
        if (size < WINDOW) size++;
    }

    void probe() { current.probes++; }

    void solved(int cars) { current.poses += cars; }

    void committed(boolean fast) {
        current.steps++;
        if (fast) current.fast++;
    }

    void created() { if (phase != null) current.created++; }
    void recycled() { if (phase != null) current.recycled++; }
    void rejected() { if (phase != null) current.rejected++; }

    private Sample latest(int offset) {
        return history[(cursor + WINDOW - 1 - offset) % WINDOW];
    }

    // The map post-tick listener runs after the manager. Never charge it to a previous tick.
    void mapRefresh(int tick, long nanos, int packets) {
        if (size == 0 || latest(0).tick != tick) return;
        var sample = latest(0);
        sample.mapNanos = nanos;
        sample.mapPackets = packets;
    }

    void report(List<Component> lines, boolean detail) {
        if (size == 0) {
            lines.add(Component.translatable(KEY + "empty"));
            return;
        }
        int count = detail ? size : Math.min(size, RECENT);
        long sum = 0;
        var peak = latest(0);
        for (int i = 0; i < count; i++) {
            var sample = latest(i);
            sum += sample.total;
            if (sample.total > peak.total) peak = sample;
        }
        lines.add(Component.translatable(KEY + "timing", count, ms(sum, count), ms(peak.total, 1)));
        if (!detail) return;

        var totals = new long[count];
        var times = new long[PHASES.length];
        long probes = 0, fast = 0, steps = 0, poses = 0, created = 0, recycled = 0, rejected = 0;
        long mapSum = 0, mapPeak = 0, packets = 0;
        int refreshes = 0;
        for (int i = 0; i < count; i++) {
            var sample = latest(i);
            totals[i] = sample.total;
            for (int j = 0; j < times.length; j++) times[j] += sample.nanos[j];
            probes += sample.probes;
            fast += sample.fast;
            steps += sample.steps;
            poses += sample.poses;
            if (i < RECENT) {
                created += sample.created;
                recycled += sample.recycled;
                rejected += sample.rejected;
            }
            if (sample.mapPackets != 0) {
                refreshes++;
                mapSum += sample.mapNanos;
                mapPeak = Math.max(mapPeak, sample.mapNanos);
                packets += sample.mapPackets;
            }
        }
        Arrays.sort(totals);
        int largest = 0;
        for (int i = 1; i < peak.nanos.length; i++) {
            if (peak.nanos[i] > peak.nanos[largest]) largest = i;
        }
        var label = Component.translatable(KEY + "phase." + PHASES[largest].name().toLowerCase(Locale.ROOT));
        lines.add(Component.translatable(KEY + "percentiles", percentile(totals, 95), percentile(totals, 99),
                label, ms(peak.nanos[largest], 1)));
        lines.add(Component.translatable(KEY + "motion", ms(times[Phase.DYNAMICS.ordinal()], count),
                ms(times[Phase.POSE.ordinal()], count), ms(times[Phase.ROUTE.ordinal()], count)));
        lines.add(Component.translatable(KEY + "track", ms(times[Phase.OCCUPANCY.ordinal()], count),
                ms(times[Phase.TURNOUT.ordinal()], count), ms(times[Phase.COUPLING.ordinal()], count)));
        lines.add(Component.translatable(KEY + "display", ms(times[Phase.VISIBILITY.ordinal()], count),
                ms(times[Phase.ENTITIES.ordinal()], count), ms(times[Phase.SYNC.ordinal()], count)));
        lines.add(Component.translatable(KEY + "other", ms(times[Phase.PREPARE.ordinal()], count),
                ms(times[Phase.WAIT.ordinal()], count)));
        String rate = probes == 0 ? "—" : String.format(Locale.ROOT, "%.1f%%", 100.0 * fast / probes);
        lines.add(Component.translatable(KEY + "steps", steps, fast, probes, rate, poses));
        lines.add(Component.translatable(KEY + "proxies", Math.min(count, RECENT), created, recycled, rejected));
        lines.add(refreshes == 0 ? Component.translatable(KEY + "map_idle")
                : Component.translatable(KEY + "map", refreshes, ms(mapSum, refreshes), ms(mapPeak, 1), packets));
    }

    private static String percentile(long[] sorted, int percent) {
        return ms(sorted[(sorted.length * percent - 1) / 100], 1);
    }

    private static String ms(long nanos, int count) {
        return String.format(Locale.ROOT, "%.3f", nanos / 1e6 / count);
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client;

import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One world window for both render paths. Timings exclude vanilla picking and log formatting. */
final class TrainPickingStats {
    private static final Logger LOGGER = LoggerFactory.getLogger("UnrealTrainMod/Picking");
    private static final long WINDOW = 5_000_000_000L;
    private static TrainPickingStats current;

    private long first, picks, tracked, hits, totalNanos, maxNanos;
    long candidates, bodyBoxes, bogieBoxes, couplerBoxes;

    static TrainPickingStats active() {
        if (!ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean()) {
            if (current != null) clear();
            return null;
        }
        if (current == null) current = new TrainPickingStats();
        return current;
    }

    static void clear() { current = null; }

    void finish(long begin, int trackedCount, boolean hit) {
        long now = System.nanoTime();
        if (picks == 0) first = begin;
        picks++;
        tracked += trackedCount;
        if (hit) hits++;
        long elapsed = now - begin;
        totalNanos += elapsed;
        maxNanos = Math.max(maxNanos, elapsed);
        if (now - first < WINDOW) return;

        LOGGER.info(String.format(Locale.ROOT,
                "Vehicle picking picks=%d tracked=%.2f candidates=%.2f bodyBoxes=%.2f bogieBoxes=%.2f "
                        + "couplerBoxes=%.2f hits=%d avgUs=%.3f maxUs=%.3f",
                picks, (double)tracked / picks, (double)candidates / picks, (double)bodyBoxes / picks,
                (double)bogieBoxes / picks, (double)couplerBoxes / picks, hits, totalNanos / (1000.0 * picks),
                maxNanos / 1000.0));
        clear();
    }
}

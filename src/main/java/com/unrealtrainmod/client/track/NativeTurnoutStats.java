/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import static com.unrealtrainmod.client.track.TrackRenderStats.avg;

import com.unrealtrainmod.track.model.NativeTurnoutCatalog;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;

/** One native fixed model in one view window. Draws can mix models within a page. */
final class NativeTurnoutStats {
    static final List<String> IDS = NativeTurnoutCatalog.all().stream().map(Object::toString).toList();
    final long[] submitted = new long[3];
    private final long[] compared = new long[3];
    private final long[] pages = new long[3];
    private final Set<RailPageSource> sources = Collections.newSetFromMap(new IdentityHashMap<>());
    private long shared, uploaded, requests, hits, missing, failed, waiting;
    long fallbackChunks, layoutFallbacks;

    // Count one decision per assembly, including requests that have no ready representation yet.
    void request(ClientTrackCache.AssemblyEntry entry, Set<Long> chunks, int target, int selected) {
        requests++;
        if (selected == 2) hits++;
        else if (target == 2 || !entry.meshes.keySet().containsAll(chunks)) waiting++;
        else if (!entry.lod.distant.keySet().containsAll(chunks)) missing++;
        else failed++;
    }

    // Compare the same loaded chunks before culling. Different tiers can assign a part to adjacent chunks.
    void compare(TrackStaticMesh full, TrackStaticMesh reduced, TrackStaticMesh distant) {
        compared[0] += full.triangleCount();
        compared[1] += reduced.triangleCount();
        compared[2] += distant.triangleCount();
    }

    void page(TrackStaticBuffers.Page page, int bytes) {
        pages[page.domain.trackTier()] += bytes;
        if (page.instances != null && sources.add(page.instances)) shared += page.instances.residentBytes();
    }

    void endView() { sources.clear(); }
    void upload(int bytes) { uploaded += bytes; }

    private String reduction(long baseline) {
        return baseline == 0 ? "n/a" : String.format(Locale.ROOT, "%.2f", 100.0 * (baseline - compared[2]) / baseline);
    }

    void log(Logger logger, String scene, String model, int frames) {
        if (requests + layoutFallbacks + submitted[0] + submitted[1] + submitted[2] + pages[0] + pages[1] + pages[2] + uploaded == 0) return;
        logger.info("Native turnout model [{}] model={} frames={} perFrame fixedTris={}/{}/{} lod2ComparedTris={}/{}/{} "
                        + "lod2CutPctVs0={} lod2CutPctVs1={} lod2FallbackChunks={} | window lod2Requests={} hits={} "
                        + "missing={} failed={} waiting={} layoutFallbacks={} pageUploadBytes={} | residentAvg pageBytes={}/{}/{} sharedRefBytes={}",
                scene, model, frames, avg(submitted[0], frames), avg(submitted[1], frames), avg(submitted[2], frames),
                avg(compared[0], frames), avg(compared[1], frames), avg(compared[2], frames),
                reduction(compared[0]), reduction(compared[1]), avg(fallbackChunks, frames),
                requests, hits, missing, failed, waiting, layoutFallbacks, uploaded,
                pages[0] / frames, pages[1] / frames, pages[2] / frames, shared / frames);
    }
}

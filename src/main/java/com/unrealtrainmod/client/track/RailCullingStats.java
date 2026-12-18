/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;

/** One track statistics window. Pending GPU samples never migrate into the next window. */
final class RailCullingStats {
    final Map<String, Integer> reasons = new LinkedHashMap<>();
    int views, indirect, direct, samples, skipped, queueSamples, timerSamples, requests, syncReads;
    int inside, small, ranges, dispatches, binds;
    int mdiCalls, mdiCommands, unsupported;
    long candidates, triangles, gpuCandidates, gpuTriangles, sampled, visible, sampledTriangles, visibleTriangles;
    long missing, extra, invalid, cpuNanos, gpuNanos, queueNanos, submitNanos, peakBytes, boundsBytes;
    long referenceNanos, copyNanos, readNanos, compareNanos, sampleBytes;
    long planNanos, pollNanos, dispatchNanos, queueCpu, finishNanos, totalNanos, maxNanos;
    long directCpu, indirectCpu, directGl, indirectGl;

    void submitted(int commands, long nanos) {
        if (commands > 0) {
            if (commands > 1) {
                mdiCalls++;
                mdiCommands += commands;
            }
            indirect++;
            indirectCpu += nanos;
        } else {
            direct++;
            directCpu += nanos;
        }
    }

    void log(Logger logger, String scene, String path, int frames) {
        if (views == 0) return;
        String mode = RailGpuCulling.MODE;
        int saved = mdiCommands - mdiCalls;
        logger.info("Rail MDI [{}] path={} enabled={} views={} perView callsBefore={} callsAfter={} callsSaved={} "
                        + "mdiCalls={} mdiCommands={} noBaseInstance={} indirectCpuMs={} submitCpuMs={} submitGpuMs={} "
                        + "packMdi={} packHiZ={}",
                scene, path, RailInstanceBuffer.MDI, views, avg(direct + indirect + saved), avg(direct + indirect),
                avg(saved), avg(mdiCalls), avg(mdiCommands), avg(unsupported), ms(indirectCpu, views),
                ms(totalNanos, views), ms(submitNanos, queueSamples), RailInstanceBuffer.PACK_MDI, RailHiZ.PACK_ENABLED);
        String validation = RailGpuCulling.VERIFY && samples > 0 ? "full" : samples > 0 ? "headers" : "none";
        logger.info("Track GPU culling [{}] path={} mode={} views={} perView candidates={} candidateTris={} "
                        + "indirectCalls={} directCalls={} cpuCullMs={} | samples={} skipped={} inputs={} visible={} "
                        + "culled={} inputTris={} visibleTris={} culledTris={} missing={} extra={} invalid={} "
                        + "cpuCheckMs={} gpuCullMs={} queueSamples={} gpuQueueMs={} | boundsBytes={} peakScratchBytes={} directReasons={} "
                        + "validation={} timerSamples={} gpuSubmitMs={}",
                scene, path, mode, views, avg(candidates), avg(triangles), avg(indirect), avg(direct),
                ms(cpuNanos, views), samples, skipped, sampled, visible, sampled - visible, sampledTriangles,
                visibleTriangles, sampledTriangles - visibleTriangles, RailGpuCulling.VERIFY && samples > 0 ? missing : "n/a",
                RailGpuCulling.VERIFY && samples > 0 ? extra : "n/a", samples > 0 ? invalid : "n/a",
                ms(readNanos + compareNanos, samples),
                ms(gpuNanos, timerSamples), queueSamples, ms(queueNanos, queueSamples), boundsBytes / frames,
                peakBytes, reasons, validation, timerSamples, ms(submitNanos, queueSamples));
        logger.info("Track GPU submit [{}] path={} mode={} views={} perView gpuInputs={} gpuInputTris={} "
                        + "insideRuns={} smallRuns={} gpuRuns={} dispatches={} textureChanges={} "
                        + "| cpuMs plan={} cull={} queue={} finish={} total={} peak={} "
                        + "| cullMs poll={} dispatch={} | queueMs direct={} indirect={} other={} "
                        + "| perCallMs directCall={} indirectCall={} directGL={} indirectGL={}",
                scene, path, mode, views, avg(gpuCandidates), avg(gpuTriangles), avg(inside), avg(small), avg(ranges),
                avg(dispatches), avg(binds), ms(planNanos, views), ms(cpuNanos, views), ms(queueCpu, views),
                ms(finishNanos, views), ms(totalNanos, views), ms(maxNanos, 1), ms(pollNanos, views),
                ms(dispatchNanos, views), ms(directCpu, views), ms(indirectCpu, views),
                ms(queueCpu - directCpu - indirectCpu, views), ms(directCpu, direct), ms(indirectCpu, indirect),
                ms(directGl, direct), ms(indirectGl, indirect));
        logger.info("Track GPU samples [{}] path={} mode={} validation={} requests={} completed={} syncReads={} "
                        + "bytes={} | cpuMs prepare={} copy={} read={} check={} amortized={}",
                scene, path, mode, validation, requests, samples, syncReads, sampleBytes, ms(referenceNanos, requests),
                ms(copyNanos, requests), ms(readNanos, samples), ms(compareNanos, samples),
                ms(referenceNanos + copyNanos + readNanos + compareNanos, views));
    }

    private String avg(long value) { return TrackRenderStats.avg(value, views); }

    private static String ms(long nanos, int count) {
        return count == 0 ? "n/a" : String.format(Locale.ROOT, "%.4f", nanos * 1e-6 / count);
    }
}

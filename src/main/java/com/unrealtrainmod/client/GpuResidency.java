/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import org.slf4j.LoggerFactory;

/** All bookkeeping is render-thread only. The cache that owns a resource also destroys it. */
public final class GpuResidency {
    public enum Kind { BASE_TEXTURE, NATIVE_GEOMETRY, PBR, IRIS, LIGHT, TRACK, FIXED }
    private static final Kind[] KINDS = Kind.values();
    private static final class Entry {
        final Object owner;
        final Kind kind;
        final Runnable release;
        final BooleanSupplier protectedNow;
        int priority;
        long bytes, frame, nanos;
        Entry(Object owner, Kind kind, Runnable release, BooleanSupplier protectedNow, int priority) {
            this.owner = owner;
            this.kind = kind;
            this.release = release;
            this.protectedNow = protectedNow;
            this.priority = priority;
        }
    }

    /** Includes full allocations from their first slice up to publication or cancellation. */
    public static final class Reservation implements AutoCloseable {
        private final boolean replacement;
        private long bytes;
        public Reservation(long size, boolean replacement) {
            this.replacement = replacement;
            grow(size);
        }
        void grow(long size) {
            bytes += size;
            reserved += size;
            if (replacement) replacing += size;
            peak();
        }
        @Override public void close() {
            reserved -= bytes;
            if (replacement) replacing -= bytes;
            bytes = 0;
        }
    }

    private static final LinkedHashMap<Object, Entry> RESIDENT = new LinkedHashMap<>(64, 0.75f, true);
    private static final WeakHashMap<Object, Boolean> EVICTED = new WeakHashMap<>();
    private static final ArrayList<Entry> CANDIDATES = new ArrayList<>();
    private static final long[] BYTES = new long[KINDS.length], LIMITS = new long[KINDS.length];
    private static final Comparator<Entry> ORDER = Comparator.comparingInt((Entry e) -> e.priority)
            .thenComparingLong(e -> e.nanos);
    private static long frame, now = System.nanoTime(), lastLog = now, nextTrim;
    private static long resident, reserved, replacing, peakManaged, peakReserved, peakReplacement;
    private static long uploads, uploadedBytes, evictions, evictedBytes, reuploads, reuploadedBytes;
    private static long crossCalls, crossSaved, rebuilds, rebuiltBytes;

    private GpuResidency() {}

    private static void peak() {
        peakManaged = Math.max(peakManaged, resident + reserved);
        peakReserved = Math.max(peakReserved, reserved);
        peakReplacement = Math.max(peakReplacement, replacing);
    }

    public static void beginFrame() {
        frame++;
        now = System.nanoTime();
    }

    public static void uploaded(Object owner, Kind kind, long bytes, Runnable release) {
        uploaded(owner, kind, bytes, release, null, kind == Kind.PBR ? 1 : 3);
    }

    public static void uploaded(Object owner, Kind kind, long bytes, Runnable release,
                                BooleanSupplier protectedNow, int priority) {
        var entry = RESIDENT.get(owner);
        if (entry == null) {
            entry = new Entry(owner, kind, release, protectedNow, priority);
            RESIDENT.put(owner, entry);
        }
        long added = bytes - entry.bytes;
        BYTES[kind.ordinal()] += added;
        resident += added;
        long uploaded = kind == Kind.PBR ? added : bytes;
        uploadedBytes += uploaded;
        uploads++;
        if (EVICTED.remove(owner) != null) {
            reuploads++;
            reuploadedBytes += uploaded;
        }
        entry.bytes = bytes;
        entry.frame = frame;
        entry.nanos = now;
        peak();
    }

    /** Small item models, moving parts and assembly pages follow their owning resource lifetime. */
    public static void pinned(Object owner, long bytes) {
        uploaded(owner, Kind.FIXED, bytes, null, null, 3);
    }

    public static void used(Object owner) {
        var entry = RESIDENT.get(owner);
        if (entry != null) {
            entry.frame = frame;
            entry.nanos = now;
        }
    }

    public static void worldUse(Object owner, boolean reduced) {
        var entry = RESIDENT.get(owner);
        if (entry != null) {
            entry.priority = reduced ? 2 : 3;
            entry.frame = frame;
            entry.nanos = now;
        }
    }

    public static void released(Object owner) {
        var entry = RESIDENT.remove(owner);
        if (entry == null) return;
        BYTES[entry.kind.ordinal()] -= entry.bytes;
        resident -= entry.bytes;
    }

    public static void crossChunk(int saved) { crossCalls++; crossSaved += saved; }
    public static void rebuilt(long bytes) { rebuilds++; rebuiltBytes += bytes; }

    private static void trim(long budget) {
        boolean custom = GpuMemory.profile() == ClientConfig.MemoryProfile.CUSTOM;
        boolean emergency = GpuMemory.critical() && GpuMemory.availableMiB >= 0 && GpuMemory.availableMiB < 512;
        long target = emergency ? Math.min(budget, Math.max(0, resident + reserved
                - (768 - GpuMemory.availableMiB) * GpuMemory.MIB)) : budget;
        // Stopping just under budget can keep thumbnail generation suspended indefinitely.
        // Only expired preview resources may be reclaimed below the normal target.
        long previewTarget = GpuMemory.constrained() ? GpuMemory.recoveryTarget(budget) : Long.MAX_VALUE;
        if (resident + reserved <= Math.min(target, previewTarget)) {
            if (!custom) return;
            boolean over = false;
            for (var kind : KINDS) {
                if (kind != Kind.FIXED && BYTES[kind.ordinal()] > LIMITS[kind.ordinal()]) over = true;
            }
            if (!over) return;
        }
        long normal = now - (long)(GpuMemory.retention(false) * 1e9);
        long iris = now - (long)(GpuMemory.retention(true) * 1e9);
        for (var entry : RESIDENT.values()) {
            if (entry.release == null || entry.frame >= frame - 1 || entry.protectedNow != null && entry.protectedNow.getAsBoolean()) continue;
            long cutoff = entry.kind == Kind.IRIS || entry.kind == Kind.LIGHT ? iris : normal;
            if (!emergency && entry.nanos > cutoff) continue;
            CANDIDATES.add(entry);
        }
        CANDIDATES.sort(ORDER);
        try {
            for (var entry : CANDIDATES) {
                int slot = entry.kind.ordinal();
                boolean reclaimPreview = entry.priority == 0 && resident + reserved > previewTarget;
                if (custom && !emergency) {
                    if (!reclaimPreview && BYTES[slot] <= LIMITS[slot]) continue;
                } else if (!reclaimPreview && resident + reserved <= target) break;
                if (!RESIDENT.containsKey(entry.owner)) continue;
                released(entry.owner);
                EVICTED.put(entry.owner, true);
                evictions++;
                evictedBytes += entry.bytes;
                entry.release.run();
            }
        } finally { CANDIDATES.clear(); }
    }

    public static void endFrame() {
        if (now < nextTrim) return;
        nextTrim = now + 1_000_000_000L;
        long budget = 0;
        for (var kind : KINDS) {
            LIMITS[kind.ordinal()] = GpuMemory.limit(kind);
            budget += LIMITS[kind.ordinal()];
        }
        GpuMemory.sample(now, resident + reserved, budget);
        trim(budget);
        if (now - lastLog < 5_000_000_000L) return;
        if (ClientConfig.LOG_GPU_MEMORY_STATS.getAsBoolean() || ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean()
                || ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean()) {
            LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                    "GPU residency: base={}B/{}B native={}B/{}B pbr={}B/{}B irisBase={}B/{}B irisLight={}B/{}B rail={}B/{}B fixed={}B "
                    + "resident={}B reserved={}B managed={}B budget={}B peakManaged={}B peakReserved={}B peakReplacement={}B "
                    + "entries={} uploads={} upload={}B evictions={} evicted={}B reuploads={} reuploaded={}B reuploadPercent={} "
                    + "crossChunkCalls={} crossChunkSaved={} rebuiltPages={} rebuilt={}B "
                    + "renderer={} dedicatedMiB={} freeMiB={} source={} selected={} profile={} pressure={} reason={} recoveries={} "
                    + "(managed logical bytes, excludes game, shader targets and driver overhead)",
                    BYTES[0], LIMITS[0], BYTES[1], LIMITS[1], BYTES[2], LIMITS[2], BYTES[3], LIMITS[3],
                    BYTES[4], LIMITS[4], BYTES[5], LIMITS[5], BYTES[6], resident, reserved, resident + reserved, budget,
                    peakManaged, peakReserved, peakReplacement, RESIDENT.size(), uploads, uploadedBytes,
                    evictions, evictedBytes, reuploads, reuploadedBytes, uploadedBytes == 0 ? 0 : 100.0 * reuploadedBytes / uploadedBytes,
                    crossCalls, crossSaved, rebuilds, rebuiltBytes, GpuMemory.renderer, GpuMemory.capacityMiB,
                    GpuMemory.availableMiB, GpuMemory.source, ClientConfig.GPU_MEMORY_PROFILE.get(), GpuMemory.profile(),
                    GpuMemory.pressure(), GpuMemory.reason, GpuMemory.recoveries);
        }
        lastLog = now;
        peakManaged = resident + reserved;
        peakReserved = reserved;
        peakReplacement = replacing;
        uploads = uploadedBytes = evictions = evictedBytes = reuploads = reuploadedBytes = 0;
        crossCalls = crossSaved = rebuilds = rebuiltBytes = 0;
    }
}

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
    /** Both groups draw from BASE_TEXTURE. Only published RGBA storage is counted here. */
    public enum TextureGroup {
        ORIGINAL, DERIVED;

        private long entries, resident, peak, uploads, uploaded, evictions, evicted, reuploads, reuploaded;

        private void report() {
            LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                    "GPU textures: group={} entries={} resident={}B peak={}B uploads={} upload={}B "
                    + "evictions={} evicted={}B reuploads={} reuploaded={}B",
                    this, entries, resident, peak, uploads, uploaded, evictions, evicted, reuploads, reuploaded);
        }

        private void resetWindow() {
            peak = resident;
            uploads = uploaded = evictions = evicted = reuploads = reuploaded = 0;
        }
    }

    private static final Kind[] KINDS = Kind.values();
    private static final class Entry {
        final Object owner;
        final Kind kind;
        final TextureGroup texture;
        final Runnable release;
        final BooleanSupplier protectedNow;
        int priority;
        long bytes, frame, nanos;
        boolean quickReload, extraRetention;
        Entry(Object owner, Kind kind, Runnable release, BooleanSupplier protectedNow, int priority, TextureGroup texture) {
            this.owner = owner;
            this.kind = kind;
            this.texture = texture;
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
    private static final long QUICK_RELOAD_NS = 30_000_000_000L;
    private static final long EXTRA_IDLE_NS = 10_000_000_000L;
    private static final WeakHashMap<Object, Long> EVICTED = new WeakHashMap<>();
    private static final ArrayList<Entry> CANDIDATES = new ArrayList<>();
    private static final long[] BYTES = new long[KINDS.length], LIMITS = new long[KINDS.length];
    private static final Comparator<Entry> ORDER = Comparator.comparingInt((Entry e) ->
                    e.priority == 0 ? 0 : e.extraRetention ? 2 : 1)
            .thenComparingLong(e -> e.nanos).thenComparingInt(e -> e.priority);
    private static long frame, now = System.nanoTime(), lastLog = now, nextTrim;
    private static long previewBytes, peakPreview, previewIrisRequests, previewWorldHits;
    private static long resident, reserved, replacing, peakManaged, peakReserved, peakReplacement;
    private static long uploads, uploadedBytes, evictions, evictedBytes, reuploads, reuploadedBytes;
    private static long crossCalls, crossSaved, rebuilds, rebuiltBytes, quickReloads;

    private GpuResidency() {}

    private static void peak() {
        peakPreview = Math.max(peakPreview, previewBytes);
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
        uploaded(owner, kind, bytes, release, protectedNow, priority, null);
    }

    public static void uploadedTexture(Object owner, TextureGroup texture, long bytes, Runnable release, boolean preview) {
        uploaded(owner, Kind.BASE_TEXTURE, bytes, release, null, preview ? 0 : 3, texture);
    }

    private static void uploaded(Object owner, Kind kind, long bytes, Runnable release,
                                 BooleanSupplier protectedNow, int priority, TextureGroup texture) {
        var entry = RESIDENT.get(owner);
        if (entry == null) {
            entry = new Entry(owner, kind, release, protectedNow, priority, texture);
            RESIDENT.put(owner, entry);
            if (texture != null) texture.entries++;
        }
        long added = bytes - entry.bytes;
        BYTES[kind.ordinal()] += added;
        resident += added;
        if (entry.priority == 0) previewBytes -= entry.bytes;
        entry.priority = priority;
        if (priority == 0) previewBytes += bytes;
        long uploaded = kind == Kind.PBR ? added : bytes;
        uploadedBytes += uploaded;
        uploads++;
        Long evictedAt = EVICTED.remove(owner);
        if (texture != null) {
            texture.resident += added;
            texture.peak = Math.max(texture.peak, texture.resident);
            texture.uploads++;
            texture.uploaded += uploaded;
            if (evictedAt != null) {
                texture.reuploads++;
                texture.reuploaded += uploaded;
            }
        }
        if (evictedAt != null) {
            reuploads++;
            reuploadedBytes += uploaded;
            entry.quickReload = now - evictedAt <= QUICK_RELOAD_NS;
            if (entry.quickReload) quickReloads++;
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
            if (entry.priority == 0) previewBytes -= entry.bytes;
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
        if (entry.texture != null) {
            entry.texture.entries--;
            entry.texture.resident -= entry.bytes;
        }
        if (entry.priority == 0) previewBytes -= entry.bytes;
    }

    public static void irisPreviewRequest(boolean fromWorld) {
        previewIrisRequests++;
        if (fromWorld) previewWorldHits++;
    }

    public static void crossChunk(int saved) { crossCalls++; crossSaved += saved; }
    public static void rebuilt(long bytes) { rebuilds++; rebuiltBytes += bytes; }

    private static void evict(Entry entry) {
        released(entry.owner);
        EVICTED.put(entry.owner, now);
        if (entry.texture != null) {
            entry.texture.evictions++;
            entry.texture.evicted += entry.bytes;
        }
        evictions++;
        evictedBytes += entry.bytes;
        entry.release.run();
    }

    // Preview captures can switch models every frame. Use the existing access order, keeping
    // current/previous frames pinned even when the selected model alone exceeds its allowance.
    private static void trimPreviews() {
        long limit = GpuMemory.previewLimit();
        if (previewBytes <= limit) return;
        long remaining = previewBytes;
        for (var entry : RESIDENT.values()) {
            if (entry.frame >= frame - 1) break;
            if (entry.priority != 0 || entry.protectedNow != null && entry.protectedNow.getAsBoolean()) continue;
            CANDIDATES.add(entry);
            remaining -= entry.bytes;
            if (remaining <= limit) break;
        }
        try {
            for (var entry : CANDIDATES) if (RESIDENT.containsKey(entry.owner)) evict(entry);
        } finally { CANDIDATES.clear(); }
    }

    private static boolean categoryOverBudget() {
        for (var kind : KINDS) {
            if (kind != Kind.FIXED && BYTES[kind.ordinal()] > LIMITS[kind.ordinal()]) return true;
        }
        return false;
    }

    private static void trim(long budget, long shortfall) {
        boolean emergency = shortfall > 0;
        boolean separate = !emergency && GpuMemory.profile() == ClientConfig.MemoryProfile.CUSTOM;
        if (!emergency && (separate ? !categoryOverBudget() : resident + reserved <= budget)) return;
        long target = emergency ? Math.max(0, resident + reserved - shortfall) : budget;
        long normal = now - (long)(GpuMemory.retention(false) * 1e9);
        long iris = now - (long)(GpuMemory.retention(true) * 1e9);
        for (var entry : RESIDENT.values()) {
            if (entry.release == null || entry.frame >= frame - 1 || entry.protectedNow != null && entry.protectedNow.getAsBoolean()) continue;
            long cutoff = entry.kind == Kind.IRIS || entry.kind == Kind.LIGHT ? iris : normal;
            if (!emergency && entry.nanos > cutoff) continue;
            entry.extraRetention = !emergency && entry.priority != 0 && entry.quickReload
                    && entry.nanos > cutoff - EXTRA_IDLE_NS;
            CANDIDATES.add(entry);
        }
        CANDIDATES.sort(ORDER);
        try {
            // Reclaim borrowed space before touching a category that still fits its own share.
            if (!separate && !emergency) {
                for (var entry : CANDIDATES) {
                    if (resident + reserved <= budget) return;
                    if (entry.extraRetention) break;
                    int slot = entry.kind.ordinal();
                    if ((entry.priority == 0 || BYTES[slot] > LIMITS[slot]) && RESIDENT.containsKey(entry.owner)) evict(entry);
                }
            }
            for (var entry : CANDIDATES) {
                if (!RESIDENT.containsKey(entry.owner)) continue;
                int slot = entry.kind.ordinal();
                long limit = separate ? LIMITS[slot] : target;
                long used = separate ? BYTES[slot] : resident + reserved;
                if (entry.extraRetention) limit = GpuMemory.highBudget(limit);
                if (used <= limit) {
                    if (separate) continue;
                    break;
                }
                evict(entry);
            }
        } finally { CANDIDATES.clear(); }
    }

    public static void endFrame() {
        trimPreviews();
        if (now < nextTrim) return;
        nextTrim = now + 1_000_000_000L;
        long budget = 0;
        for (var kind : KINDS) {
            LIMITS[kind.ordinal()] = GpuMemory.limit(kind);
            budget += LIMITS[kind.ordinal()];
        }
        long shortfall = GpuMemory.sampleShortfall();
        trim(budget, shortfall);
        GpuMemory.updatePressure(now, resident + reserved, budget, shortfall > 0);
        if (now - lastLog < 5_000_000_000L) return;
        if (RenderDiagnostics.enabled() || ClientConfig.LOG_GPU_MEMORY_STATS.getAsBoolean() || ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean()
                || ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean()) {
            LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                    "GPU residency: base={}B/{}B native={}B/{}B pbr={}B/{}B irisBase={}B/{}B irisLight={}B/{}B rail={}B/{}B fixed={}B "
                    + "resident={}B reserved={}B managed={}B budget={}B peakManaged={}B peakReserved={}B peakReplacement={}B "
                    + "previewOnly={}B/{}B peakPreview={}B previewIrisRequests={} previewWorldHits={} "
                    + "entries={} uploads={} upload={}B evictions={} evicted={}B reuploads={} reuploaded={}B reuploadPercent={} "
                    + "quickReloads={} crossChunkCalls={} crossChunkSaved={} rebuiltPages={} rebuilt={}B "
                    + "renderer={} dedicatedMiB={} freeMiB={} source={} selected={} profile={} pressure={} budgetPressure={} lowVram={} reason={} recoveries={} "
                    + "(managed logical bytes, excludes game, shader targets and driver overhead)",
                    BYTES[0], LIMITS[0], BYTES[1], LIMITS[1], BYTES[2], LIMITS[2], BYTES[3], LIMITS[3],
                    BYTES[4], LIMITS[4], BYTES[5], LIMITS[5], BYTES[6], resident, reserved, resident + reserved, budget,
                    peakManaged, peakReserved, peakReplacement, previewBytes, GpuMemory.previewLimit(), peakPreview,
                    previewIrisRequests, previewWorldHits, RESIDENT.size(), uploads, uploadedBytes,
                    evictions, evictedBytes, reuploads, reuploadedBytes, uploadedBytes == 0 ? 0 : 100.0 * reuploadedBytes / uploadedBytes,
                    quickReloads, crossCalls, crossSaved, rebuilds, rebuiltBytes, GpuMemory.renderer, GpuMemory.capacityMiB,
                    GpuMemory.availableMiB, GpuMemory.source, ClientConfig.GPU_MEMORY_PROFILE.get(), GpuMemory.profile(),
                    GpuMemory.pressure(), GpuMemory.budgetPressure, GpuMemory.critical(), GpuMemory.reason, GpuMemory.recoveries);
            TextureGroup.ORIGINAL.report();
            TextureGroup.DERIVED.report();
        }
        lastLog = now;
        TextureGroup.ORIGINAL.resetWindow();
        TextureGroup.DERIVED.resetWindow();
        peakPreview = previewBytes;
        previewIrisRequests = previewWorldHits = 0;
        peakManaged = resident + reserved;
        peakReserved = reserved;
        peakReplacement = replacing;
        uploads = uploadedBytes = evictions = evictedBytes = reuploads = reuploadedBytes = 0;
        quickReloads = crossCalls = crossSaved = rebuilds = rebuiltBytes = 0;
    }
}

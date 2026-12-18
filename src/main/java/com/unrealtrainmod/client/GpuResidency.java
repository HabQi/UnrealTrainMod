/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import com.unrealtrainmod.client.gui.screen.TrainModelScreen;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import org.slf4j.LoggerFactory;

/** All bookkeeping is render-thread only. The cache that owns a resource also destroys it. */
public final class GpuResidency {
    public enum Kind { BASE_TEXTURE, NATIVE_GEOMETRY, PBR, IRIS, LIGHT, TRACK, FIXED }
    public enum EvictionReason { BUDGET, SELECTOR, SELECTOR_RETURN, PREVIEW, LOW_VRAM }
    public record Eviction(long nanos, EvictionReason reason) {
        public boolean quickReload() { return now - nanos <= QUICK_RELOAD_NS; }
    }
    public interface SharedPage {
        int recentDrawSeconds();
    }
    public interface TrackPage {
        long retentionNanos(long defaultNanos);
    }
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
        boolean quickReload;
        Reclaim reclaim;
        int drawSeconds;
        long lastRequestSecond;
        int requestHistory;
        Entry(Object owner, Kind kind, Runnable release, BooleanSupplier protectedNow, TextureGroup texture) {
            this.owner = owner;
            this.kind = kind;
            this.texture = texture;
            this.release = release;
            this.protectedNow = protectedNow;
        }

        boolean exactIris() {
            return kind == Kind.LIGHT || kind == Kind.IRIS && !(owner instanceof SharedPage);
        }

        // Exact ranges and lights have no shared page draw history. Count world hits only.
        void worldHit() {
            if (lastRequestSecond == second && requestHistory != 0) return;
            long gap = second - lastRequestSecond;
            requestHistory = gap >= Integer.SIZE ? 1 : (requestHistory << gap) | 1;
            lastRequestSecond = second;
        }

        void rank(boolean emergency, boolean protectWorld, long cutoff, boolean lowIris) {
            drawSeconds = !emergency && priority != 0 && owner instanceof SharedPage page
                    ? page.recentDrawSeconds() : 1;
            if (lowIris && exactIris()) {
                long age = second - lastRequestSecond;
                // A newly published range has not necessarily had its first cache hit yet.
                if (age < Integer.SIZE) drawSeconds = Math.max(1, Integer.bitCount(requestHistory << age));
            }
            if (priority == 0) reclaim = Reclaim.PREVIEW;
            else if (!emergency && nanos > cutoff - EXTRA_IDLE_NS
                    && (quickReload || protectWorld && drawSeconds > 0)) reclaim = Reclaim.PROTECTED;
            else if (drawSeconds == 0) reclaim = Reclaim.UNDRAWN;
            // Change victim order only. These candidates still count against the normal budget.
            else if (lowIris && nanos <= cutoff - EXTRA_IDLE_NS
                    && !(quickReload && nanos > now - QUICK_RELOAD_NS)) reclaim = Reclaim.COLD;
            else if (lowIris && (exactIris() && drawSeconds >= 2
                    || owner instanceof SharedPage && nanos > now - EXTRA_IDLE_NS)) reclaim = Reclaim.FREQUENT;
            else if (drawSeconds >= FREQUENT_SECONDS) reclaim = Reclaim.FREQUENT;
            else reclaim = Reclaim.NORMAL;
        }
    }
    private enum Reclaim { PREVIEW, UNDRAWN, COLD, NORMAL, FREQUENT, PROTECTED }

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

    private static final LinkedHashMap<Object, Entry> RESIDENT = new LinkedHashMap<>();
    private static final LinkedHashSet<Entry> PREVIEWS = new LinkedHashSet<>();
    private static final long QUICK_RELOAD_NS = 30_000_000_000L;
    private static final long EXTRA_IDLE_NS = 10_000_000_000L;
    private static final long SELECTOR_RETURN_NS = 2_000_000_000L;
    private static final WeakHashMap<Object, Eviction> EVICTED = new WeakHashMap<>();
    private static final ArrayList<Entry> CANDIDATES = new ArrayList<>();
    private static final long[] BYTES = new long[KINDS.length], LIMITS = new long[KINDS.length];
    // Avoid evicting frequently drawn pages just because Iris borrowed another category's space.
    private static final int FREQUENT_SECONDS = 3;
    private static final Comparator<Entry> ORDER = Comparator.comparing((Entry e) -> e.reclaim)
            .thenComparingInt(e -> e.drawSeconds)
            .thenComparingInt(e -> e.reclaim == Reclaim.PROTECTED && e.quickReload ? 1 : 0)
            .thenComparingLong(e -> e.nanos)
            .thenComparingInt(e -> e.priority).thenComparingLong(e -> e.bytes);
    private static long frame, now = System.nanoTime(), lastLog = now, nextTrim, second;
    private static boolean selectorOpen;
    private static long selectorReturnUntil = now;
    private static long budget, previewBytes, peakPreview, previewIrisRequests, previewWorldHits;
    private static long previewEvictions, previewEvictedBytes, thumbnailDeferredFrames;
    private static long selectorWorldEvicted, selectorReturnWorldEvicted;
    private static long resident, reserved, replacing, peakManaged, peakReserved, peakReplacement;
    private static long deferredFrame = -1, deferredFrames, oversizedUploads, waitForOversizeUntil = -1;
    private static long uploads, uploadedBytes, evictions, evictedBytes, reuploads, reuploadedBytes;
    private static long crossCalls, crossSaved, rebuilds, rebuiltBytes, quickReloads;
    private static long irisExactQuickReloadBytes, trimExcessAvoided;

    private GpuResidency() {}

    /** Only gate the first slice. Already allocated storage must be able to finish and publish. */
    public static boolean canStartUpload(long bytes) {
        long limit = GpuMemory.uploadLimit();
        if (bytes > limit) {
            if (reserved == 0) {
                waitForOversizeUntil = -1;
                oversizedUploads++;
                return true;
            }
            // Let existing uploads drain. A cancelled request stops renewing this wait.
            waitForOversizeUntil = frame + 1;
        } else if (frame > waitForOversizeUntil && reserved + bytes <= limit) {
            return true;
        }
        if (deferredFrame != frame) {
            deferredFrame = frame;
            deferredFrames++;
        }
        return false;
    }

    private static void peak() {
        peakPreview = Math.max(peakPreview, previewBytes);
        peakManaged = Math.max(peakManaged, resident + reserved);
        peakReserved = Math.max(peakReserved, reserved);
        peakReplacement = Math.max(peakReplacement, replacing);
    }

    public static void beginFrame() {
        frame++;
        now = System.nanoTime();
        second = now / 1_000_000_000L;
        var client = Minecraft.getInstance();
        boolean open = client.screen instanceof TrainModelScreen;
        if (selectorOpen && !open) selectorReturnUntil = now + SELECTOR_RETURN_NS;
        if (client.level == null) selectorReturnUntil = now;
        selectorOpen = open;
    }

    public static long frameNanos() { return now; }

    /** Read the residency clock without refreshing a published resource's position in the preview LRU. */
    public static long idleNanos(Object owner) { return now - RESIDENT.get(owner).nanos; }

    public static void uploaded(Object owner, Kind kind, long bytes, Runnable release) {
        uploaded(owner, kind, bytes, release, null, kind == Kind.PBR ? 1 : 3);
    }

    /** The owner's release callback unregisters the allocation on both eviction and explicit disposal. */
    public static Eviction uploaded(Object owner, Kind kind, long bytes, Runnable release,
                                    BooleanSupplier protectedNow, int priority) {
        return uploaded(owner, kind, bytes, release, protectedNow, priority, null);
    }

    public static void uploadedTexture(Object owner, TextureGroup texture, long bytes, Runnable release, boolean preview) {
        uploaded(owner, Kind.BASE_TEXTURE, bytes, release, null, preview ? 0 : 3, texture);
    }

    private static Eviction uploaded(Object owner, Kind kind, long bytes, Runnable release,
                                     BooleanSupplier protectedNow, int priority, TextureGroup texture) {
        var entry = RESIDENT.get(owner);
        if (entry == null) {
            entry = new Entry(owner, kind, release, protectedNow, texture);
            RESIDENT.put(owner, entry);
            if (texture != null) texture.entries++;
        } else if (entry.priority == 0) removePreview(entry);
        long added = bytes - entry.bytes;
        BYTES[kind.ordinal()] += added;
        resident += added;
        entry.priority = priority;
        if (priority == 0) {
            PREVIEWS.addLast(entry);
            previewBytes += bytes;
        }
        long uploaded = kind == Kind.PBR ? added : bytes;
        uploadedBytes += uploaded;
        uploads++;
        var eviction = EVICTED.remove(owner);
        if (texture != null) {
            texture.resident += added;
            texture.peak = Math.max(texture.peak, texture.resident);
            texture.uploads++;
            texture.uploaded += uploaded;
            if (eviction != null) {
                texture.reuploads++;
                texture.reuploaded += uploaded;
            }
        }
        if (eviction != null) {
            reuploads++;
            reuploadedBytes += uploaded;
            entry.quickReload = eviction.quickReload();
            if (entry.quickReload) {
                quickReloads++;
                if (entry.exactIris()) irisExactQuickReloadBytes += uploaded;
            }
        }
        entry.bytes = bytes;
        entry.frame = frame;
        entry.nanos = now;
        peak();
        return eviction;
    }

    /** Small item models, moving parts and assembly pages follow their owning resource lifetime. */
    public static void pinned(Object owner, long bytes) {
        uploaded(owner, Kind.FIXED, bytes, null, null, 3);
    }

    public static void used(Object owner) { used(owner, 0); }

    static void used(Object owner, int worldPriority) {
        var entry = RESIDENT.get(owner);
        if (entry == null) return;
        if (worldPriority != 0) {
            if (entry.priority == 0) removePreview(entry);
            entry.priority = worldPriority;
            if (entry.exactIris()) entry.worldHit();
        }
        if (entry.frame == frame) return;
        if (entry.priority == 0) PREVIEWS.addLast(entry);
        entry.frame = frame;
        entry.nanos = now;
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
        if (entry.priority == 0) removePreview(entry);
    }

    private static void removePreview(Entry entry) {
        PREVIEWS.remove(entry);
        previewBytes -= entry.bytes;
    }

    public static void irisPreviewRequest(boolean fromWorld) {
        previewIrisRequests++;
        if (fromWorld) previewWorldHits++;
    }

    public static void crossChunk(int saved) { crossCalls++; crossSaved += saved; }
    public static void rebuilt(long bytes) { rebuilds++; rebuiltBytes += bytes; }

    private static void evict(Entry entry, EvictionReason reason) {
        if (entry.priority == 0) {
            previewEvictions++;
            previewEvictedBytes += entry.bytes;
            if (reason != EvictionReason.LOW_VRAM) reason = EvictionReason.PREVIEW;
        } else if (reason == EvictionReason.SELECTOR) selectorWorldEvicted += entry.bytes;
        else if (reason == EvictionReason.SELECTOR_RETURN) selectorReturnWorldEvicted += entry.bytes;
        EVICTED.put(entry.owner, new Eviction(now, reason));
        if (entry.texture != null) {
            entry.texture.evictions++;
            entry.texture.evicted += entry.bytes;
        }
        evictions++;
        evictedBytes += entry.bytes;
        entry.release.run();
    }

    // Preview captures can switch models every frame. Walk only the preview LRU and keep
    // current/previous frames pinned even when the selected model alone exceeds its allowance.
    private static void trimPreviews() {
        if (PREVIEWS.isEmpty()) return;
        long limit = GpuMemory.previewLimit();
        if (GpuMemory.profile() != ClientConfig.MemoryProfile.CUSTOM) {
            long excess = resident + reserved - budget;
            if (excess > 0) limit = Math.min(limit, Math.max(0, previewBytes - excess));
        }
        if (previewBytes <= limit) return;
        long remaining = previewBytes;
        for (var entry : PREVIEWS) {
            if (entry.frame >= frame - 1) break;
            if (entry.protectedNow != null && entry.protectedNow.getAsBoolean()) continue;
            CANDIDATES.add(entry);
            remaining -= entry.bytes;
            if (remaining <= limit) break;
        }
        try {
            for (var entry : CANDIDATES) if (RESIDENT.containsKey(entry.owner)) evict(entry, EvictionReason.PREVIEW);
        } finally { CANDIDATES.clear(); }
    }

    private static boolean categoryOverBudget() {
        for (var kind : KINDS) {
            if (kind != Kind.FIXED && BYTES[kind.ordinal()] > LIMITS[kind.ordinal()]) return true;
        }
        return false;
    }

    static boolean canStartVehicleThumbnail() {
        boolean over = GpuMemory.profile() == ClientConfig.MemoryProfile.CUSTOM
                ? categoryOverBudget() : resident + reserved > budget;
        if (!over && previewBytes <= GpuMemory.previewLimit() && !ModelUploads.worldPending()) return true;
        thumbnailDeferredFrames++;
        return false;
    }

    // Only the final eviction can overshoot. Stay in the same category and heat band,
    // and never turn a single release into a sweep of smaller allocations.
    private static Entry fitLast(int index, Entry first, long needed) {
        if (first.bytes <= needed + ModelUploads.SLICE_BYTES) return first;
        var best = first;
        for (int i = index + 1; i < CANDIDATES.size(); i++) {
            var other = CANDIDATES.get(i);
            if (other.reclaim != first.reclaim || other.drawSeconds != first.drawSeconds) break;
            if (other.kind != first.kind || other.priority != first.priority || other.quickReload != first.quickReload
                    || other.nanos - first.nanos > EXTRA_IDLE_NS
                    || other.bytes < needed || other.bytes >= best.bytes || !RESIDENT.containsKey(other.owner)) continue;
            best = other;
            if (best.bytes == needed) break;
        }
        trimExcessAvoided += first.bytes - best.bytes;
        return best;
    }

    private static void trim(long shortfall, long retentionLimit) {
        boolean emergency = shortfall > 0;
        boolean separate = !emergency && GpuMemory.profile() == ClientConfig.MemoryProfile.CUSTOM;
        if (!emergency && (separate ? !categoryOverBudget() : resident + reserved <= budget)) return;
        long target = emergency ? Math.max(0, resident + reserved - shortfall) : budget;
        var reason = emergency ? EvictionReason.LOW_VRAM : selectorOpen ? EvictionReason.SELECTOR
                : now < selectorReturnUntil ? EvictionReason.SELECTOR_RETURN : EvictionReason.BUDGET;
        boolean protectWorld = reason == EvictionReason.SELECTOR || reason == EvictionReason.SELECTOR_RETURN;
        boolean lowIris = !emergency && GpuMemory.low()
                && (BYTES[Kind.IRIS.ordinal()] > 0 || BYTES[Kind.LIGHT.ordinal()] > 0);
        long normal = (long)(GpuMemory.retention(false) * 1e9);
        long iris = (long)(GpuMemory.retention(true) * 1e9);
        for (var entry : RESIDENT.values()) {
            if (entry.release == null || entry.frame >= frame - 1 || entry.protectedNow != null && entry.protectedNow.getAsBoolean()) continue;
            long retention = entry.kind == Kind.IRIS || entry.kind == Kind.LIGHT ? iris : normal;
            if (entry.owner instanceof TrackPage page) retention = page.retentionNanos(retention);
            long cutoff = now - retention;
            if (!emergency && entry.priority != 0 && entry.nanos > cutoff) continue;
            entry.rank(emergency, protectWorld, cutoff, lowIris);
            CANDIDATES.add(entry);
        }
        CANDIDATES.sort(ORDER);
        try {
            // Reclaim undrawn pages and cold allocations across categories before
            // asking ordinary borrowers to give space back.
            if (!separate && !emergency) {
                for (int i = 0; i < CANDIDATES.size(); i++) {
                    var entry = CANDIDATES.get(i);
                    if (resident + reserved <= budget) return;
                    if (entry.reclaim == Reclaim.FREQUENT || entry.reclaim == Reclaim.PROTECTED) break;
                    int slot = entry.kind.ordinal();
                    if ((entry.reclaim == Reclaim.UNDRAWN || entry.reclaim == Reclaim.COLD || BYTES[slot] > LIMITS[slot])
                            && RESIDENT.containsKey(entry.owner)) {
                        evict(lowIris ? fitLast(i, entry, resident + reserved - budget) : entry, reason);
                    }
                }
            }
            for (int i = 0; i < CANDIDATES.size(); i++) {
                var entry = CANDIDATES.get(i);
                if (!RESIDENT.containsKey(entry.owner)) continue;
                int slot = entry.kind.ordinal();
                long limit = separate ? LIMITS[slot] : target;
                long used = separate ? BYTES[slot] : resident + reserved;
                if (entry.reclaim == Reclaim.PROTECTED) limit = separate ? GpuMemory.highBudget(limit) : retentionLimit;
                if (used <= limit) {
                    if (separate) continue;
                    break;
                }
                evict(lowIris ? fitLast(i, entry, used - limit) : entry, reason);
            }
        } finally { CANDIDATES.clear(); }
    }

    public static boolean loggingEnabled() {
        return RenderDiagnostics.enabled() || ClientConfig.LOG_GPU_MEMORY_STATS.getAsBoolean()
                || ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean() || ClientConfig.LOG_TRACK_RENDER_STATS.getAsBoolean();
    }

    public static void endFrame() {
        if (now < nextTrim) {
            trimPreviews();
            return;
        }
        nextTrim = now + 1_000_000_000L;
        long shortfall = GpuMemory.sampleBudget(resident + reserved);
        budget = 0;
        for (var kind : KINDS) {
            LIMITS[kind.ordinal()] = GpuMemory.limit(kind);
            budget += LIMITS[kind.ordinal()];
        }
        long retentionLimit = GpuMemory.retentionLimit(budget);
        // The emergency pass already takes idle previews first. Don't reclaim their bytes twice.
        if (shortfall == 0) trimPreviews();
        trim(shortfall, retentionLimit);
        GpuMemory.updatePressure(now, resident + reserved, budget, shortfall > 0);
        if (now - lastLog < 5_000_000_000L) return;
        if (loggingEnabled()) {
            LoggerFactory.getLogger("UnrealTrainMod/GPU").info(
                    "GPU residency: base={}B/{}B native={}B/{}B pbr={}B/{}B irisBase={}B/{}B irisLight={}B/{}B rail={}B/{}B fixed={}B "
                    + "resident={}B reserved={}B managed={}B budget={}B peakManaged={}B peakReserved={}B peakReplacement={}B "
                    + "baseBudget={}B profileFreeMiB={} targetFreeMiB={} retentionLimit={}B "
                    + "previewOnly={}B/{}B peakPreview={}B previewIrisRequests={} previewWorldHits={} "
                    + "previewEvictions={} previewEvicted={}B thumbnailDeferredFrames={} "
                    + "selectorWorldEvicted={}B selectorReturnWorldEvicted={}B "
                    + "entries={} uploads={} upload={}B evictions={} evicted={}B reuploads={} reuploaded={}B reuploadPercent={} "
                    + "quickReloads={} irisExactQuickReloadBytes={}B trimExcessAvoided={}B "
                    + "crossChunkCalls={} crossChunkSaved={} rebuiltPages={} rebuilt={}B "
                    + "uploadLimit={}B deferredFrames={} oversizedUploads={} "
                    + "renderer={} dedicatedMiB={} freeMiB={} source={} selected={} profile={} pressure={} budgetPressure={} lowVram={} reason={} recoveries={} "
                    + "(managed logical bytes, excludes game, shader targets and driver overhead)",
                    BYTES[0], LIMITS[0], BYTES[1], LIMITS[1], BYTES[2], LIMITS[2], BYTES[3], LIMITS[3],
                    BYTES[4], LIMITS[4], BYTES[5], LIMITS[5], BYTES[6], resident, reserved, resident + reserved, budget,
                    peakManaged, peakReserved, peakReplacement, budget - GpuMemory.budgetAdjustment,
                    GpuMemory.profileFreeMiB, GpuMemory.targetFreeMiB,
                    GpuMemory.profile() == ClientConfig.MemoryProfile.CUSTOM ? -1 : retentionLimit,
                    previewBytes, GpuMemory.previewLimit(), peakPreview,
                    previewIrisRequests, previewWorldHits, previewEvictions, previewEvictedBytes, thumbnailDeferredFrames,
                    selectorWorldEvicted, selectorReturnWorldEvicted, RESIDENT.size(), uploads, uploadedBytes,
                    evictions, evictedBytes, reuploads, reuploadedBytes, uploadedBytes == 0 ? 0 : 100.0 * reuploadedBytes / uploadedBytes,
                    quickReloads, irisExactQuickReloadBytes, trimExcessAvoided,
                    crossCalls, crossSaved, rebuilds, rebuiltBytes,
                    GpuMemory.uploadLimit(), deferredFrames, oversizedUploads, GpuMemory.renderer, GpuMemory.capacityMiB,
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
        previewEvictions = previewEvictedBytes = thumbnailDeferredFrames = 0;
        selectorWorldEvicted = selectorReturnWorldEvicted = 0;
        peakManaged = resident + reserved;
        peakReserved = reserved;
        peakReplacement = replacing;
        uploads = uploadedBytes = evictions = evictedBytes = reuploads = reuploadedBytes = 0;
        quickReloads = crossCalls = crossSaved = rebuilds = rebuiltBytes = 0;
        irisExactQuickReloadBytes = trimExcessAvoided = 0;
        deferredFrames = oversizedUploads = 0;
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.UnrealTrainMod;
import com.unrealtrainmod.track.assembly.TrackAssemblyType;
import com.unrealtrainmod.network.TrackSyncEvent;
import com.unrealtrainmod.network.payload.TrackChunkPayload;
import com.unrealtrainmod.network.payload.TrackChunkUnloadPayload;
import com.unrealtrainmod.network.payload.TrackSegmentRemovePayload;
import com.unrealtrainmod.registry.ModDataComponents;
import com.unrealtrainmod.track.TrackSegmentData;
import com.unrealtrainmod.track.geometry.TrackGeometry;
import com.unrealtrainmod.track.geometry.TrackProjection;
import com.unrealtrainmod.track.geometry.TrackVector;
import com.unrealtrainmod.track.assembly.TrackAssemblyInstance;
import com.unrealtrainmod.track.block.TrackBlockVolume;
import com.unrealtrainmod.track.assembly.TrackAssemblyDefinition;
import com.unrealtrainmod.track.assembly.SwitchPosition;
import com.unrealtrainmod.compat.rtm.script.RailScriptRuntime;
import com.unrealtrainmod.compat.rtm.script.RailTurnoutView;
import com.unrealtrainmod.compat.rtm.script.RailStaticSnapshot;
import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.network.payload.TrackAssemblyPayload;
import com.unrealtrainmod.network.payload.TrackAssemblyStatePayload;
import com.unrealtrainmod.network.payload.TrackAssemblyRemovePayload;
import java.util.Collections;
import java.util.ArrayList;
import org.joml.Matrix4f;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.event.level.LevelEvent;

/** Client-thread cache. Geometry is shared by UUID; each owning chunk keeps its own meshes. */
public final class ClientTrackCache implements ResourceManagerReloadListener, AutoCloseable {
    public static final ClientTrackCache INSTANCE = new ClientTrackCache();
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ClientTrackCache.class);
    final Map<UUID, Entry> entries = new LinkedHashMap<>();
    final Map<Long, Set<UUID>> chunks = new LinkedHashMap<>();
    final Map<UUID, AssemblyEntry> assemblies = new LinkedHashMap<>();
    private final Map<UUID, TrackAssemblyStatePayload> states = new HashMap<>();
    private final Set<UUID> deletedAssemblies = new HashSet<>();
    /** Failed script variants awaiting a static rebuild; identity keeps reloaded variants apart. */
    private final Set<ClientRailModelManager.Model> scriptFailures =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private ClientLevel world;
    private long railRevision;
    private long ticks;
    private double displayTime;

    double time(float partial) {
        var mc = Minecraft.getInstance();
        if (!mc.isPaused() && world.tickRateManager().runsNormally()) displayTime = ticks - 1 + partial;
        return displayTime;
    }

    public void onTick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (world == null || mc.level != world || mc.isPaused() || !world.tickRateManager().runsNormally()) return;
        ticks++;
        for (var entry : assemblies.values()) {
            if (ClientConfig.TURNOUT_ANIMATION_DURATION_SECONDS.get() == 0) entry.animations.values().forEach(TurnoutAnimation::finish);
            if (entry.prepared()) entry.script.captureDynamic(ticks);
        }
    }

    void collectStats(TrackRenderStats stats, double time) {
        var script = RailScriptRuntime.drainMetrics();
        if (stats != null) {
            int moving = 0;
            for (var entry : assemblies.values()) if (entry.moving(time)) moving++;
            stats.animation(moving, script.calls(), script.nanos());
        }
    }

    private ClientTrackCache() {}

    private record RailPick(UUID segmentId, String modelId, TrackGeometry geometry, double distanceSquared) {
        private static RailPick nearer(RailPick current, UUID id, String model, TrackGeometry geometry,
                                       BlockPos pos, TrackVector point) {
            double at = TrackProjection.closestDistance(geometry, point);
            double distance = TrackProjection.squaredDistance(geometry.sample(at).position(), point);
            if (current != null && (distance > current.distanceSquared
                    || distance == current.distanceSquared && id.compareTo(current.segmentId) >= 0)) return current;
            return TrackBlockVolume.create(geometry).containsKey(pos) ? new RailPick(id, model, geometry, distance) : current;
        }
    }

    public ItemStack pickRail(LevelReader level, BlockHitResult hit) {
        if (level != world) return ItemStack.EMPTY;
        var location = hit.getLocation();
        var best = railAt(hit.getBlockPos(), new TrackVector(location.x, location.y, location.z));
        if (best == null) return ItemStack.EMPTY;
        var stack = new ItemStack(UnrealTrainMod.RAIL_PLACER.get());
        var modelId = best.modelId() == null ? null : ResourceLocation.tryParse(best.modelId());
        if (modelId != null) stack.set(ModDataComponents.SELECTED_RAIL_MODEL.get(), modelId);
        return stack;
    }

    public long railRevision() { return railRevision; }

    /** RTM searches the specified column down to the lower limit, including the starting cell. */
    public TrackGeometry railBelow(BlockPos start, int minimumY) {
        if (world == null) return null;
        var chunk = world.getChunkSource().getChunkNow(start.getX() >> 4, start.getZ() >> 4);
        if (chunk == null) return null;
        int bottom = Math.max(world.getMinBuildHeight(), Math.min(start.getY(), minimumY));
        var pos = new BlockPos.MutableBlockPos();
        for (int y = Math.min(start.getY(), world.getMaxBuildHeight() - 1); y >= bottom; y--) {
            pos.set(start.getX(), y, start.getZ());
            if (!chunk.getBlockState(pos).is(UnrealTrainMod.TRACK_BLOCK.get())) continue;
            var best = railAt(pos, new TrackVector(pos.getX() + .5, y + .5, pos.getZ() + .5));
            if (best != null) return best.geometry();
        }
        return null;
    }

    private RailPick railAt(BlockPos pos, TrackVector point) {
        long chunk = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        RailPick best = null;
        // A track cell on the chunk border can belong to a centerline in the next chunk.
        var nearby = new HashSet<UUID>();
        for (int x = (pos.getX() - 1) >> 4; x <= (pos.getX() + 1) >> 4; x++) {
            for (int z = (pos.getZ() - 1) >> 4; z <= (pos.getZ() + 1) >> 4; z++) {
                nearby.addAll(chunks.getOrDefault(ChunkPos.asLong(x, z), Set.of()));
            }
        }
        for (var id : nearby) {
            var entry = entries.get(id);
            best = RailPick.nearer(best, id, entry.data.modelId(), entry.geometry, pos, point);
        }
        for (var entry : assemblies.values()) {
            if (!entry.chunks.contains(chunk)) continue;
            var assembly = entry.data;
            for (var path : assembly.paths().entrySet()) {
                var parts = assembly.geometry().paths().get(path.getKey());
                for (int i = 0; i < parts.size(); i++) {
                    best = RailPick.nearer(best, path.getValue().steps().get(i).segmentId(),
                            assembly.modelId(), parts.get(i), pos, point);
                }
            }
        }
        return best;
    }

    public void onSync(TrackSyncEvent event) {
        railRevision++;
        if (event.payload() instanceof TrackAssemblyPayload payload && accepts(payload.dimension())) {
            var data = payload.assembly();
            if (deletedAssemblies.contains(data.id())) return;
            var latest = states.get(data.id());
            if (latest != null && latest.revision() > data.revision()) data = state(data, latest);
            var entry = assemblies.get(data.id());
            if (entry == null) { entry = new AssemblyEntry(data); assemblies.put(data.id(), entry); }
            else if (data.revision() > entry.data.revision()) entry.setState(data);
            entry.chunks.add(ChunkPos.asLong(payload.chunkX(), payload.chunkZ()));
            states.put(data.id(), new TrackAssemblyStatePayload(payload.dimension(), data.id(), entry.data.state(), entry.data.revision()));
        } else if (event.payload() instanceof TrackAssemblyStatePayload payload && accepts(payload.dimension())) {
            if (deletedAssemblies.contains(payload.id())) return;
            var latest = states.get(payload.id());
            if (latest != null && latest.revision() >= payload.revision()) return;
            states.put(payload.id(), payload);
            var entry = assemblies.get(payload.id());
            if (entry != null) entry.setState(state(entry.data, payload));
        } else if (event.payload() instanceof TrackAssemblyRemovePayload payload && accepts(payload.dimension())) {
            deletedAssemblies.add(payload.id()); states.remove(payload.id());
            var entry = assemblies.remove(payload.id());
            if (entry != null) entry.close();
        } else if (event.payload() instanceof TrackChunkPayload payload && accepts(payload.dimension())) {
            long chunk = ChunkPos.asLong(payload.chunkX(), payload.chunkZ());
            if (payload.reset()) removeChunk(chunk);
            if (payload.segments().isEmpty()) return;
            Set<UUID> members = chunks.computeIfAbsent(chunk, ignored -> new LinkedHashSet<>());
            for (TrackSegmentData data : payload.segments()) {
                Entry entry = entries.get(data.id());
                if (entry == null) {
                    entry = new Entry(data);
                    entries.put(data.id(), entry);
                } else if (!entry.data.equals(data)) {
                    entry.replace(data);
                }
                members.add(data.id());
                entry.chunks.add(chunk);
            }
        } else if (event.payload() instanceof TrackChunkUnloadPayload payload && accepts(payload.dimension())) {
            removeChunk(ChunkPos.asLong(payload.chunkX(), payload.chunkZ()));
        } else if (event.payload() instanceof TrackSegmentRemovePayload payload && accepts(payload.dimension())) {
            removeSegment(payload.segmentId());
        }
    }

    private boolean accepts(ResourceLocation dimension) {
        ClientLevel current = Minecraft.getInstance().level;
        if (current == null || !current.dimension().location().equals(dimension)) return false;
        if (world != current) setWorld(current);
        return true;
    }

    private void removeChunk(long chunk) {
        var iterator = assemblies.values().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!entry.chunks.remove(chunk)) continue;
            closeMeshes(entry.meshes.remove(chunk));
            closeMeshes(entry.tongues.remove(chunk));
            entry.lod.removeChunk(chunk);
            if (entry.script != null) {
                var mesh = entry.script.meshes.remove(chunk);
                if (mesh != null) mesh.close();
                var reduced = entry.script.reducedMeshes.remove(chunk);
                if (reduced != null) reduced.close();
                if (entry.script.parts != null) entry.script.parts.removeChunk(chunk);
            }
            if (entry.nativeState != null) entry.nativeState.removeChunk(chunk);
            if (entry.crossoverState != null) entry.crossoverState.removeChunk(chunk);
            if (entry.doubleSlipState != null) entry.doubleSlipState.removeChunk(chunk);

            if (entry.chunks.isEmpty()) { entry.close(); iterator.remove(); }
        }
        Set<UUID> members = chunks.remove(chunk);
        if (members == null) return;
        for (UUID id : members) {
            Entry entry = entries.get(id);
            entry.chunks.remove(chunk);
            var variants = entry.variants.remove(chunk);
            if (variants != null) variants.releaseGpu();
            var retired = entry.retired.remove(chunk); if (retired != null) retired.close();
            if (entry.chunks.isEmpty()) {
                entry.close();
                entries.remove(id);
            }
        }
    }

    private void removeSegment(UUID id) {
        Entry entry = entries.remove(id);
        if (entry == null) return;
        for (long chunk : entry.chunks) {
            Set<UUID> members = chunks.get(chunk);
            members.remove(id);
            if (members.isEmpty()) chunks.remove(chunk);
        }
        entry.close();
    }

    public void onLevelLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ClientLevel level) setWorld(level);
    }

    public void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() == world) close();
    }

    public void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        close();
    }

    // Same-dimension player clones keep the ClientLevel and its chunk cache; do not clear on Clone.
    private void setWorld(ClientLevel level) {
        close();
        world = level;
    }

    ClientLevel world() { return world; }

    @Override
    public void onResourceManagerReload(ResourceManager manager) {
        invalidateMeshes();
    }

    /** Backend switches retain CPU geometry, scripts and animation timelines. */
    public void invalidateGpuBuffers() {
        for (var entry : entries.values()) {
            entry.variants.values().forEach(OrdinaryChunk::releaseGpu);
            entry.retired.values().forEach(TrackRenderMesh::close);
        }
        for (var entry : assemblies.values()) {
            entry.meshes.values().forEach(group -> group.forEach(TrackRenderMesh::close));
            entry.tongues.values().forEach(group -> group.forEach(TrackRenderMesh::close));
            entry.lod.releaseGpu();
            if (entry.nativeState != null) entry.nativeState.invalidateGpu();
            if (entry.crossoverState != null) entry.crossoverState.invalidateGpu();
            if (entry.doubleSlipState != null) entry.doubleSlipState.invalidateGpu();
            if (entry.loading != null) for (var group : entry.meshes.values()) for (var mesh : group)
                NativeTurnoutLoading.associate(mesh, entry.loading);
            if (entry.script != null) {
                entry.script.meshes.values().forEach(TrackRenderMesh::close);
                entry.script.reducedMeshes.values().forEach(TrackRenderMesh::close);
                if (entry.script.parts != null) entry.script.parts.invalidateInstances();
            }
        }
        TrackStaticBuffers.WORLD.close();
        ClientRailModelManager.INSTANCE.releaseSharedParts();
        TrackWorldRenderer.releaseDrawQueue();
    }

    public void invalidateMeshes() {
        for (Entry entry : entries.values()) entry.close();
        for (var entry : assemblies.values()) entry.close();
        scriptFailures.clear();
        TrackWorldRenderer.releaseDrawQueue();
    }

    /** Marks every mesh built from this prepared model for a static rebuild after its script failed. */
    public void invalidateScriptedModel(ClientRailModelManager.Model model) {
        if (model != null) scriptFailures.add(model);
    }

    /**
     * Closes affected meshes between frames, never while a cache map is being iterated. The next build sees the
     * failed runtime and uses the full static geometry.
     */
    public void flushScriptFailures() {
        if (scriptFailures.isEmpty()) return;
        for (Entry entry : entries.values()) {
            if (scriptFailures.contains(ClientRailModelManager.INSTANCE.model(entry.data.modelId()))) entry.close();
        }
        for (var entry : assemblies.values()) {
            // Ordinary turnout scripts own globals independently of normal rail filtering.
            if (entry.rendersModel() && entry.script == null
                    && scriptFailures.contains(ClientRailModelManager.INSTANCE.model(entry.data.modelId()))) entry.close();
        }
        scriptFailures.clear();
    }

    @Override
    public void close() {
        railRevision++;
        for (Entry entry : entries.values()) entry.close();
        for (var entry : assemblies.values()) entry.close();
        NativeTurnoutModels.clearDerivedSources();
        assemblies.clear(); states.clear(); deletedAssemblies.clear();
        scriptFailures.clear();
        entries.clear();
        chunks.clear();
        TrackStaticBuffers.WORLD.close();
        ClientRailModelManager.INSTANCE.releaseSharedParts();
        TrackWorldRenderer.releaseDrawQueue();
        world = null;
        ticks = 0; displayTime = -1;
        // The statistics window keys on the level object; release it with the cache.
        TrackRenderStats.reset();
        NativeTurnoutLoading.clear();
        RailScriptRuntime.drainMetrics();
    }

    private static TrackAssemblyInstance state(TrackAssemblyInstance value, TrackAssemblyStatePayload state) {
        return value.withState(state.state(), state.revision());
    }

    private static void closeMeshes(List<TrackRenderMesh> meshes) {
        if (meshes == null) return;
        for (var mesh : meshes) mesh.close();
    }

    static final class AssemblyEntry implements AutoCloseable {
        com.unrealtrainmod.client.ModelPreparation.Ticket<TrackPreparation.Result> preparation;
        long visibilityFrame = -1;
        boolean visible;
        int generation;
        TrackAssemblyInstance data;
        final List<TrackGeometry> geometries;
        final Set<Long> chunks = new LinkedHashSet<>();
        final Map<Long, List<TrackRenderMesh>> meshes = new HashMap<>();
        final Map<Long, List<TrackRenderMesh>> tongues = new HashMap<>();
        final AssemblyLod lod = new AssemblyLod();
        final Map<String, TurnoutAnimation> animations = new LinkedHashMap<>();
        final TurnoutEntry script;
        NativeTurnoutRenderState nativeState;
        NativeDiamondRenderState diamondState;
        NativeCrossoverRenderState crossoverState;
        NativeDoubleSlipRenderState doubleSlipState;
        NativeTurnoutLoading.Trace loading;
        boolean nativeFailed;
        boolean scriptFailed, scriptActive, scriptActivating, missingReported;
        long scriptPrepareFrame = -1;

        AssemblyEntry(TrackAssemblyInstance data) {
            this.data = data;
            data.state().controls().forEach((control, position) -> animations.put(control,
                    new TurnoutAnimation(position == SwitchPosition.REVERSE ? 1 : 0)));
            var view = rendersModel() && !com.unrealtrainmod.track.model.NativeTurnoutCatalog.contains(data.modelId())
                    ? RailTurnoutView.of(data) : null;
            script = view == null ? null : new TurnoutEntry(this, view);
            var segments = new LinkedHashMap<UUID, TrackGeometry>();
            for (var entry : data.paths().entrySet()) {
                var parts = data.geometry().paths().get(entry.getKey());
                var steps = entry.getValue().steps();
                for (int i = 0; i < steps.size(); i++) {
                    var step = steps.get(i);
                    var part = parts.get(i);
                    segments.putIfAbsent(step.segmentId(), step.fromStart() ? part : part.reversed());
                }
            }
            geometries = List.copyOf(segments.values());
        }

        // Retired native styles and RTM complex structures keep their saved data without a model renderer.
        boolean rendersModel() {
            String id = data.modelId();
            if (com.unrealtrainmod.track.model.NativeTurnoutCatalog.contains(id)) return true;
            return id != null && !id.startsWith("unrealtrainmod:native_turnout/")
                    && (data.definition().type() == TrackAssemblyType.SIMPLE_TURNOUT
                        || !id.startsWith("unrealtrainmod:rtm/rail/"));
        }

        boolean customGeometry() {
            return data.definition() == TrackAssemblyDefinition.CUSTOM
                    && !com.unrealtrainmod.track.model.NativeTurnoutCatalog.contains(data.modelId());
        }

        AABB broadBounds() {
            if (crossoverState != null) return crossoverState.layout.bounds();
            if (diamondState != null) return diamondState.layout.bounds();
            var model = ClientRailModelManager.INSTANCE.model(data.modelId());
            return model == null ? data.bounds() : data.bounds().inflate(model.padding() * model.scaleForGauge(data.gauge()));
        }

        void setState(TrackAssemblyInstance data) {
            if (script != null) script.setState(data);
            animations.forEach((control, animation) -> animation.target(
                    data.state().controls().get(control) == SwitchPosition.REVERSE ? 1 : 0,
                    INSTANCE.displayTime, ClientConfig.TURNOUT_ANIMATION_DURATION_SECONDS.get()));
            this.data = data;
        }

        boolean moving(double time) {
            return rendersModel() && (nativeState != null || crossoverState != null || doubleSlipState != null
                    || scriptActive || data.definition() == TrackAssemblyDefinition.CUSTOM)
                    && animations.values().stream().anyMatch(animation -> animation.moving(time));
        }

        boolean prepared() { return script != null && script.prepared(); }

        void activateScripts() {
            lod.close();
            clearFallback();
            scriptActive = true;
        }

        void failScripts(TurnoutEntry turnout, String phase, Throwable failure) {
            if (scriptFailed) return;
            LOGGER.warn("Turnout {}/{} failed at {}; using complete assembly fallback appearance: {}",
                    data.id(), turnout.view.control(), phase, failure == null ? "script capture failed" : failure.getMessage());
            if (failure != null) LOGGER.debug("Turnout view failure", failure);
            scriptFailed = true;
            if (scriptActive) lod.close();
            scriptActive = false;
            script.close();
        }

        private void clearFallback() {
            meshes.values().forEach(ClientTrackCache::closeMeshes);
            tongues.values().forEach(ClientTrackCache::closeMeshes);
            meshes.clear(); tongues.clear();
        }

        @Override public void close() {
            generation++;
            if (preparation != null) { preparation.close(); preparation = null; }
            visibilityFrame = -1; visible = false;
            lod.close(); clearFallback();
            diamondState = null;
            if (crossoverState != null) { crossoverState.close(); crossoverState = null; }
            if (doubleSlipState != null) { doubleSlipState.close(); doubleSlipState = null; }
            if (nativeState != null) { nativeState.close(); nativeState = null; }
            if (loading != null) { loading.close(); loading = null; }
            nativeFailed = false;
            if (script != null) script.close();
            scriptFailed = scriptActive = scriptActivating = missingReported = false;
            scriptPrepareFrame = -1;
        }

        void failDiamond(IllegalArgumentException failure) {
            LOGGER.warn("Native diamond {} uses simplified fallback: {}", data.id(), failure.getMessage());
            lod.close(); clearFallback(); diamondState = null; nativeFailed = true;
        }
    }

    /** A single ordinary-turnout script; the parent owns its control timeline and chunk lifetime. */
    static final class TurnoutEntry implements AutoCloseable {
        com.unrealtrainmod.client.ModelPreparation.Ticket<Map<Long, TrackPreparation.ScriptedTurnoutMesh>> preparation;
        final AssemblyEntry owner;
        final RailTurnoutView view;
        final Set<Long> chunks;
        final Map<Long, TrackStaticMesh> meshes = new HashMap<>();
        final Map<Long, TrackStaticMesh> reducedMeshes = new HashMap<>();
        final TurnoutAnimation animation;
        RailStaticSnapshot staticSnapshot;
        TrackPartSnapshot previousSnapshot, currentSnapshot;
        double previousSnapshotTime, currentSnapshotTime;
        long captureTick = Long.MIN_VALUE;
        float capturedMovement = Float.NaN;
        RailPartRenderer parts;
        RailScriptRuntime assemblyScript;
        boolean scriptAttempted;

        TurnoutEntry(AssemblyEntry owner, RailTurnoutView view) {
            this.owner = owner; this.view = view; chunks = owner.chunks;
            animation = owner.animations.get(view.control());
        }

        private float position(TrackAssemblyInstance data) {
            return data.state().controls().get(view.control()) == SwitchPosition.REVERSE ? 1 : 0;
        }

        boolean prepared() { return staticSnapshot != null && currentSnapshot != null && parts != null; }

        void setState(TrackAssemblyInstance data) {
            float target = position(data);
            double time = INSTANCE.displayTime;
            if (target != position(owner.data) && currentSnapshot != null) {
                float fraction = snapshotFraction(time);
                var previous = currentSnapshot.matches(previousSnapshot) ? previousSnapshot : null;
                var rebased = new ArrayList<TrackPartSnapshot.Part>();
                for (int i = 0; i < currentSnapshot.parts().size(); i++) {
                    rebased.add(new TrackPartSnapshot.Part(currentSnapshot.parts().get(i).source(),
                            currentSnapshot.interpolate(previous, i, fraction, new Matrix4f())));
                }
                previousSnapshot = currentSnapshot = new TrackPartSnapshot(rebased);
                previousSnapshotTime = currentSnapshotTime = time;
            }
        }

        float snapshotFraction(double time) {
            if (currentSnapshotTime <= previousSnapshotTime) return 1;
            return (float)Math.clamp((time - previousSnapshotTime) / (currentSnapshotTime - previousSnapshotTime), 0, 1);
        }

        void captureDynamic(double time) {
            if (!scriptAttempted || assemblyScript == null || owner.scriptFailed || captureTick == INSTANCE.ticks) return;
            float movement = animation.position(time);
            if (currentSnapshot != null && movement == capturedMovement) return;
            captureTick = INSTANCE.ticks;
            var model = ClientRailModelManager.INSTANCE.model(owner.data.modelId());
            var snapshot = assemblyScript.captureAssemblyDynamic(movement, model.scaleForGauge(owner.data.gauge()));
            if (snapshot == null) { owner.failScripts(this, "dynamic capture", null); return; }
            previousSnapshot = currentSnapshot;
            previousSnapshotTime = currentSnapshotTime;
            currentSnapshot = snapshot;
            currentSnapshotTime = time;
            capturedMovement = movement;
            if (animation.instant() || previousSnapshot == null || !snapshot.matches(previousSnapshot)) {
                previousSnapshot = snapshot;
                previousSnapshotTime = time;
            }
        }

        @Override public void close() {
            if (preparation != null) { preparation.close(); preparation = null; }
            meshes.values().forEach(TrackRenderMesh::close);
            meshes.clear();
            reducedMeshes.values().forEach(TrackRenderMesh::close);
            reducedMeshes.clear();
            staticSnapshot = null;
            previousSnapshot = currentSnapshot = null;
            captureTick = Long.MIN_VALUE;
            capturedMovement = Float.NaN;
            if (parts != null) { parts.close(); parts = null; }
            if (assemblyScript != null) assemblyScript.close();
            assemblyScript = null;
            scriptAttempted = false;
        }
    }

    static final class OrdinaryChunk {
        static final long COMPARISON_UNBUILT = -1;
        static final long COMPARISON_FAILED = -2;
        TrackStaticMesh full, reduced, active;
        boolean preferReduced, fullFailed, reducedFailed;
        private long fullComparison = COMPARISON_UNBUILT, reducedComparison = COMPARISON_UNBUILT;
        double lodDistanceSquared;
        long frame = -1;

        TrackStaticMesh mesh(boolean reduced) { return reduced ? this.reduced : full; }

        void publish(boolean reduced, TrackStaticMesh mesh) {
            if (reduced) this.reduced = mesh;
            else full = mesh;
        }

        boolean failed(boolean reduced) { return reduced ? reducedFailed : fullFailed; }

        long comparisonTriangles(boolean reduced) { return reduced ? reducedComparison : fullComparison; }

        void comparisonTriangles(boolean reduced, long triangles) {
            if (reduced) reducedComparison = triangles;
            else fullComparison = triangles;
        }

        void fail(boolean reduced) {
            if (reduced) reducedFailed = true;
            else fullFailed = true;
        }

        void releaseGpu() {
            if (full != null) full.close();
            if (reduced != null) reduced.close();
            frame = -1;
        }

        TrackStaticMesh detachActive() {
            if (active == full) full = null;
            if (active == reduced) reduced = null;
            var previous = active;
            active = null;
            return previous;
        }
    }

    static final class Entry implements AutoCloseable {
        com.unrealtrainmod.client.ModelPreparation.Ticket<List<TrackPreparation.OrdinaryMesh>> preparation;
        TrackSegmentData data;
        TrackGeometry geometry;
        final Set<Long> chunks = new HashSet<>();
        final Map<Long, OrdinaryChunk> variants = new HashMap<>();
        final Map<Long, TrackStaticMesh> retired = new HashMap<>();
        RailStaticSnapshot staticSnapshot;
        boolean missingReported;

        private Entry(TrackSegmentData data) {
            this.data = data;
            geometry = data.createGeometry();
        }

        private void replace(TrackSegmentData data) {
            TrackGeometry updated = data.createGeometry();
            var previous = new HashMap<>(retired);
            for (var value : variants.entrySet()) {
                var active = value.getValue().detachActive();
                if (active == null) continue;
                var older = previous.put(value.getKey(), active);
                if (older != null) older.close();
            }
            retired.clear();
            close();
            retired.putAll(previous);
            this.data = data;
            geometry = updated;
            missingReported = false;
        }

        AABB broadBounds(int chunkX, int chunkZ, ClientRailModelManager.Model model) {
            double padding = (data.gauge() + 0.9) / 2 + 0.4;
            if (model != null) padding = Math.max(padding, model.padding() * model.scaleForGauge(data.gauge()));
            double x = (double)chunkX * 16, z = (double)chunkZ * 16;
            double verticalPadding = model == null ? 0.4 : Math.max(0.4, padding);
            double minY = Math.min(data.start().y(), data.end().y());
            double maxY = Math.max(data.start().y(), data.end().y());
            for (var control : data.verticalControls()) {
                minY = Math.min(minY, control.z());
                maxY = Math.max(maxY, control.z());
            }
            return new AABB(x - padding, minY - verticalPadding, z - padding,
                    x + 16 + padding, maxY + verticalPadding, z + 16 + padding);
        }

        @Override
        public void close() {
            if (preparation != null) { preparation.close(); preparation = null; }
            variants.values().forEach(OrdinaryChunk::releaseGpu);
            retired.values().forEach(TrackRenderMesh::close); retired.clear();
            variants.clear();
            staticSnapshot = null;
        }
    }
}

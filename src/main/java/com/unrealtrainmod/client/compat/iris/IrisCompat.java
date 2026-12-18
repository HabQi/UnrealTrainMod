/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.renderer.hiz.HiZDepth;
import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;

import com.unrealtrainmod.client.GpuMemory;
import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.renderer.TrainModelRenderer;
import com.unrealtrainmod.client.renderer.VehicleFlareRenderer;
import com.unrealtrainmod.client.texture.MaterialTexture;
import com.unrealtrainmod.client.track.ClientTrackCache;
import com.unrealtrainmod.client.track.TrackWorldRenderer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexBuffer;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.MultiBufferSource;
import java.util.IdentityHashMap;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.slf4j.LoggerFactory;

/** The optional Iris boundary. No Iris classes are linked when the mod is absent. */
public final class IrisCompat {
    private static MethodHandle inUse, shadowPass, modelView, projection, frustum;
    private static MethodHandle wrapEntity, handActive, originalBuffer;
    private static VarHandle previewShaderBypass, extendedVertexFormat;
    private static Class<?> bufferWrapper;
    private static final IdentityHashMap<RenderType, RenderType> ENTITY_TYPES = new IdentityHashMap<>();
    private static final MethodHandle[] getIdentity = new MethodHandle[3], setIdentity = new MethodHandle[3];
    private static boolean initialized, active, pipelineResetPending;
    private static VertexFormat entityFormat;

    private IrisCompat() {}

    private static void initialize() {
        initialized = true;
        if (!ModList.get().isLoaded("iris")) return;
        try {
            var lookup = MethodHandles.publicLookup();
            var apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            var api = apiClass.getMethod("getInstance").invoke(null);
            var renderer = Class.forName("net.irisshaders.iris.shadows.ShadowRenderer");
            entityFormat = (VertexFormat)Class.forName("net.irisshaders.iris.vertices.IrisVertexFormats").getField("ENTITY").get(null);
            inUse = lookup.unreflect(apiClass.getMethod("isShaderPackInUse")).bindTo(api);
            shadowPass = lookup.unreflect(apiClass.getMethod("isRenderingShadowPass")).bindTo(api);
            modelView = lookup.unreflectGetter(renderer.getField("MODELVIEW"));
            projection = lookup.unreflectGetter(renderer.getField("PROJECTION"));
            frustum = lookup.unreflectGetter(renderer.getField("FRUSTUM"));
            var capturedClass = Class.forName("net.irisshaders.iris.uniforms.CapturedRenderingState");
            var captured = capturedClass.getField("INSTANCE").get(null);
            String[] getters = {"getCurrentRenderedEntity", "getCurrentRenderedBlockEntity", "getCurrentRenderedItem"};
            String[] setters = {"setCurrentEntity", "setCurrentBlockEntity", "setCurrentRenderedItem"};
            for (int i = 0; i < 3; i++) {
                getIdentity[i] = lookup.unreflect(capturedClass.getMethod(getters[i])).bindTo(captured);
                setIdentity[i] = lookup.unreflect(capturedClass.getMethod(setters[i], int.class)).bindTo(captured);
            }
            var wrapper = Class.forName("net.irisshaders.iris.layer.OuterWrappedRenderType");
            bufferWrapper = Class.forName("net.irisshaders.iris.layer.BufferSourceWrapper");
            originalBuffer = lookup.unreflect(bufferWrapper.getMethod("getOriginal"));
            var handClass = Class.forName("net.irisshaders.iris.pathways.HandRenderer");
            handActive = lookup.unreflect(handClass.getMethod("isActive")).bindTo(handClass.getField("INSTANCE").get(null));
            var shard = Class.forName("net.irisshaders.iris.layer.EntityRenderStateShard").getField("INSTANCE").get(null);
            wrapEntity = MethodHandles.insertArguments(lookup.unreflect(wrapper.getMethod("wrapExactlyOnce",
                    String.class, RenderType.class, RenderStateShard.class)), 2, shard).bindTo("utm:cached_entity");
        } catch (ReflectiveOperationException exception) {
            inUse = null;
            LoggerFactory.getLogger(IrisCompat.class).error("Cannot connect to the installed Iris API", exception);
        }
        try {
            var state = Class.forName("net.irisshaders.iris.vertices.ImmediateState");
            var lookup = MethodHandles.publicLookup();
            previewShaderBypass = lookup.unreflectVarHandle(state.getField("bypass"));
            extendedVertexFormat = lookup.unreflectVarHandle(state.getField("renderWithExtendedVertexFormat"));
        } catch (ReflectiveOperationException exception) {
            LoggerFactory.getLogger(IrisCompat.class).warn("Cannot isolate GUI preview state from Iris", exception);
        }
    }

    public static boolean active() { return active; }

    /** The GUI owns a vanilla-format framebuffer pass and must not use Iris world shader overrides. */
    public static PreviewShaders previewShaders() {
        if (!active || previewShaderBypass == null) return null;
        boolean previous = (boolean)previewShaderBypass.get();
        previewShaderBypass.set(true);
        return new PreviewShaders(previous);
    }

    public record PreviewShaders(boolean previous) implements AutoCloseable {
        @Override public void close() { previewShaderBypass.set(previous); }
    }

    /** GUI rail pages carry native vertices. Iris can extend NEW_ENTITY when configuring a VAO. */
    public static PreviewVertices previewVertices() {
        if (!active || extendedVertexFormat == null) return null;
        boolean previous = (boolean)extendedVertexFormat.get();
        extendedVertexFormat.set(false);
        return new PreviewVertices(previous);
    }

    public record PreviewVertices(boolean previous) implements AutoCloseable {
        @Override public void close() { extendedVertexFormat.set(previous); }
    }

    public static boolean handPass() {
        if (!active) return false;
        try { return (boolean)handActive.invoke(); }
        catch (Throwable exception) { throw new IllegalStateException("Cannot read Iris hand state", exception); }
    }

    /** Peel only Iris forwarding layers. A non-flushable delegate still has a distinct identity. */
    private static MultiBufferSource originalSource(MultiBufferSource buffers) throws Throwable {
        while (bufferWrapper.isInstance(buffers)) buffers = (MultiBufferSource)originalBuffer.invoke(buffers);
        return buffers;
    }

    /** Never flush or replace the delegate. A failed lookup forbids deferred submission. */
    public static MultiBufferSource vehicleBufferSource(MultiBufferSource buffers) {
        try { return originalSource(buffers); }
        catch (Throwable exception) { return null; }
    }

    static MultiBufferSource.BufferSource itemBuffer(MultiBufferSource buffers) {
        try {
            return originalSource(buffers) instanceof MultiBufferSource.BufferSource source ? source : null;
        } catch (Throwable exception) { throw new IllegalStateException("Cannot unwrap Iris item buffers", exception); }
    }

    static void flushItemBuffer(MultiBufferSource.BufferSource source) {
        IrisVehicleInstances.beforeExternalDraw();
        // Deferred batches can change CapturedRenderingState while they are submitted.
        int[] identity = currentIdentity();
        try { source.endBatch(); }
        finally { restoreTrackIdentity(identity); }
    }

    /** Cached entity geometry must not overtake vertices already queued by an entity renderer. */
    public static void flushEntityBuffers(MultiBufferSource buffers) {
        var source = itemBuffer(buffers);
        if (source != null) flushItemBuffer(source);
    }

    public static int entityVertexSize() { return entityFormat.getVertexSize(); }
    public static void requireEntityFormat(VertexBuffer buffer) {
        if (buffer.getFormat() != entityFormat) throw new IllegalStateException("Iris entity format was not extended");
    }

    public static int[] currentIdentity() {
        int[] previous = new int[3];
        currentIdentity(previous);
        return previous;
    }

    static void currentIdentity(int[] target) {
        try {
            for (int i = 0; i < 3; i++) target[i] = (int) getIdentity[i].invoke();
        } catch (Throwable exception) { throw new IllegalStateException("Cannot read Iris entity context", exception); }
    }

    static RenderType entityType(RenderType type) {
        return ENTITY_TYPES.computeIfAbsent(type, value -> {
            try { return (RenderType) wrapEntity.invoke(value); }
            catch (Throwable exception) { throw new IllegalStateException("Cannot wrap Iris entity draw", exception); }
        });
    }

    static void clearTypes() { ENTITY_TYPES.clear(); }

    public static void restoreTrackIdentity(int[] previous) {
        try {
            for (int i = 0; i < 3; i++) setIdentity[i].invoke(previous[i]);
        } catch (Throwable exception) { throw new IllegalStateException("Cannot restore Iris entity context", exception); }
    }

    public static boolean shadowPass() {
        if (!active) return false;
        try { return (boolean) shadowPass.invoke(); }
        catch (Throwable exception) { throw new IllegalStateException("Cannot read Iris shadow state", exception); }
    }

    /** Iris destroys one pipeline per dimension. Detach program references before destroyShaders(),
     * then retire shared UTM buffers once, before the next frame publishes any uploads. */
    public static void onPipelineDestroy() {
        IrisVehicleInstances.clear();
        com.unrealtrainmod.client.FrameRenderStats.reset();
        RenderDiagnostics.mark("pipelineDestroy");
        IrisEmissivePass.detachPipeline();
        IrisVehicleReprojection.reset();
        IrisTranslucentQueue.release();
        VehicleFlareRenderer.clear();
        IrisRenderTypes.clear();
        if (!pipelineResetPending) MaterialTexture.invalidatePbr();
        pipelineResetPending = true;
    }

    public static void onFramePre(RenderFrameEvent.Pre event) {
        com.unrealtrainmod.client.GpuResidency.beginFrame();
        if (!initialized) initialize();
        boolean next = false;
        if (inUse != null) {
            try { next = (boolean) inUse.invoke(); }
            catch (Throwable exception) { throw new IllegalStateException("Cannot read Iris shader state", exception); }
        }
        RenderDiagnostics.beginFrame(Minecraft.getInstance().level != null, next);
        boolean switching = next != active;
        if (switching || pipelineResetPending) {
            RenderDiagnostics.mark(switching ? "switchBackend" : "switchPipeline");
            if (RenderDiagnostics.enabled()) {
                LoggerFactory.getLogger(IrisCompat.class).info(
                        "Iris cache reset: oldActive={} newActive={} pipelineDestroyed={} geometryBytes={} pendingUploads={}",
                        active, next, pipelineResetPending, IrisGeometryCache.bytes(), IrisGeometryCache.pending());
            }
            if (switching) {
                com.unrealtrainmod.client.wiring.WiringRenderCache.clear();
                TrainModelRenderer.resetWorldQueue();
            }
            ClientTrackCache.INSTANCE.invalidateGpuBuffers();
            IrisModelRenderer.clear();
            if (!next) {
                IrisMaterials.clear();
                MaterialTexture.releasePbr();
            } else if (!pipelineResetPending) MaterialTexture.invalidatePbr();
            active = next;
            pipelineResetPending = false;
            if (switching) LoggerFactory.getLogger(IrisCompat.class).info("World rendering backend: {}", active ? "Iris" : "native");
        }
        HiZDepth.beginFrame();
        IrisVehicleReprojection.beginFrame();
        IrisGeometryCache.beginFrame();
        RenderDiagnostics.mark("uploads");
        com.unrealtrainmod.client.ModelUploads.beginFrame();
        IrisBatch.publish();
        IrisMaterials.publish();
        if (active && !GpuMemory.constrained()) com.unrealtrainmod.client.ClientModelManager.INSTANCE.prewarmIris();
        IrisRenderStats.beginFrame();
        IrisShadowStats.beginFrame(active && Minecraft.getInstance().level != null);
        TrackWorldRenderer.beginFrame();
        com.unrealtrainmod.client.wiring.WiringRenderCache.beginFrame();
        com.unrealtrainmod.client.texture.PbrLoadQueue.beginFrame(active);
        RenderDiagnostics.mark("world");
    }

    public static void onFramePost(RenderFrameEvent.Post event) {
        RenderDiagnostics.mark("frameCleanup");
        IrisShadowStats.endFrame();
        // A pack may be replaced from the options screen in the middle of this frame.
        // Do not build another slice with the outgoing pipeline's vertex format.
        if (!pipelineResetPending) {
            if (active) IrisModelRenderer.endFrame();
            VehicleHiZPotential.endFrame(ClientConfig.LOG_VEHICLE_INSTANCING_STATS.getAsBoolean());
            com.unrealtrainmod.client.ModelUploads.endFrame();
        }
        if (Minecraft.getInstance().level != null) {
            if (active) IrisGeometryCache.endFrame();
            TrackWorldRenderer.endFrame();
        }
        com.unrealtrainmod.client.wiring.WiringRenderCache.endFrame();
        RenderDiagnostics.mark("residency");
        com.unrealtrainmod.client.GpuResidency.endFrame();
        com.unrealtrainmod.client.texture.TexturePixelCache.endFrame();
        com.unrealtrainmod.client.texture.PbrStats.logIfDue();
        RenderDiagnostics.mark("postRender");
    }

    /** Called by the optional mixin before Iris copies the opaque shadow depth. */
    public static void renderTrackShadows() {
        if (!active) return;
        var minecraft = Minecraft.getInstance();
        if (minecraft.level == null) return;
        try {
            var event = new RenderLevelStageEvent(RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS,
                    minecraft.levelRenderer, new com.mojang.blaze3d.vertex.PoseStack(),
                    new Matrix4f((Matrix4f) modelView.invoke()), new Matrix4f((Matrix4f) projection.invoke()),
                    0, minecraft.getTimer(), minecraft.gameRenderer.getMainCamera(), (Frustum) frustum.invoke());
            try (var timer = IrisShadowStats.timeTrack()) {
                TrackWorldRenderer.renderShadow(event);
            }
            com.unrealtrainmod.client.wiring.WiringClient.renderShadow(event);
        } catch (RuntimeException | Error exception) {
            throw exception;
        } catch (Throwable exception) {
            throw new IllegalStateException("Cannot read Iris shadow view", exception);
        }
    }
}

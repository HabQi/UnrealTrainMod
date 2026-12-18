/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.compat.iris;

import com.unrealtrainmod.client.renderer.hiz.VehicleHiZCommands;
import com.unrealtrainmod.client.renderer.hiz.VehicleHiZPotential;
import com.unrealtrainmod.client.renderer.hiz.VehicleLightHiZ;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.unrealtrainmod.client.RenderDiagnostics;
import com.unrealtrainmod.client.VertexBufferBinding;
import com.unrealtrainmod.client.track.RailInstanceBuffer;
import java.nio.IntBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.neoforged.neoforge.client.GlStateBackup;
import org.joml.Matrix4f;
import org.lwjgl.opengl.EXTBlendColor;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL40;
import org.lwjgl.system.MemoryUtil;

/** Owned drawing range: continuous draws retain Iris state until the material or matrices change. */
public final class IrisDrawScope implements AutoCloseable {
    private static final int LIGHT_OUTPUT = 3;
    private static int maxDrawBuffers;
    private static IrisDrawScope current;
    private final IrisRenderStats.Scope metrics = IrisRenderStats.beginScope();
    private final IrisDrawScope previous = current;
    private final GlStateBackup state = new GlStateBackup();
    private final ShaderInstance shader = RenderSystem.getShader();
    private final int program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
    private final int readTarget = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
    private final int drawTarget = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
    private final VertexBufferBinding vertexBinding = new VertexBufferBinding();
    private final int activeTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
    private final int[] viewport = new int[4], textures = new int[3], bindings = new int[3];
    private final float[] color = RenderSystem.getShaderColor().clone();
    private final int[] identity, drawIdentity;
    private final boolean entity;
    private boolean vehicleOpaque;
    private VehicleHiZCommands vehicleCommands;
    private int lightCommand = -1;
    private String lightSkip;

    private final int backgroundDepthFunc;
    private int backgroundFramebuffer, capturedFramebuffer;
    private ShaderInstance capturedShader;
    private int[] originalTargets, lightTargets;
    private float lampGain = 1;
    private float[] previousBlendColor;
    private int srcRgb, dstRgb, srcAlpha, dstAlpha;
    private boolean retainShader;
    private int lastDrawAppliedProgram = -1;
    private int issuedPasses;
    private boolean railBatch, railTypeChanged, vehicleBatch;
    private RenderType rejectedVehicleType;
    private final Map<Integer, int[]> constants = new LinkedHashMap<>();
    private RenderType activeType;
    private ShaderInstance appliedShader;
    private VertexBuffer boundBuffer;
    private int lightSlot = -1, identitySlot = -1, appliedLight;
    private final Matrix4f appliedView = new Matrix4f(), appliedProjection = new Matrix4f();

    public IrisDrawScope() { this(false, false); }
    public static IrisDrawScope entity() { return new IrisDrawScope(true, false); }

    VehicleHiZCommands beginVehicleCommands(int count) {
        vehicleCommands = VehicleHiZPotential.commands(count);
        return vehicleCommands;
    }

    static IrisDrawScope vehicleOpaque(boolean worldTrain) {
        var scope = entity();
        scope.vehicleOpaque = worldTrain;
        return scope;
    }
    static IrisDrawScope backgroundLight(float gain) {
        var scope = new IrisDrawScope(true, false, false, GL11.GL_EQUAL);
        scope.lampGain = gain;
        return scope;
    }
    /** A flare floats in front of its lamp, whereas an RTM overlay coincides with the opaque surface. */
    public static IrisDrawScope flare() {
        return IrisEmissivePass.supportsBackground(GameRenderer.getRendertypeEyesShader())
                ? new IrisDrawScope(true, false, false, GL11.GL_LEQUAL) : entity();
    }
    /** World preview models use the entity phase with a neutral, non-item identity. */
    public static IrisDrawScope preview() { return new IrisDrawScope(true, false, true, 0); }
    /** HandRenderer already owns the hand phase and projection; do not wrap it as an entity pass. */
    public static IrisDrawScope hand() { return new IrisDrawScope(false, true); }
    public static IrisDrawScope current() { return current; }
    public int lastDrawAppliedProgram() { return lastDrawAppliedProgram; }
    boolean hasBackgroundTarget() { return backgroundFramebuffer != 0; }
    long identityKey() {
        return (drawIdentity[0] & 0xffffL) << 32 | (drawIdentity[1] & 0xffffL) << 16 | (drawIdentity[2] & 0xffffL);
    }
    ShaderInstance selectVehicle(RenderType type) {
        use(type);
        return RenderSystem.getShader();
    }

    private IrisDrawScope(boolean entity, boolean hand) {
        this(entity, hand, false, 0);
    }

    private IrisDrawScope(boolean entity, boolean hand, boolean preview, int backgroundDepthFunc) {
        this.entity = entity;
        this.backgroundDepthFunc = backgroundDepthFunc;
        retainShader = entity;
        RenderSystem.backupGlState(state);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        for (int i = 0; i < 3; i++) {
            textures[i] = RenderSystem.getShaderTexture(i);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0 + i);
            bindings[i] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        }
        RenderSystem.activeTexture(activeTexture);
        identity = IrisCompat.currentIdentity();
        drawIdentity = (entity || hand) && !preview ? identity : new int[3];
        if ((!entity && !hand) || preview) IrisCompat.restoreTrackIdentity(drawIdentity);
        current = this;
        if (backgroundDepthFunc != 0) IrisEmissivePass.setBackgroundDrawing(true);
        if (metrics != null) metrics.captured();
    }

    /** Enter the final track draw-only range, after uploads and dynamic fallback submissions. */
    public void beginTrackBatch() {
        endBatch();
        retainShader = true;
    }

    private boolean use(RenderType type) {
        if (entity) type = IrisCompat.entityType(type);
        if (activeType == type) return false;
        endBatch();
        type.setupRenderState();
        activeType = type;
        if (backgroundDepthFunc != 0) {
            RenderSystem.depthFunc(backgroundDepthFunc);
            RenderSystem.depthMask(false);
        }
        if (metrics != null) metrics.setups++;
        return true;
    }

    /** Call before handing control back to MultiBufferSource, whose wrappers own their own entity phase. */
    public void endBatch() {
        railBatch = vehicleBatch = false;
        invalidateBindings();
        try {
            if (appliedShader != null) {
                var shader = appliedShader;
                appliedShader = null;
                try {
                    if (backgroundFramebuffer != 0) {
                        restoreBackgroundTargets(GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING));
                    }
                } finally {
                    shader.clear();
                }
            }
        } finally {
            if (activeType != null) {
                var type = activeType;
                activeType = null;
                type.clearRenderState();
            }
        }
    }

    // Iris binds its own FBO in apply(), and clear() binds the main target. Only own the
    // draw-buffer mapping between those calls. Output location 3 need not be attachment 3.
    private void selectBackgroundTarget(ShaderInstance shader) {
        int fbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (backgroundFramebuffer != 0) {
            if (backgroundFramebuffer == fbo) return;
            restoreBackgroundTargets(fbo);
        }
        if (fbo == 0) {
            IrisEmissivePass.disableBackground(shader, fbo);
            return;
        }
        if (originalTargets == null) {
            if (maxDrawBuffers == 0) maxDrawBuffers = GL11.glGetInteger(GL20.GL_MAX_DRAW_BUFFERS);
            originalTargets = new int[maxDrawBuffers];
            lightTargets = new int[LIGHT_OUTPUT + 1];
        }
        // Material switches in this scope reuse the same Iris target and its restored mapping.
        if (fbo != capturedFramebuffer || shader != capturedShader) {
            for (int i = 0; i < originalTargets.length; i++) {
                originalTargets[i] = GL11.glGetInteger(GL20.GL_DRAW_BUFFER0 + i);
            }
            lightTargets[LIGHT_OUTPUT] = originalTargets[LIGHT_OUTPUT];
            capturedFramebuffer = fbo;
            capturedShader = shader;
        }
        if (lightTargets[LIGHT_OUTPUT] == GL11.GL_NONE) {
            IrisEmissivePass.disableBackground(shader, fbo);
            return;
        }
        backgroundFramebuffer = fbo;
        GL20.glDrawBuffers(lightTargets);
        if (RenderDiagnostics.sampling()) RenderDiagnostics.checkTargets(fbo, lightTargets, false);
        if (lampGain != 1) {
            if (previousBlendColor == null) previousBlendColor = new float[4];
            GL11.glGetFloatv(EXTBlendColor.GL_BLEND_COLOR_EXT, previousBlendColor);
            srcRgb = GL30.glGetIntegeri(GL14.GL_BLEND_SRC_RGB, LIGHT_OUTPUT);
            dstRgb = GL30.glGetIntegeri(GL14.GL_BLEND_DST_RGB, LIGHT_OUTPUT);
            srcAlpha = GL30.glGetIntegeri(GL14.GL_BLEND_SRC_ALPHA, LIGHT_OUTPUT);
            dstAlpha = GL30.glGetIntegeri(GL14.GL_BLEND_DST_ALPHA, LIGHT_OUTPUT);
        }
    }

    private void restoreBackgroundTargets(int bound) {
        int target = backgroundFramebuffer;
        backgroundFramebuffer = 0;
        if (bound != target) GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target);
        try {
            GL20.glDrawBuffers(originalTargets);
            if (RenderDiagnostics.sampling()) RenderDiagnostics.checkTargets(target, originalTargets, true);
        } finally {
            if (bound != target) GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, bound);
        }
    }

    private void invalidateBindings() {
        boundBuffer = null;
        lightSlot = identitySlot = -1;
    }

    private void saveConstant(int attribute) {
        constants.computeIfAbsent(attribute, slot -> {
            int[] value = new int[4];
            GL30.glGetVertexAttribIiv(slot, GL20.GL_CURRENT_VERTEX_ATTRIB, value);
            return value;
        });
    }

    public static boolean draw(VertexBuffer buffer, RenderType type, Matrix4f modelView, Matrix4f projection) {
        return current.drawInternal(buffer, null, 0, 0, type, modelView, projection, 0, null, 0);
    }

    public boolean drawCached(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f modelView, Matrix4f projection, int light) {
        mesh.markDraw();
        return drawInternal(mesh.storage.buffer, mesh, mesh.firstVertex, mesh.vertices, type, modelView, projection, light, null, 0);
    }

    /** Same entity cutout supplier as the ordinary rail render type. Check before activating a new LOD. */
    public static boolean railInstancesAvailable() {
        var original = GameRenderer.getRendertypeEntityCutoutShader();
        return original != null && IrisBatchProgram.resolve(original).shader != null;
    }

    public boolean railTypeChanged() { return railTypeChanged; }

    /** Instance draws are inside the track scope, which restores all VAO, constant and Iris state. */
    public boolean drawRailInstances(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f modelView,
                                     Matrix4f projection, RailInstanceBuffer page, int first, int count,
                                     RailInstanceBuffer.Binding binding) {
        lastDrawAppliedProgram = -1;
        railTypeChanged = false;
        var buffer = mesh.storage.buffer;
        if (mesh.firstVertex != 0 || (RenderDiagnostics.enabled()
                && !RenderDiagnostics.validDraw(buffer, 0, mesh.vertices, null, 0, null))) return false;
        if (!railBatch) endBatch();
        railTypeChanged = use(type);
        railBatch = true;
        var original = RenderSystem.getShader();
        if (original == null) return false;
        var variant = IrisBatchProgram.resolve(original);
        if (variant.shader == null) return false;
        try {
            if (metrics != null) metrics.bufferBindRequests++;
            if (boundBuffer != buffer) {
                buffer.bind();
                boundBuffer = buffer;
                if (metrics != null) metrics.bufferBinds++;
                int identity = mesh.storage.identityAttribute, light = mesh.storage.lightAttribute;
                saveConstant(identity);
                saveConstant(light);
                GL30.glVertexAttribI3i(identity, 0, 0, 0);
                GL30.glVertexAttribI2i(light, 0, 0);
            }
            boolean programChanged = appliedShader != variant.shader;
            applyShader(variant.shader, modelView, projection, railTypeChanged);
            variant.draw(mesh, page, first, count, binding.resolve(variant.railBaseInstance), binding,
                    RailInstanceBuffer.OPTIMIZE ? programChanged : lastDrawAppliedProgram >= 0);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            binding.close();
            endBatch();
            variant.disable("binding_unavailable", failure);
            return false;
        }
    }

    private void applyShader(ShaderInstance shader, Matrix4f modelView, Matrix4f projection, boolean changed) {
        boolean matricesChanged = !appliedView.equals(modelView) || !appliedProjection.equals(projection);
        if (shader != appliedShader || matricesChanged) {
            boolean checkDepth = vehicleOpaque && (shader != appliedShader || !appliedProjection.equals(projection));
            // A changed pose still uses Iris apply(), including inverse/normal matrices and custom uniforms.
            shader.setDefaultUniforms(VertexFormat.Mode.TRIANGLES, modelView, projection, Minecraft.getInstance().getWindow());
            appliedShader = shader;
            shader.apply();
            if (checkDepth) VehicleHiZPotential.beforeDraw(projection, shader.getId());
            if (backgroundDepthFunc != 0) selectBackgroundTarget(shader);
            if (changed && RenderDiagnostics.sampling()) RenderDiagnostics.checkDrawTarget(backgroundDepthFunc != 0);
            lastDrawAppliedProgram = shader.getId();
            appliedView.set(modelView);
            appliedProjection.set(projection);
            if (metrics != null) {
                metrics.applies++;
                if (matricesChanged) metrics.matrixChanges++;
            }
        }
    }

    /** Track-owned expanded geometry retains per-vertex UV2 and Iris attributes in its private VAO. */
    public boolean drawTrackRanges(VertexBuffer buffer, IntBuffer first, IntBuffer counts, RenderType type,
                                   Matrix4f modelView, Matrix4f projection) {
        return drawInternal(buffer, null, 0, 0, type, modelView, projection, 0, first, first.remaining(), counts, -1);
    }

    public boolean trackRangesSubmitted() { return issuedPasses != 0; }

    boolean drawTranslucentRange(IrisGeometryCache.Mesh mesh, RenderType type, Matrix4f view,
                                 Matrix4f projection, int light) {
        drawCached(mesh, type, view, projection, light);
        return issuedPasses != 0;
    }

    int drawLightRange(IrisGeometryCache.Mesh mesh, int firstVertex, int vertices, RenderType type,
                       Matrix4f modelView, Matrix4f projection, int light, int command) {
        lightCommand = command;
        lightSkip = "invalid_range";
        try {
            drawCachedRange(mesh, firstVertex, vertices, type, modelView, projection, light);
            return issuedPasses;
        } finally {
            lightCommand = -1;
        }
    }

    String lightSkipReason() { return lightSkip; }

    boolean drawCachedRange(IrisGeometryCache.Mesh mesh, int firstVertex, int vertices, RenderType type,
                            Matrix4f modelView, Matrix4f projection, int light) {
        return drawInternal(mesh.storage.buffer, mesh, firstVertex, vertices, type, modelView, projection, light, null, 0);
    }

    void drawVehicleRange(IrisGeometryCache.Mesh mesh, int firstVertex, int vertices, RenderType type,
                          Matrix4f modelView, Matrix4f projection, int light, int command) {
        drawInternal(mesh.storage.buffer, mesh, firstVertex, vertices, type, modelView, projection, light, null, 0, null, command);
    }

    private void bindGeometry(VertexBuffer buffer, IrisGeometryCache.Mesh mesh, int light) {
        if (metrics != null) metrics.bufferBindRequests++;
        if (!retainShader || boundBuffer != buffer) {
            buffer.bind();
            boundBuffer = buffer;
            if (metrics != null) metrics.bufferBinds++;
        }
        if (mesh != null) {
            if (lightSlot != mesh.storage.lightAttribute || appliedLight != light) {
                lightSlot = mesh.storage.lightAttribute;
                appliedLight = light;
                saveConstant(lightSlot);
                GL30.glVertexAttribI2i(lightSlot, light & 0xffff, light >>> 16 & 0xffff);
            }
            if (identitySlot != mesh.storage.identityAttribute) {
                identitySlot = mesh.storage.identityAttribute;
                saveConstant(identitySlot);
                GL30.glVertexAttribI3i(identitySlot, drawIdentity[0] & 0xffff,
                        drawIdentity[1] & 0xffff, drawIdentity[2] & 0xffff);
            }
        } else lightSlot = identitySlot = -1;
    }

    private static void multiDraw(IntBuffer ranges, int rangeCount) {
        long address = MemoryUtil.memAddress(ranges);
        GL14.nglMultiDrawArrays(GL11.GL_TRIANGLES, address, address + (long) rangeCount * Integer.BYTES, rangeCount);
    }

    // The remainder of this material group resolves to the same disabled program.
    boolean vehicleBatchRejected(RenderType type) { return type == rejectedVehicleType; }

    /** Return false only before submission, so the original per-pose draws can safely take over. */
    boolean drawVehicleBatch(IrisGeometryCache.Mesh mesh, IntBuffer ranges, int count, RenderType type,
                             Matrix4f modelView, int light, IrisVehicleBatch batch, boolean shadow,
                             IrisRenderStats.MainBatches stats, int command) {
        var buffer = mesh.storage.buffer;
        if (RenderDiagnostics.enabled() && !RenderDiagnostics.validDraw(buffer, 0, 0, ranges, count, null)) {
            if (stats != null) stats.fallback("invalid_ranges");
            return false;
        }
        String failure = prepareVehicles(mesh, count, type, modelView, RenderSystem.getProjectionMatrix(),
                light, batch, shadow, stats, false);
        if (failure != null) {
            if (stats != null) stats.fallback(failure);
            rejectedVehicleType = type;
            return false;
        }
        if (!VehicleHiZPotential.draw(vehicleCommands, command, count)) multiDraw(ranges, count);
        return true;
    }

    /** A non-null reason always precedes the GL draw. The caller still owns every original range. */
    String drawVehicleInstances(IrisGeometryCache.Mesh mesh, int first, int vertices, int count, RenderType type,
                                Matrix4f view, int light, IrisVehicleBatch batch, boolean shadow) {
        if (RenderDiagnostics.enabled() && !RenderDiagnostics.validDraw(mesh.storage.buffer, first, vertices, null, 0, null))
            return "invalid_range";
        String failure = prepareVehicles(mesh, count, type, view, RenderSystem.getProjectionMatrix(),
                light, batch, shadow, null, true);
        if (failure != null) return failure;
        GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, first, vertices, count);
        return null;
    }

    /** The deferred glass pass owns its captured projection and never consumes opaque Hi-Z commands. */
    String drawTranslucentBatch(IrisGeometryCache.Mesh mesh, IntBuffer ranges, int count, RenderType type,
                                Matrix4f view, Matrix4f projection, int light, IrisVehicleBatch batch) {
        if (RenderDiagnostics.enabled() && !RenderDiagnostics.validDraw(mesh.storage.buffer, 0, 0, ranges, count, null))
            return "invalid_ranges";
        String failure = prepareVehicles(mesh, count, type, view, projection, light, batch, false, null, false);
        if (failure != null) return failure;
        multiDraw(ranges, count);
        return null;
    }

    private String prepareVehicles(IrisGeometryCache.Mesh mesh, int count, RenderType type, Matrix4f modelView,
                                   Matrix4f projection,
                                   int light, IrisVehicleBatch batch, boolean shadow, IrisRenderStats.MainBatches stats,
                                   boolean instances) {
        boolean changed = use(type);
        var original = RenderSystem.getShader();
        if (original == null) return "no_shader";
        var variant = IrisBatchProgram.vehicle(original, shadow, instances);
        if (variant.shader == null) return variant.fallback();
        if (appliedShader != null && appliedShader != variant.shader) {
            endBatch();
            changed = use(type);
            if (RenderSystem.getShader() != original) return "shader_changed";
        }
        vehicleBatch = true;
        try {
            bindGeometry(mesh.storage.buffer, mesh, light);
            if (appliedShader != variant.shader) applyShader(variant.shader, modelView, projection, changed);
            variant.prepareVehicle(batch, count, stats);
        } catch (RuntimeException | LinkageError failure) {
            endBatch();
            variant.disable("binding_unavailable", failure);
            return variant.fallback();
        }
        return null;
    }

    /** Starts and counts occupy consecutive halves of the caller's reusable native workspace. */
    void drawCachedRanges(IrisGeometryCache.Mesh mesh, IntBuffer ranges, int rangeCount, RenderType type,
                          Matrix4f modelView, Matrix4f projection, int light, int command) {
        drawInternal(mesh.storage.buffer, mesh, 0, 0, type, modelView, projection, light, ranges, rangeCount, null, command);
    }

    private boolean drawInternal(VertexBuffer buffer, IrisGeometryCache.Mesh mesh, int firstVertex, int vertices, RenderType type,
                              Matrix4f modelView, Matrix4f projection, int light, IntBuffer ranges, int rangeCount) {
        return drawInternal(buffer, mesh, firstVertex, vertices, type, modelView, projection, light, ranges, rangeCount, null, -1);
    }

    private boolean drawInternal(VertexBuffer buffer, IrisGeometryCache.Mesh mesh, int firstVertex, int vertices, RenderType type,
                              Matrix4f modelView, Matrix4f projection, int light, IntBuffer ranges, int rangeCount,
                              IntBuffer trackCounts, int command) {
        if (railBatch || vehicleBatch) endBatch();
        issuedPasses = 0;
        lastDrawAppliedProgram = -1;
        if (RenderDiagnostics.enabled() && (mesh != null || trackCounts != null)
                && !RenderDiagnostics.validDraw(buffer, firstVertex, vertices, ranges, rangeCount, trackCounts)) return false;
        boolean changed = use(type);
        var shader = RenderSystem.getShader();
        if (shader == null) {
            lightSkip = "missing_shader";
            return changed;
        }
        bindGeometry(buffer, mesh, light);
        applyShader(shader, modelView, projection, changed);
        if (backgroundDepthFunc != 0 && !hasBackgroundTarget()) {
            lightSkip = "missing_background_target";
            IrisRenderStats.lightBatchSkipped();
            return changed;
        }
        if (lampGain != 1) {
            drawScaledLamp(firstVertex, vertices, projection, shader.getId());
        } else if (lightCommand >= 0) {
            drawLamp(firstVertex, vertices, projection, shader.getId());
        } else if (trackCounts != null) {
            if (rangeCount == 1) GL11.glDrawArrays(GL11.GL_TRIANGLES, ranges.get(0), trackCounts.get(0));
            else GL14.glMultiDrawArrays(GL11.GL_TRIANGLES, ranges, trackCounts);
        } else if (command < 0 || !VehicleHiZPotential.draw(vehicleCommands, command, Math.max(1, rangeCount))) {
            if (ranges != null) multiDraw(ranges, rangeCount);
            else if (mesh != null && (mesh.shared || firstVertex != mesh.firstVertex || vertices != mesh.vertices))
                GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVertex, vertices);
            else buffer.draw();
        }
        issuedPasses = lampGain > 1 ? 2 : 1;
        if (!retainShader) {
            appliedShader = null;
            try { shader.clear(); }
            finally {
                invalidateBindings();
                VertexBuffer.unbind();
            }
        }
        return changed;
    }

    private void drawLamp(int first, int count, Matrix4f projection, int program) {
        if (!VehicleLightHiZ.draw(lightCommand, null, projection, program, backgroundDepthFunc == GL11.GL_EQUAL, this, activeType))
            GL11.glDrawArrays(GL11.GL_TRIANGLES, first, count);
    }

    /** Scale the premultiplied HDR contribution after Iris applies the material. Only the
     * first pass attenuates the background, even when adding up to one extra lamp's worth. */
    private void drawScaledLamp(int first, int count, Matrix4f projection, int program) {
        final int target = LIGHT_OUTPUT;
        boolean extra = lampGain > 1;
        if (extra) {
            drawLamp(first, count, projection, program);
            IrisRenderStats.lightGpu(count / 3);
        }
        float factor = extra ? lampGain - 1 : lampGain;
        try {
            GL14.glBlendColor(factor, factor, factor, 1);
            GL40.glBlendFuncSeparatei(target, GL14.GL_CONSTANT_COLOR, extra ? GL11.GL_ONE : dstRgb, GL11.GL_ZERO, GL11.GL_ONE);
            drawLamp(first, count, projection, program);
        } finally {
            GL40.glBlendFuncSeparatei(target, srcRgb, dstRgb, srcAlpha, dstAlpha);
            GL14.glBlendColor(previousBlendColor[0], previousBlendColor[1], previousBlendColor[2], previousBlendColor[3]);
        }
    }

    @Override public void close() {
        if (metrics != null) metrics.finishDraw();
        boolean completed = false;
        try {
            restore();
            completed = true;
        } finally {
            if (previous != null) previous.invalidateBindings();
            if (metrics != null) metrics.restored(completed);
        }
    }

    private void restore() {
        try {
            if (vehicleCommands != null) vehicleCommands.finish();
            endBatch();
        }
        finally {
            if (backgroundDepthFunc != 0) IrisEmissivePass.setBackgroundDrawing(false);
            for (var entry : constants.entrySet()) {
                int[] v = entry.getValue();
                GL30.glVertexAttribI4i(entry.getKey(), v[0], v[1], v[2], v[3]);
            }
            vertexBinding.close();
            // Iris clear() invalidates its extra sampler/uniform caches for the next complete apply().
            for (int i = 0; i < 3; i++) {
                RenderSystem.setShaderTexture(i, textures[i]);
                RenderSystem.activeTexture(GL13.GL_TEXTURE0 + i);
                RenderSystem.bindTexture(bindings[i]);
            }
            RenderSystem.activeTexture(activeTexture);
            RenderSystem.setShader(() -> shader);
            GlStateManager._glUseProgram(program);
            if (readTarget == drawTarget) {
                GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, drawTarget);
            } else {
                GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readTarget);
                GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawTarget);
            }
            RenderSystem.viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            RenderSystem.setShaderColor(color[0], color[1], color[2], color[3]);
            RenderSystem.restoreGlState(state);
            IrisCompat.restoreTrackIdentity(identity);
            current = previous;
            if (RenderDiagnostics.sampling()) {
                RenderDiagnostics.check("program", program, GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM));
                RenderDiagnostics.check("readFbo", readTarget, GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING));
                RenderDiagnostics.check("drawFbo", drawTarget, GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING));
            }
        }
    }
}

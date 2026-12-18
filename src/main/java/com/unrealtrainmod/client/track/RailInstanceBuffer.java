/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.mojang.blaze3d.platform.GlStateManager;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;

/** One region page. The page owns UV2 storage separately so a light refresh never rewrites poses. */
public final class RailInstanceBuffer implements AutoCloseable {
    public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("unrealtrainmod.railInstancing", "true"));
    public static final boolean OPTIMIZE = Boolean.parseBoolean(System.getProperty("unrealtrainmod.railSubmitOptimization", "true"));
    public static final boolean MDI = Boolean.parseBoolean(System.getProperty("unrealtrainmod.railMdi", "true"));
    static final boolean PACK_MDI = MDI && Boolean.parseBoolean(System.getProperty("unrealtrainmod.packRailMdi", "true"));
    static final int STRIDE = 16 * Float.BYTES;
    static final int BOUNDS_BYTES = 8 * Float.BYTES;
    final int buffer = GlStateManager._glGenBuffers();
    private int boundsBytes;
    float[] bounds;
    /** Commands occupy a contiguous prefix, followed by disjoint matrix ranges. */
    public record Indirect(int texture, int first, long offset, int draws) {
        public void draw(boolean indexed) {
            if (draws == 1) {
                if (indexed) GL40.glDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT, offset);
                else GL40.glDrawArraysIndirect(GL11.GL_TRIANGLES, offset);
            } else if (indexed) {
                GL43.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT, offset + 44, draws, STRIDE);
            } else {
                GL43.glMultiDrawArraysIndirect(GL11.GL_TRIANGLES, offset + 28, draws, STRIDE);
            }
        }
    }
    private int poseTexture, lightTexture;

    void upload(ByteBuffer matrices, boolean culling) {
        if (culling) {
            int count = matrices.remaining() / (STRIDE + BOUNDS_BYTES);
            boundsBytes = count * BOUNDS_BYTES;
            if (RailGpuCulling.VERIFY) {
                bounds = new float[count * 8];
                matrices.asFloatBuffer().get(count * 16, bounds);
            }
        }
        GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, buffer);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, matrices, GL15.GL_STATIC_DRAW);
    }

    int boundsBytes() { return boundsBytes; }

    // The page starts with four vec4 columns per matrix, followed by two vec4 corners per box.
    int boundsStart() { return (boundsBytes() / BOUNDS_BYTES) * 4; }

    void attach(int light) {
        int previous = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_BUFFER);
        try {
            poseTexture = GL11.glGenTextures();
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, poseTexture);
            GL31.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL30.GL_RGBA32F, buffer);
            lightTexture = GL11.glGenTextures();
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, lightTexture);
            GL31.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL30.GL_RG16I, light);
        } finally {
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, previous);
        }
    }

    /** Owned by a continuous rail batch. Restore buffer targets before changing material or shader. */
    public static final class Binding implements AutoCloseable {
        private RailGpuCulling culling;
        private RailGpuCulling.Run run;
        private int indirectDraws;

        void plan(RailGpuCulling culling, RailGpuCulling.Run run) {
            this.culling = culling;
            this.run = run;
            indirectDraws = 0;
        }

        /** Called only after the real native or Iris program and draw target are bound. */
        public Indirect resolve(boolean baseInstance) {
            boolean multi = MDI && run != null && run.ordinary() && (PACK_MDI || !run.source().pack());
            var result = run == null ? null : culling.command(run, multi && baseInstance);
            if (stats != null && multi && result != null && !baseInstance) {
                stats.unsupported++;
                counter.noBaseInstance++;
            }
            indirectDraws = result == null ? 0 : result.draws();
            run = null;
            culling = null;
            return result;
        }

        boolean indirect() { return indirectDraws != 0; }
        int indirectDraws() { return indirectDraws; }

        private int poseUnit = -1, lightUnit, oldPose, oldLight, matrices, lights;
        private RailCullingStats stats;
        SubmissionStats.Counter counter;
        private int program = -1, previousFirst, previousStride;
        private Object source;

        boolean bindSource(Object next) {
            boolean changed = !OPTIMIZE || next != source;
            source = next;
            return changed;
        }

        /** All locations belong to this linked program. The binding ends with the material batch. */
        public void uniforms(int id, int poses, int first, int stride, int lights, int pose, int light,
                             int offset, int vertices) {
            boolean reset = !OPTIMIZE || program != id;
            if (reset) {
                GL20.glUniform1i(poses, pose);
                if (lights >= 0) GL20.glUniform1i(lights, light);
                if (counter != null) counter.uniforms += lights >= 0 ? 2 : 1;
            }
            if (reset || previousFirst != offset) {
                GL20.glUniform1i(first, offset);
                if (counter != null) counter.uniforms++;
            }
            if (lights >= 0 && (reset || previousStride != vertices)) {
                GL20.glUniform1i(stride, vertices);
                if (counter != null) counter.uniforms++;
            }
            previousFirst = offset;
            previousStride = vertices;
            program = id;
        }

        public void bind(RailInstanceBuffer page, int pose, int light, Indirect indirect) {
            int nextPose = indirect == null ? page.poseTexture : indirect.texture();
            int nextLight = light < 0 ? 0 : page.lightTexture;
            if (poseUnit >= 0 && (pose != poseUnit || light != lightUnit)) close();
            boolean capture = poseUnit < 0;
            if (!capture && matrices == nextPose && lights == nextLight) return;
            int active = GlStateManager._getActiveTexture();
            if (capture || matrices != nextPose) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + pose);
                if (capture) oldPose = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_BUFFER);
                GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, nextPose);
                if (counter != null) counter.binds++;
            }
            if (light >= 0 && (capture || lights != nextLight)) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + light);
                if (capture) oldLight = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_BUFFER);
                GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, nextLight);
                if (counter != null) counter.binds++;
            }
            GL13.glActiveTexture(active);
            poseUnit = pose;
            lightUnit = light;
            matrices = nextPose;
            lights = nextLight;
            if (stats != null) stats.binds++;
        }

        void measure(RailCullingStats stats) { this.stats = stats; }

        public long startDraw() { return stats == null ? 0 : System.nanoTime(); }
        public void endDraw(long start, boolean indirect) {
            if (stats == null) return;
            long elapsed = System.nanoTime() - start;
            if (indirect) stats.indirectGl += elapsed;
            else stats.directGl += elapsed;
        }

        @Override public void close() {
            culling = null;
            run = null;
            program = -1;
            source = null;
            if (poseUnit < 0) return;
            int active = GlStateManager._getActiveTexture();
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + poseUnit);
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, oldPose);
            if (lightUnit >= 0) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + lightUnit);
                GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, oldLight);
            }
            GL13.glActiveTexture(active);
            poseUnit = -1;
        }
    }

    @Override public void close() {
        if (poseTexture != 0) GL11.glDeleteTextures(poseTexture);
        if (lightTexture != 0) GL11.glDeleteTextures(lightTexture);
        GlStateManager._glDeleteBuffers(buffer);
    }
}

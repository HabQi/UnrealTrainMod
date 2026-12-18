/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.renderer.hiz.HiZDepth;
import java.io.IOException;
import java.nio.IntBuffer;
import java.util.List;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;

/** Private compute program. No Iris/RenderSystem calls between switching programs and restoring GL. */
final class RailCullProgram implements AutoCloseable {
    private static final int STORAGE = GL43.GL_SHADER_STORAGE_BUFFER;
    private static final int MAX_RANGES = 64;
    private final IntBuffer ranges = BufferUtils.createIntBuffer(MAX_RANGES * 4);
    private final int program, planes, planeCount, region, boundsStart, references, drawRanges;
    private final Binding input = new Binding(0), output = new Binding(1), pyramid = new Binding(2);
    private final int hizMode, depthSize, clip, cameraRegion;

    RailCullProgram() throws IOException {
        String source = HiZDepth.source("rail_cull.comp");
        int shader = GL20.glCreateShader(GL43.GL_COMPUTE_SHADER);
        program = GL20.glCreateProgram();
        try {
            GL20.glShaderSource(shader, source);
            GL20.glCompileShader(shader);
            if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == 0)
                throw new IllegalStateException(GL20.glGetShaderInfoLog(shader));
            GL20.glAttachShader(program, shader);
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == 0)
                throw new IllegalStateException(GL20.glGetProgramInfoLog(program));
            hizMode = uniform("hizMode");
            depthSize = uniform("depthSize");
            clip = uniform("clipFromCamera");
            cameraRegion = uniform("cameraRegion");
            planes = uniform("planes[0]");
            planeCount = uniform("planeCount");
            region = uniform("region");
            boundsStart = uniform("boundsStart");
            references = uniform("references");
            drawRanges = uniform("drawRanges[0]");
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        } finally {
            GL20.glDeleteShader(shader);
        }
    }

    private int uniform(String name) {
        int slot = GL20.glGetUniformLocation(program, name);
        if (slot < 0) throw new IllegalStateException("missing rail cull uniform " + name);
        return slot;
    }

    int dispatch(RailCullVolume volume, List<RailGpuCulling.Run> runs, int buffer, boolean copy, RailHiZ hiz) {
        int previous = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int previousStorage = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
        input.capture();
        output.capture();
        if (hiz != null) pyramid.capture();
        try {
            GL20.glUseProgram(program);
            int mode = -1;
            if (hiz != null) {
                GL30.glBindBufferBase(STORAGE, 2, hiz.depth.buffer());
                GL20.glUniform2i(depthSize, hiz.depth.width(), hiz.depth.height());
                GL20.glUniformMatrix4fv(clip, false, hiz.clip);
            }
            GL20.glUniform4fv(planes, volume.planes);
            GL20.glUniform1i(planeCount, volume.count);
            GL30.glBindBufferBase(STORAGE, 1, buffer);
            int dispatches = 0;
            for (int i = 0; i < runs.size();) {
                var first = runs.get(i);
                var page = first.page();
                int nextMode = hiz == null ? 0 : first.depthMode();
                if (mode != nextMode) {
                    mode = nextMode;
                    GL20.glUniform1i(hizMode, mode);
                }
                GL30.glBindBufferBase(STORAGE, 0, page.poses.buffer);
                GL20.glUniform1i(boundsStart, page.poses.boundsStart());
                GL20.glUniform1i(references, page.instances.references);
                GL20.glUniform3f(region, (float)(page.origin.x() - volume.x), (float)-volume.y,
                        (float)(page.origin.z() - volume.z));
                if (hiz != null) {
                    var eye = hiz.camera;
                    GL20.glUniform3f(cameraRegion, (float)(page.origin.x() - eye.x), (float)-eye.y,
                            (float)(page.origin.z() - eye.z));
                }
                ranges.clear();
                do {
                    var run = runs.get(i++);
                    ranges.put(run.first()).put(mode != 0 ? -run.count() : run.count()).put(run.header()).put(runs.size() + run.matrix());
                } while (ranges.hasRemaining() && i < runs.size() && runs.get(i).page() == page
                        && (hiz == null || runs.get(i).depthMode() == mode));
                GL20.glUniform4iv(drawRanges, ranges.flip());
                GL43.glDispatchCompute(ranges.remaining() / 4, 1, 1);
                dispatches++;
            }
            GL42.glMemoryBarrier(GL42.GL_COMMAND_BARRIER_BIT | GL42.GL_TEXTURE_FETCH_BARRIER_BIT
                    | (copy ? GL42.GL_BUFFER_UPDATE_BARRIER_BIT : 0));
            return dispatches;
        } finally {
            if (hiz != null) pyramid.restore();
            input.restore();
            output.restore();
            GL15.glBindBuffer(STORAGE, previousStorage);
            GL20.glUseProgram(previous);
        }
    }

    private static final class Binding {
        final int index;
        int id;
        long start, bytes;
        Binding(int index) { this.index = index; }

        void capture() {
            id = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, index);
            if (id == 0) return;
            start = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, index);
            bytes = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, index);
        }

        void restore() {
            if (id == 0 || bytes == 0) GL30.glBindBufferBase(STORAGE, index, id);
            else GL30.glBindBufferRange(STORAGE, index, id, start, bytes);
        }
    }

    @Override public void close() { GL20.glDeleteProgram(program); }
}

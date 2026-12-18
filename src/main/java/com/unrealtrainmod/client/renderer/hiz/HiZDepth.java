/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.renderer.hiz;

import com.unrealtrainmod.client.ClientModelManager;
import com.unrealtrainmod.client.GpuTimeSpan;
import com.unrealtrainmod.client.renderer.instancing.InstanceBuffer;
import org.joml.Matrix4f;
import net.minecraft.world.phys.Vec3;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL41;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL45;

/** Current-view depth and commands. Never attach, resize or change the parameters of an Iris texture. */
public final class HiZDepth implements AutoCloseable {
    private static HiZDepth main, shadow;
    private static int frame;
    private final Matrix4f projection = new Matrix4f(), view = new Matrix4f();
    private Vec3 camera;
    private int builtFrame = -1, builtTexture, builtWidth, builtHeight, generation;
    private int nativeBase, instanceWords;

    public static int frame() { return frame; }
    public static void beginFrame() { frame++; }

    public static HiZDepth get(boolean shadowPass) throws IOException {
        var depth = shadowPass ? shadow : main;
        if (depth != null) return depth;
        depth = new HiZDepth();
        try {
            depth.initialize();
        } catch (IOException | RuntimeException | LinkageError failure) {
            depth.close();
            throw failure;
        }
        if (shadowPass) shadow = depth; else main = depth;
        return depth;
    }

    public static void clear() {
        if (main != null) main.close();
        if (shadow != null) shadow.close();
        main = shadow = null;
    }

    public static String source(String name) throws IOException {
        return read(name).replace("#include \"hiz_test.glsl\"", read("hiz_test.glsl"));
    }

    private static String read(String name) throws IOException {
        var id = ClientModelManager.id("shaders/core/" + name);
        try (var stream = Minecraft.getInstance().getResourceManager().getResourceOrThrow(id).open()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public int buffer() { return pyramid.buffer; }
    public int width() { return width; }
    public int height() { return height; }
    /** Shader inputs are checkable even when a pack's subsequent vertex transforms are not. */
    public static String checkProjection(int program, Matrix4f expected, Matrix4f scratch, float[] values) {
        int location = program <= 0 ? -1 : GL20.glGetUniformLocation(program, "iris_ProjMat");
        if (location < 0 && program > 0) location = GL20.glGetUniformLocation(program, "ProjMat");
        if (location < 0) return "missing_projection";
        GL20.glGetUniformfv(program, location, values);
        return expected.equals(scratch.set(values), 1e-6f) ? null : "shader_projection_mismatch";
    }

    /** A shared earlier depth is conservative only for the same main view and attachment. */
    public boolean capture(Matrix4f proj, Matrix4f modelView, GpuTimeSpan timer) {
        var position = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        if (this == main && builtFrame == frame && builtTexture == texture && width == builtWidth
                && height == builtHeight && projection.equals(proj) && view.equals(modelView)
                && position.equals(camera)) return false;
        builtFrame = -1;
        generation++;
        build(timer);
        projection.set(proj);
        view.set(modelView);
        camera = position;
        builtTexture = texture;
        builtWidth = width;
        builtHeight = height;
        builtFrame = frame;
        return true;
    }

    private static final int DRAW = GL30.GL_DRAW_FRAMEBUFFER;
    private static final int STORAGE = GL43.GL_SHADER_STORAGE_BUFFER;
    private final int[] viewport = new int[4];
    private final float[] range = new float[2];
    private final Binding pyramid = new Binding(0), queries = new Binding(1);
    private final int sampler = GL33.glGenSamplers();
    private int program, capacity, root;
    int width, height, texture, format, levels;

    private HiZDepth() {
        GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL45.glNamedBufferData(queries.buffer, Float.BYTES, GL15.GL_STREAM_READ);
    }

    private void initialize() throws IOException {
        program = GL41.glCreateShaderProgramv(GL43.GL_COMPUTE_SHADER, source("vehicle_hiz.comp"));
        if (program == 0 || GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == 0)
            throw new IllegalStateException(program == 0 ? "no program" : GL20.glGetProgramInfoLog(program));
    }

    private static int attachment(int key) {
        return GL30.glGetFramebufferAttachmentParameteri(DRAW, GL30.GL_DEPTH_ATTACHMENT, key);
    }

    // Called only after the material has applied its real draw target.
    public String check(boolean first) {
        return check(first, false);
    }

    int generation() { return generation; }

    String checkLight(int expected, boolean background) {
        if (generation != expected || builtFrame != frame || builtTexture != texture
                || builtWidth != width || builtHeight != height
                || !camera.equals(Minecraft.getInstance().gameRenderer.getMainCamera().getPosition()))
            return "stale_depth";
        return check(false, background);
    }

    private String check(boolean first, boolean allowEqual) {
        if (GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) == 0) return "default_fbo";
        if (attachment(GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) != GL11.GL_TEXTURE) return "no_depth_texture";
        int id = attachment(GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        if (!first && texture != id) return "depth_changed";
        if (attachment(GL30.GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL) != 0) return "depth_mip";
        if (!GL11.glIsEnabled(GL11.GL_DEPTH_TEST)) return "depth_test_off";
        int func = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        if (func != GL11.GL_LESS && func != GL11.GL_LEQUAL && !(allowEqual && func == GL11.GL_EQUAL)) return "depth_func";
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        GL11.glGetFloatv(GL11.GL_DEPTH_RANGE, range);
        if (range[0] != 0 || range[1] != 1) return "depth_range";
        if (first) {
            texture = id;
            if (GL11.glGetFloat(GL11.GL_DEPTH_CLEAR_VALUE) != 1
                    || GL11.glGetInteger(GL45.GL_CLIP_ORIGIN) != GL20.GL_LOWER_LEFT
                    || GL11.glGetInteger(GL45.GL_CLIP_DEPTH_MODE) != GL45.GL_NEGATIVE_ONE_TO_ONE) return "depth_convention";
            if (GL30.glCheckFramebufferStatus(DRAW) != GL30.GL_FRAMEBUFFER_COMPLETE) return "incomplete_fbo";
            if (GL45.glGetTextureParameteri(id, GL45.GL_TEXTURE_TARGET) != GL11.GL_TEXTURE_2D
                    || GL11.glGetInteger(GL13.GL_SAMPLE_BUFFERS) != 0) return "unsupported_texture";
            if (GL45.glGetTextureParameteri(id, GL12.GL_TEXTURE_BASE_LEVEL) != 0
                    || GL45.glGetTextureParameteri(id, GL33.GL_TEXTURE_SWIZZLE_R) != GL11.GL_RED
                    || GL45.glGetTextureParameteri(id, GL43.GL_DEPTH_STENCIL_TEXTURE_MODE) != GL11.GL_DEPTH_COMPONENT)
                return "depth_sampling";
            width = GL45.glGetTextureLevelParameteri(id, 0, GL11.GL_TEXTURE_WIDTH);
            height = GL45.glGetTextureLevelParameteri(id, 0, GL11.GL_TEXTURE_HEIGHT);
            format = GL45.glGetTextureLevelParameteri(id, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
            if (width < 1 || height < 1 || width > 8192 || height > 8192) return "depth_size";
        }
        if (viewport[0] != 0 || viewport[1] != 0 || viewport[2] != width || viewport[3] != height)
            return "viewport";
        return null;
    }

    private static int groups(int size) { return (size + 7) / 8; }

    private void build(GpuTimeSpan timer) {
        int w = groups(width), h = groups(height);
        root = 0;
        levels = 1;
        while (w > 1 || h > 1) {
            root += w * h;
            w = (w + 1) / 2;
            h = (h + 1) / 2;
            levels++;
        }
        int bytes = (root + 1) * 2 * Float.BYTES;
        if (bytes > capacity) {
            GL45.glNamedBufferData(pyramid.buffer, bytes, GL15.GL_STREAM_COPY);
            if (GL45.glGetNamedBufferParameteri(pyramid.buffer, GL15.GL_BUFFER_SIZE) != bytes)
                throw new IllegalStateException("Hi-Z pyramid allocation failed");
            capacity = bytes;
        }
        int unit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int oldTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int oldSampler = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
            GL33.glBindSampler(0, sampler);
            dispatch(0, 0, timer);
        } finally {
            GL33.glBindSampler(0, oldSampler);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, oldTexture);
            GL13.glActiveTexture(unit);
        }
    }

    void submit(VehicleHiZPotential.Sample sample, int frame) {
        GL45.glNamedBufferData(queries.buffer, sample.data, GL15.GL_STREAM_COPY);
        dispatch(2, (sample.data.length - 1) / 5, sample.slot.test);
        sample.slot.submit(queries.buffer, sample, frame);
    }

    int prepare(ByteBuffer commands, int count, VehicleHiZReadback slot, InstanceBuffer instances) {
        // Re-specify storage before each train. Earlier draws retain their own command data.
        int bytes = commands.remaining();
        if (instances == null) {
            GL45.glNamedBufferData(queries.buffer, commands, GL15.GL_STREAM_COPY);
        } else {
            nativeBase = count * VehicleHiZReadback.STRIDE;
            int vertexOffset = bytes;
            instanceWords = vertexOffset / Integer.BYTES;
            bytes = vertexOffset + instances.uploadedBytes();
            GL45.glNamedBufferData(queries.buffer, bytes, GL15.GL_STREAM_COPY);
            GL45.glNamedBufferSubData(queries.buffer, 0, commands);
            if (instances.uploadedBytes() > 0)
                GL45.glCopyNamedBufferSubData(instances.handle(), queries.buffer, 0, vertexOffset, instances.uploadedBytes());
        }
        if (GL45.glGetNamedBufferParameteri(queries.buffer, GL15.GL_BUFFER_SIZE) != bytes)
            throw new IllegalStateException("Hi-Z command allocation failed");
        dispatch(instances == null ? 3 : 4, count, slot == null ? null : slot.nextBatch());
        return slot == null ? -1 : slot.copyCommands(queries.buffer, count, commands);
    }

    int commandBuffer() { return queries.buffer; }

    void prepareLights(ByteBuffer data, int count, boolean indexed, VehicleHiZReadback slot) {
        GL45.glNamedBufferData(queries.buffer, data, GL15.GL_STREAM_COPY);
        if (GL45.glGetNamedBufferParameteri(queries.buffer, GL15.GL_BUFFER_SIZE) != data.remaining())
            throw new IllegalStateException("Light command allocation failed");
        dispatch(indexed ? 5 : 3, count, slot == null ? null : slot.lightTest);
        if (slot != null) slot.copyLights(queries.buffer, count);
    }

    void draw(int first, int count, boolean indexed) {
        if (indexed) {
            long header = nativeBase + 20L * first;
            if (count == 1) GL40.glDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT, header);
            else GL43.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_INT, header, count, 20);
        } else {
            long offset = (long) first * VehicleHiZReadback.STRIDE;
            if (count == 1) GL40.glDrawArraysIndirect(GL11.GL_TRIANGLES, offset);
            else GL43.glMultiDrawArraysIndirect(GL11.GL_TRIANGLES, offset, count, VehicleHiZReadback.STRIDE);
        }
    }

    private void dispatch(int stage, int count, GpuTimeSpan timer) {
        int previous = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int storage = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
        pyramid.bind();
        queries.bind();
        try (var time = timer == null ? null : timer.begin()) {
            GL20.glUseProgram(program);
            GL20.glUniform2i(1, width, height);
            if (stage == 0) {
                int w = groups(width), h = groups(height);
                GL20.glUniform1i(0, 0);
                GL43.glDispatchCompute(w, h, 1);
                GL42.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);
                GL20.glUniform1i(0, 1);
                for (int offset = 0; offset < root;) {
                    GL20.glUniform2i(1, w, h);
                    GL20.glUniform1i(2, offset);
                    offset += w * h;
                    w = (w + 1) / 2;
                    h = (h + 1) / 2;
                    GL43.glDispatchCompute(groups(w), groups(h), 1);
                    GL42.glMemoryBarrier(GL43.GL_SHADER_STORAGE_BARRIER_BIT);
                }
            } else {
                GL20.glUniform1i(0, stage);
                GL20.glUniform1i(2, stage == 4 ? instanceWords : root);
                GL20.glUniform1i(3, count);
                GL43.glDispatchCompute(Math.max(1, (count + 63) / 64), 1, 1);
                GL42.glMemoryBarrier(GL42.GL_BUFFER_UPDATE_BARRIER_BIT | (stage >= 3 ? GL42.GL_COMMAND_BARRIER_BIT : 0)
                        | (stage == 4 ? GL42.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT : 0));
            }
        } finally {
            queries.restore();
            pyramid.restore();
            GL15.glBindBuffer(STORAGE, storage);
            GL20.glUseProgram(previous);
        }
    }

    private static final class Binding {
        final int index, buffer = GL45.glCreateBuffers();
        int previous;
        long start, size;

        Binding(int index) { this.index = index; }

        void bind() {
            previous = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, index);
            if (previous != 0) {
                start = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, index);
                size = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, index);
            }
            GL30.glBindBufferBase(STORAGE, index, buffer);
        }

        void restore() {
            if (previous == 0 || size == 0) GL30.glBindBufferBase(STORAGE, index, previous);
            else GL30.glBindBufferRange(STORAGE, index, previous, start, size);
        }
    }

    @Override public void close() {
        GL15.glDeleteBuffers(pyramid.buffer);
        GL15.glDeleteBuffers(queries.buffer);
        GL33.glDeleteSamplers(sampler);
        if (program != 0) GL20.glDeleteProgram(program);
    }
}

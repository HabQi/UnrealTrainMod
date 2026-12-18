/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.compat.iris;

import com.google.gson.JsonParser;
import com.mojang.blaze3d.shaders.Program;
import com.unrealtrainmod.client.track.RailInstanceBuffer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceProvider;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A private ExtendedShader per resolved Iris program, view and batching method. */
public final class IrisBatchProgram {
    public static final boolean ENABLED = RailInstanceBuffer.ENABLED
            || IrisVehicleBatch.SHADOW_ENABLED || IrisVehicleBatch.MAIN_ENABLED
            || IrisVehicleInstances.MAIN_ENABLED || IrisVehicleInstances.SHADOW_ENABLED;
    public interface Template { Object[] unrealtrainmod$batchInputs(); }
    private static final Logger LOGGER = LoggerFactory.getLogger("UnrealTrainMod/IrisRail");
    private static final Logger VEHICLE_LOGGER = LoggerFactory.getLogger("UnrealTrainMod/Iris");
    private record Key(ShaderInstance original, boolean shadow, boolean vehicle, boolean instances) {}
    private static final Map<Key, IrisBatchProgram> PROGRAMS = new HashMap<>();
    private static IrisBatchProgram lastRail;
    private static int sequence;
    // ExtendedShader links synchronously on the render thread, inside its superclass constructor.
    private record LinkBindings(String name, Map<String, Integer> slots) {}
    private static LinkBindings pendingLink;

    private final Key key;
    private final Object pipeline;
    ShaderInstance shader;
    private int poses, first, stride, lights;
    private int vehicleViews, vehicleInverses, vehicleLights;
    private String fallback;
    private int poseUnit = -1, lightUnit = -1;
    private boolean validated;
    boolean railBaseInstance;

    static IrisBatchProgram resolve(ShaderInstance original) {
        boolean shadow = IrisCompat.shadowPass();
        if (RailInstanceBuffer.OPTIMIZE && lastRail != null && lastRail.key.original == original
                && lastRail.key.shadow == shadow) return lastRail;
        return lastRail = PROGRAMS.computeIfAbsent(new Key(original, shadow, false, false), IrisBatchProgram::new);
    }

    static IrisBatchProgram vehicle(ShaderInstance original, boolean shadow, boolean instances) {
        return PROGRAMS.computeIfAbsent(new Key(original, shadow, true, instances), IrisBatchProgram::new);
    }

    String fallback() { return fallback; }

    private IrisBatchProgram(Key key) {
        this.key = key;
        Object[] inputs = key.original instanceof Template t ? t.unrealtrainmod$batchInputs() : null;
        pipeline = inputs == null ? null : inputs[11];
        long start = System.nanoTime();
        String reason = "unsupported_program";
        try {
            if (inputs == null || !GL.getCapabilities().OpenGL33) throw new IllegalArgumentException("no compatible template");
            if (key.vehicle && !key.instances && !GL.getCapabilities().GL_ARB_shader_draw_parameters) {
                reason = "draw_parameters_unavailable";
                throw new IllegalArgumentException("GL_ARB_shader_draw_parameters unavailable");
            }
            var resources = (ResourceProvider)inputs[0];
            String prefix = !key.vehicle ? "utm_rail_" : key.instances ? "utm_vehicle_instances_"
                    : key.shadow ? "utm_shadow_" : "utm_vehicle_";
            String name;
            do { name = prefix + (++sequence); }
            while (Program.Type.VERTEX.getPrograms().containsKey(name) || Program.Type.FRAGMENT.getPrograms().containsKey(name));
            for (String stage : new String[]{"gsh", "tcs", "tes"}) {
                if (resources.getResource(location(name, stage)).isPresent()) throw new IllegalArgumentException(stage);
            }
            var json = JsonParser.parseString(read(resources, name, "json")).getAsJsonObject();
            json.addProperty("vertex", name);
            json.addProperty("fragment", name);
            String sourceText = read(resources, name, "vsh");
            var transform = new IrisBatchVertex(sourceText);
            railBaseInstance = !key.vehicle && RailInstanceBuffer.MDI && GL.getCapabilities().OpenGL43
                    && GL.getCapabilities().GL_ARB_shader_draw_parameters;
            reason = "variant_compile_failed";
            String candidate;
            try {
                candidate = key.vehicle ? transform.transformVehicle(key.instances) : transform.transformRail(railBaseInstance);
                checkVertex(candidate);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                if (!railBaseInstance) throw failure;
                railBaseInstance = false;
                LOGGER.warn("Iris rail MDI unavailable, retrying single draws: {}", failure.toString());
                candidate = new IrisBatchVertex(sourceText).transformRail(false);
                checkVertex(candidate);
            }
            String vertex = candidate;
            ResourceProvider copy = id -> resources.getResource(id).map(source -> {
                String path = id.getPath();
                if (path.endsWith(".vsh")) return text(source, vertex);
                if (path.endsWith(".json")) return text(source, json.toString());
                return source;
            });
            reason = "binding_unavailable";
            var slots = attributeSlots(key.original.getId());
            reason = "variant_compile_failed";
            var args = inputs.clone();
            args[0] = copy;
            args[1] = name;
            // Use the same Iris setup callbacks, FBOs, blend overrides and custom uniforms. The two
            // Minecraft stage names must both be private, including the unchanged fragment source.
            var constructors = key.original.getClass().getConstructors();
            if (constructors.length != 1) throw new IllegalStateException("unexpected ExtendedShader constructors");
            pendingLink = new LinkBindings(name, slots);
            try {
                shader = (ShaderInstance)constructors[0].newInstance(args);
            } finally {
                pendingLink = null;
                if (shader == null) {
                    discardStage(Program.Type.VERTEX, name);
                    discardStage(Program.Type.FRAGMENT, name);
                }
            }
            int id = shader.getId();
            if (GL20.glGetProgrami(id, GL20.GL_LINK_STATUS) == 0) throw new IllegalStateException(GL20.glGetProgramInfoLog(id));
            reason = "binding_unavailable";
            verifyAttributes(slots, id);
            if (key.vehicle) {
                reason = "incompatible_uniforms";
                vehicleViews = GL20.glGetUniformLocation(id, "utmPoseBatchViews[0]");
                vehicleInverses = GL20.glGetUniformLocation(id, "utmPoseBatchInverses[0]");
                vehicleLights = GL20.glGetUniformLocation(id, "utmPoseBatchLights[0]");
                // A fragment stage depending on the per-part pose cannot share this draw.
                if (vehicleViews < 0 || GL20.glGetUniformLocation(id, "iris_ModelViewMat") >= 0
                        || GL20.glGetUniformLocation(id, "iris_NormalMat") >= 0
                        || GL20.glGetUniformLocation(id, "iris_ModelViewMatInverse") >= 0
                        || (vehicleLights < 0 && GL20.glGetAttribLocation(key.original.getId(), "iris_UV2") >= 0)) {
                    throw new IllegalStateException("incompatible vehicle uniforms");
                }
                VEHICLE_LOGGER.info("Iris vehicle {} {} original={} variant={} buildUs={} inverse={} light={} attributes={}",
                        key.shadow ? "shadow" : "main", key.instances ? "instances" : "batch", key.original.getName(), name, (System.nanoTime() - start) / 1000,
                        vehicleInverses >= 0, vehicleLights >= 0, slots);
                return;
            }
            poses = GL20.glGetUniformLocation(id, "utmRailPoses");
            first = GL20.glGetUniformLocation(id, "utmRailFirst");
            stride = GL20.glGetUniformLocation(id, "utmRailStride");
            lights = GL20.glGetUniformLocation(id, "utmRailLights");
            if (poses < 0 || first < 0 || (stride < 0) != (lights < 0)
                    || (lights < 0 && GL20.glGetAttribLocation(key.original.getId(), "iris_UV2") >= 0)) {
                throw new IllegalStateException("instance uniforms");
            }
            LOGGER.info("Iris rail instances [{}] original={} variant={} buildUs={} lightTable={} attributes={}",
                    view(), key.original.getName(), name, (System.nanoTime() - start) / 1000, lights >= 0, slots);
        } catch (ReflectiveOperationException | IOException | RuntimeException | LinkageError failure) {
            disable(reason, failure);
        }
    }

    private static ResourceLocation location(String name, String extension) {
        return ResourceLocation.withDefaultNamespace("shaders/core/" + name + "." + extension);
    }

    private static String read(ResourceProvider provider, String name, String extension) throws IOException {
        try (var stream = provider.getResourceOrThrow(location(name, extension)).open()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Resource text(Resource source, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return new Resource(source.source(), () -> new ByteArrayInputStream(bytes));
    }

    // A failed Minecraft stage compilation can throw before its GL handle reaches the Program cache.
    // Reject invalid generated source with a disposable handle before entering the Iris constructor.
    private static void checkVertex(String source) {
        int handle = GL20.glCreateShader(GL20.GL_VERTEX_SHADER);
        if (handle == 0) throw new IllegalStateException("vertex shader allocation");
        try {
            GL20.glShaderSource(handle, source);
            GL20.glCompileShader(handle);
            if (GL20.glGetShaderi(handle, GL20.GL_COMPILE_STATUS) == 0) {
                throw new IllegalStateException(GL20.glGetShaderInfoLog(handle));
            }
        } finally {
            GL20.glDeleteShader(handle);
        }
    }

    private static void discardStage(Program.Type type, String name) {
        var stage = type.getPrograms().get(name);
        if (stage != null) stage.close();
    }

    private static Map<String, Integer> attributeSlots(int original) {
        var slots = new LinkedHashMap<String, Integer>();
        try (var stack = MemoryStack.stackPush()) {
            var size = stack.mallocInt(1);
            var type = stack.mallocInt(1);
            int count = GL20.glGetProgrami(original, GL20.GL_ACTIVE_ATTRIBUTES);
            for (int i = 0; i < count; i++) {
                String name = GL20.glGetActiveAttrib(original, i, size, type);
                if (name.startsWith("gl_") || name.equals("iris_UV2")) continue;
                int location = GL20.glGetAttribLocation(original, name);
                if (location < 0) throw new IllegalStateException("missing original attribute " + name);
                slots.put(name, location);
            }
        }
        return slots;
    }

    /** Preserve driver-assigned inputs such as mc_Entity even when UV2 no longer occupies a slot. */
    public static void bindBeforeLink(ShaderInstance target) {
        var link = pendingLink;
        if (link == null || !link.name.equals(target.getName())) return;
        int id = target.getId();
        link.slots.forEach((name, slot) -> GL20.glBindAttribLocation(id, slot, name));
    }

    private static void verifyAttributes(Map<String, Integer> slots, int variant) {
        for (var entry : slots.entrySet()) {
            int actual = GL20.glGetAttribLocation(variant, entry.getKey());
            if (actual != entry.getValue()) {
                throw new IllegalStateException("attribute " + entry.getKey()
                        + " originalSlot=" + entry.getValue() + " variantSlot=" + actual);
            }
        }
        if (GL20.glGetAttribLocation(variant, "iris_Position") < 0
                || GL20.glGetAttribLocation(variant, "iris_UV2") >= 0) throw new IllegalStateException("vertex layout");
    }

    /** Iris assigns its samplers on the first apply. Do not assume a reserved texture unit is free. */
    private void assignUnits() {
        int id = shader.getId();
        boolean[] used = new boolean[GL11.glGetInteger(GL20.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS)];
        try (var stack = MemoryStack.stackPush()) {
            var size = stack.mallocInt(1);
            var type = stack.mallocInt(1);
            int count = GL20.glGetProgrami(id, GL20.GL_ACTIVE_UNIFORMS);
            for (int i = 0; i < count; i++) {
                String name = GL20.glGetActiveUniform(id, i, size, type);
                int t = type.get(0);
                // Core sampler enums, including integral, buffer, cube-array and multisample types.
                if (!(t >= 0x8B5D && t <= 0x8B64 || t >= 0x8DC0 && t <= 0x8DC5 || t >= 0x8DC9 && t <= 0x8DD8
                        || t >= 0x900C && t <= 0x900F || t >= 0x9108 && t <= 0x910D)) continue;
                if (name.equals("utmRailLights") || name.equals("utmRailPoses")) continue;
                if (size.get(0) != 1) throw new IllegalStateException("sampler array");
                used[GL20.glGetUniformi(id, GL20.glGetUniformLocation(id, name))] = true;
            }
        }
        for (int i = used.length - 1; i >= 3; i--) {
            if (used[i]) continue;
            if (poseUnit < 0) poseUnit = i;
            else lightUnit = i;
            if (lights < 0 || lightUnit >= 0) return;
        }
        throw new IllegalStateException("no free rail samplers");
    }

    void draw(IrisGeometryCache.Mesh mesh, RailInstanceBuffer page, int start, int count,
              RailInstanceBuffer.Indirect indirect, RailInstanceBuffer.Binding binding, boolean applied) {
        if ((!validated || applied || com.unrealtrainmod.client.RenderDiagnostics.sampling())
                && GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) != shader.getId())
            throw new IllegalStateException("program mismatch");
        if (poseUnit < 0) assignUnits();
        binding.bind(page, poseUnit, lightUnit, indirect);
        binding.uniforms(shader.getId(), poses, first, stride, lights, poseUnit, lightUnit,
                indirect == null ? start : indirect.first(), mesh.vertices);
        submit(mesh, count, indirect, binding);
    }

    void prepareVehicle(IrisVehicleBatch batch, int count, IrisRenderStats.MainBatches stats) {
        if (!validated && GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) != shader.getId()) {
            throw new IllegalStateException("program mismatch");
        }
        batch.upload(count, vehicleViews, vehicleInverses, vehicleLights, stats);
        validate();
        validated = true;
    }

    private void validate() {
        if (!validated) {
            GL20.glValidateProgram(shader.getId());
            if (GL20.glGetProgrami(shader.getId(), GL20.GL_VALIDATE_STATUS) == 0) {
                throw new IllegalStateException(GL20.glGetProgramInfoLog(shader.getId()));
            }
            if (GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("incomplete framebuffer");
            }
        }
    }

    private void submit(IrisGeometryCache.Mesh mesh, int count, RailInstanceBuffer.Indirect indirect,
                        RailInstanceBuffer.Binding binding) {
        validate();
        long startDraw = binding.startDraw();
        if (indirect != null) indirect.draw(false);
        else GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, 0, mesh.vertices, count);
        binding.endDraw(startDraw, indirect != null);
        if (!validated) {
            validated = true;
            LOGGER.info("Iris rail instances [{}] submitted variant={} candidates={} vertices={} indirect={}",
                    view(), shader.getName(), count, mesh.vertices, indirect != null);
        }
    }

    private String view() { return key.shadow ? "shadow" : "world"; }

    void disable(String reason, Throwable failure) {
        fallback = reason;
        while (failure instanceof java.lang.reflect.InvocationTargetException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        if (key.vehicle) {
            VEHICLE_LOGGER.warn("Iris vehicle {} {} original={} fallback={} detail={}",
                    key.shadow ? "shadow" : "main", key.instances ? "instances" : "batch", key.original.getName(), reason, failure.toString());
        } else {
            LOGGER.warn("Iris rail instances [{}] original={} fallback={} detail={}",
                    view(), key.original.getName(), reason, failure.toString());
        }
        close();
    }

    private void close() {
        if (shader != null) { shader.close(); shader = null; }
    }

    public static void release(Object pipeline) {
        lastRail = null;
        PROGRAMS.values().removeIf(program -> {
            if (program.pipeline != null && program.pipeline != pipeline) return false;
            program.close();
            return true;
        });
    }
}

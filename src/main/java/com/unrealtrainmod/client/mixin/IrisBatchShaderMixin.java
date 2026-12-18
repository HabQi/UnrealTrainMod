/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.mixin;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.unrealtrainmod.client.compat.iris.IrisBatchProgram;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.server.packs.resources.ResourceProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keep the resolved inputs on their owning shader. Never change Iris's patch cache or shader map. */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.programs.ExtendedShader", remap = false)
public abstract class IrisBatchShaderMixin implements IrisBatchProgram.Template {
    @Unique private Object[] unrealtrainmod$batchTemplate;

    // ProgramManager links immediately after this call, before Iris caches any uniform locations.
    @Inject(method = "attachToProgram()V", at = @At("RETURN"), require = 0)
    private void unrealtrainmod$bindBatchAttributes(CallbackInfo callback) {
        if (IrisBatchProgram.ENABLED) IrisBatchProgram.bindBeforeLink((ShaderInstance)(Object)this);
    }

    @Inject(method = "<init>(Lnet/minecraft/server/packs/resources/ResourceProvider;Ljava/lang/String;"
            + "Lcom/mojang/blaze3d/vertex/VertexFormat;ZLnet/irisshaders/iris/gl/framebuffer/GlFramebuffer;"
            + "Lnet/irisshaders/iris/gl/framebuffer/GlFramebuffer;Lnet/irisshaders/iris/gl/blending/BlendModeOverride;"
            + "Lnet/irisshaders/iris/gl/blending/AlphaTest;Ljava/util/function/Consumer;Ljava/util/function/BiConsumer;"
            + "ZLnet/irisshaders/iris/pipeline/IrisRenderingPipeline;Ljava/util/List;"
            + "Lnet/irisshaders/iris/uniforms/custom/CustomUniforms;)V", at = @At("RETURN"), require = 0)
    private void unrealtrainmod$captureBatchTemplate(ResourceProvider resources, String name, VertexFormat format,
            boolean tessellation, @Coerce Object before, @Coerce Object after, @Coerce Object blend,
            @Coerce Object alpha, Consumer<?> uniforms, BiConsumer<?, ?> samplers, boolean intensity,
            @Coerce Object pipeline, List<?> overrides, @Coerce Object custom, CallbackInfo callback) {
        if (IrisBatchProgram.ENABLED && !tessellation && !name.startsWith("utm_rail_") && !name.startsWith("utm_shadow_")
                && !name.startsWith("utm_vehicle_") && format.getElementAttributeNames().contains("iris_Entity")) {
            unrealtrainmod$batchTemplate = new Object[]{resources, name, format, false, before, after, blend, alpha,
                    uniforms, samplers, intensity, pipeline, overrides, custom};
        }
    }

    @Override public Object[] unrealtrainmod$batchInputs() { return unrealtrainmod$batchTemplate; }
}

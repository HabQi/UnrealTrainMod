/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client.track;

import com.unrealtrainmod.client.ModelUploads;
import com.unrealtrainmod.client.compat.iris.IrisCompat;
import com.unrealtrainmod.client.compat.iris.IrisDrawScope;
import com.unrealtrainmod.client.compat.iris.IrisGeometryCache;
import com.unrealtrainmod.model.IndexedMesh;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL31;

/** One authored mesh per backend generation. The existing geometry caches own both kinds of VBO. */
final class RailPageSource {
    final IndexedMesh mesh;
    final int references, lightStride, pageModules;
    final SharedRailPart nativePart;
    IrisGeometryCache.Mesh extended;
    final boolean iris, culling;
    private String worldFailure, shadowFailure;
    private long requested = -1;
    boolean ready;
    String fallback;

    RailPageSource(IndexedMesh mesh, boolean iris) {
        this.mesh = mesh;
        this.iris = iris;
        references = mesh.indices().length;
        lightStride = iris ? references : mesh.colors().length;
        nativePart = iris ? null : ClientRailModelManager.INSTANCE.sharedPart(mesh);
        int capacity = GL.getCapabilities().OpenGL33 ? GL11.glGetInteger(GL31.GL_MAX_TEXTURE_BUFFER_SIZE) : 0;
        culling = RailGpuCulling.enabled();
        int stride = RailInstanceBuffer.STRIDE + (culling ? RailInstanceBuffer.BOUNDS_BYTES : 0);
        pageModules = Math.min(ModelUploads.SLICE_BYTES / stride,
                Math.min(capacity / Math.max(stride / 16, lightStride), TrackStaticBuffers.MAX_REFERENCES / references));
    }

    void request(long view, TrackRenderStats stats) {
        if (requested == view) return;
        requested = view;
        ready = false;
        fallback = iris && IrisCompat.shadowPass() ? shadowFailure : worldFailure;
        if (!RailInstanceBuffer.ENABLED) fallback = "disabled";
        else if (pageModules == 0) fallback = "buffer_capacity";
        if (fallback != null) return;
        if (iris) {
            if (!IrisDrawScope.railInstancesAvailable()) {
                fallback = "iris_program";
                return;
            }
            extended = IrisGeometryCache.requestStatic(mesh, 0, references);
            ready = extended != null && extended.ready();
            if (!ready && !IrisGeometryCache.waiting(mesh, 0, references, false)) fallback = "iris_geometry";
        } else if (RailInstanceShader.shader() == null) {
            fallback = "native_shader";
        } else if (nativePart.ready(stats)) {
            ready = nativePart.gpu != null;
            if (!ready) fallback = "native_geometry";
        }
    }

    long residentBytes() {
        boolean resident = iris ? extended != null && extended.ready() : nativePart.gpu != null;
        return resident ? geometryBytes() : 0;
    }

    long geometryBytes() {
        if (iris) return (long)references * IrisCompat.entityVertexSize();
        return (long)mesh.colors().length
                * com.unrealtrainmod.client.StaticModelShader.FORMAT.getVertexSize() + (long)references * Integer.BYTES;
    }

    void rejectDraw() {
        if (iris && IrisCompat.shadowPass()) shadowFailure = "shadow_draw";
        else worldFailure = "world_draw";
    }

    void rejectPage() {
        worldFailure = shadowFailure = "page_upload";
    }
}

/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.client;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

/** Reusable timestamp pair. Read only once the enclosing range has completed. */
public final class GpuTimeSpan implements AutoCloseable {
    private final int start = GL15.glGenQueries(), end = GL15.glGenQueries();

    public GpuTimeSpan begin() {
        GL33.glQueryCounter(start, GL33.GL_TIMESTAMP);
        return this;
    }

    @Override public void close() { GL33.glQueryCounter(end, GL33.GL_TIMESTAMP); }

    public boolean ready() {
        return GL15.glGetQueryObjecti(end, GL15.GL_QUERY_RESULT_AVAILABLE) != GL11.GL_FALSE;
    }

    public long nanos() {
        return GL33.glGetQueryObjecti64(end, GL15.GL_QUERY_RESULT)
                - GL33.glGetQueryObjecti64(start, GL15.GL_QUERY_RESULT);
    }

    public void release() {
        GL15.glDeleteQueries(start);
        GL15.glDeleteQueries(end);
    }
}

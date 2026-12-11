/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

/** Immutable CPU source retained across GPU backend changes. */
abstract class TrackStaticMesh implements TrackRenderMesh {
    enum PageDomain { FIXED, FIXED_TURNOUT, CUSTOM_TURNOUT, ENDPOINT,
        REDUCED_TRACK, REDUCED_TURNOUT, REDUCED_CUSTOM_TURNOUT, REDUCED_ENDPOINT }
    PageDomain pageDomain() { return PageDomain.FIXED; }
    abstract long triangleCount();
    abstract void register(TrackStaticBuffers buffers, int structure);

    @Override public final void close() {
        TrackStaticBuffers.WORLD.remove(this);
        NativeTurnoutLoading.forget(this);
    }
}

/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.track;

/** Immutable CPU source retained across GPU backend changes. */
abstract class TrackStaticMesh implements TrackRenderMesh {
    enum PageDomain { FIXED, FIXED_TURNOUT, CUSTOM_TURNOUT, ENDPOINT,
        REDUCED_TRACK, DISTANT_TRACK, REDUCED_TURNOUT, DISTANT_TURNOUT, REDUCED_CUSTOM_TURNOUT, DISTANT_CUSTOM_TURNOUT, REDUCED_ENDPOINT;

        boolean nativeFixed() {
            return this == FIXED_TURNOUT || this == REDUCED_TURNOUT || this == DISTANT_TURNOUT;
        }

        boolean endpoint() { return this == ENDPOINT || this == REDUCED_ENDPOINT; }
        boolean nativeTurnout() { return nativeFixed() || endpoint(); }

        int trackTier() {
            return switch (this) {
                case DISTANT_TRACK, DISTANT_TURNOUT, DISTANT_CUSTOM_TURNOUT -> 2;
                case REDUCED_TRACK, REDUCED_TURNOUT, REDUCED_CUSTOM_TURNOUT, REDUCED_ENDPOINT -> 1;
                default -> 0;
            };
        }
    }
    PageDomain pageDomain() { return PageDomain.FIXED; }
    abstract long triangleCount();
    abstract void register(TrackStaticBuffers buffers, int structure);

    @Override public final void close() {
        TrackStaticBuffers.WORLD.remove(this);
        NativeTurnoutLoading.forget(this);
    }
}

// Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only
float visibilityTest(vec4 rect, float nearest, ivec2 extent) {
    // Keep a two-pixel guard for rounding and subpixel jitter. Never clip an uncertain box.
    ivec2 lo = ivec2(floor(rect.xy * extent)) - 2;
    ivec2 hi = ivec2(ceil(rect.zw * extent)) + 2;
    if (any(lessThan(lo, ivec2(0))) || any(greaterThanEqual(hi, extent))) {
        return -1.0;
    }
    lo /= 8;
    hi /= 8;
    ivec2 size = (extent + 7) / 8;
    int base = 0;
    while (any(greaterThan(hi - lo, ivec2(3)))) {
        base += size.x * size.y;
        size = (size + 1) / 2;
        lo /= 2;
        hi /= 2;
    }
    float farthest = 0.0;
    for (int y = lo.y; y <= hi.y; ++y) for (int x = lo.x; x <= hi.x; ++x)
        farthest = max(farthest, tiles[base + y * size.x + x].x);
    return nearest > farthest + 0.00001 ? 1.0 : 0.0;
}

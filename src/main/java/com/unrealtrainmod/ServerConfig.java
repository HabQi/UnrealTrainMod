/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class ServerConfig {
    public static final ModConfigSpec.IntValue CHUNK_NOTIFICATION_DISTANCE;
    public static final ModConfigSpec.IntValue CHUNK_WAIT_TIMEOUT_TICKS;
    public static final ModConfigSpec SPEC;

    static {
        var builder = new ModConfigSpec.Builder();
        builder.push("train");
        CHUNK_NOTIFICATION_DISTANCE = option(builder, "chunkNotificationDistance", 48, 1, 256,
                "Distance in blocks from a visible car for chunk wait and restart messages.");
        CHUNK_WAIT_TIMEOUT_TICKS = option(builder, "chunkWaitTimeoutTicks", 600, 1, 12000,
                "Normal simulation ticks to wait before cancelling an automatic restart.");
        builder.pop();
        SPEC = builder.build();
    }

    private static ModConfigSpec.IntValue option(ModConfigSpec.Builder builder, String name, int value,
                                                int min, int max, String description) {
        return builder.comment(description).translation("unrealtrainmod.configuration." + name)
                .defineInRange(name, value, min, max);
    }

    private ServerConfig() {}
}

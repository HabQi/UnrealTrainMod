/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod;

import net.neoforged.neoforge.common.ModConfigSpec;

public final class ServerConfig {
    public static final ModConfigSpec.IntValue CHUNK_ACTIVATION_DISTANCE;
    public static final ModConfigSpec.IntValue CHUNK_RELEASE_DELAY_TICKS;
    public static final ModConfigSpec.IntValue CHUNK_OPERATION_TICKS;
    public static final ModConfigSpec.IntValue MISSING_MEMBER_GRACE_TICKS;
    public static final ModConfigSpec.IntValue CHUNK_WAIT_TIMEOUT_TICKS;
    public static final ModConfigSpec.IntValue MAX_CHUNKS_PER_TRAIN;
    public static final ModConfigSpec.IntValue MAX_CHUNKS_PER_LEVEL;
    public static final ModConfigSpec.IntValue CHUNK_LOOKAHEAD_DISTANCE;
    public static final ModConfigSpec SPEC;

    static {
        var builder = new ModConfigSpec.Builder();
        builder.push("train");
        CHUNK_ACTIVATION_DISTANCE = option(builder, "chunkActivationDistance", 48, 1, 256,
                "Distance in blocks from any loaded car for player activation and consist recovery.");
        CHUNK_RELEASE_DELAY_TICKS = option(builder, "chunkReleaseDelayTicks", 200, 10, 12000,
                "Ticks to retain a train's footprint after its last activation. Players are checked every 10 ticks.");
        CHUNK_OPERATION_TICKS = option(builder, "chunkOperationTicks", 200, 20, 12000,
                "Ticks to keep temporary tickets after a manual operation requests loading. Retry the action manually.");
        MISSING_MEMBER_GRACE_TICKS = option(builder, "missingMemberGraceTicks", 40, 1, 1200,
                "Ticks to wait for missing vehicles after all expected entity data has loaded.");
        CHUNK_WAIT_TIMEOUT_TICKS = option(builder, "chunkWaitTimeoutTicks", 600, 1, 12000,
                "Normal simulation ticks to wait before cancelling an automatic restart.");
        MAX_CHUNKS_PER_TRAIN = option(builder, "maxChunksPerTrain", 128, 1, 1024,
                "Maximum unique ticket targets per consist, including recovery, operations and lookahead.");
        MAX_CHUNKS_PER_LEVEL = option(builder, "maxChunksPerLevel", 512, 1, 4096,
                "Maximum unique ticket targets across all trains in one dimension. Shared chunks count once.");
        CHUNK_LOOKAHEAD_DISTANCE = option(builder, "chunkLookaheadDistance", 64, 0, 256,
                "Blocks to preload along the route. Zero disables lookahead but still allows waiting and restarting.");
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

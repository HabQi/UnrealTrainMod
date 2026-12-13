/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm.script;

import com.unrealtrainmod.client.track.ClientTrackCache;
import com.unrealtrainmod.wiring.ConnectorData;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;

/** Keep a stable script key across frames, including while the wrench previews a new pose. */
public final class ConnectorScriptTile extends WireScriptViews.Tile {
    private final World world;
    private final WireScriptViews.State state;

    ConnectorScriptTile(ConnectorData node, World world, WireScriptViews.State state) {
        super(node, 0);
        this.world = world;
        this.state = state;
    }

    public World func_145831_w() { return world; }
    public World getWorld() { return world; }
    public Position func_174877_v() { return getPos(); }
    public Position getPos() { return new Position(getX(), getY(), getZ()); }
    public WireScriptViews.State getResourceState() { return state; }

    public record Position(int x, int y, int z) {
        public int func_177958_n() { return x; }
        public int func_177956_o() { return y; }
        public int func_177952_p() { return z; }
        public int getX() { return x; }
        public int getY() { return y; }
        public int getZ() { return z; }
    }

    /** A coordinate lookup only. Editor-local coordinates must never probe the player's world. */
    public static final class World {
        private record Query(BlockPos start, int minimumY) {}
        private final boolean live;
        private final Map<Query, RailScriptTile> rails = new HashMap<>();
        private long revision;

        World(boolean live) { this.live = live; }

        RailScriptTile railBelow(BlockPos pos, int lowerLimit) {
            if (!live) return null;
            var tracks = ClientTrackCache.INSTANCE;
            if (revision != tracks.railRevision()) {
                close();
                revision = tracks.railRevision();
            }
            var query = new Query(pos, lowerLimit);
            if (rails.containsKey(query)) return rails.get(query);
            var geometry = tracks.railBelow(pos, lowerLimit);
            RailScriptTile rail = null;
            if (geometry != null) {
                rail = new RailScriptTile("");
                var p = geometry.sample(0).position();
                rail.bind(geometry, BlockPos.containing(p.x(), p.y(), p.z()));
            }
            rails.put(query, rail);
            return rail;
        }

        void close() {
            for (var rail : rails.values()) if (rail != null) rail.close();
            rails.clear();
        }
    }
}

/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.sound.VehicleSoundSequence;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** RTM one-shot events and optional scripted movement sounds. */
public record RtmVehicleSounds(VehicleSoundSequence horn, VehicleSoundSequence brakeRelease,
                               VehicleSoundSequence brakeRelease2, VehicleSoundSequence doorOpen,
                               VehicleSoundSequence doorClose,
                               List<Announcement> announcements, Movement movement) {
    public record Announcement(String name, VehicleSoundSequence sound) {}

    /** Client ticks share resolved tracks and misses for this definition, never the playing voices. */
    public static final class Movement {
        private final PackageAsset script;
        private final String prefix;
        private final RtmSoundResources resources;
        private final Map<String, Optional<VehicleSoundSequence>> tracks = new HashMap<>();

        private Movement(PackageAsset script, String prefix, RtmSoundResources resources) {
            this.script = script;
            this.prefix = prefix;
            this.resources = resources;
        }

        public PackageAsset script() { return script; }

        public VehicleSoundSequence track(String id) {
            return tracks.computeIfAbsent(id, key -> Optional.ofNullable(
                    resolve(key, resources, prefix, script, true, MOVEMENT_DISTANCE))).orElse(null);
        }
    }

    public static final int MOVEMENT_DISTANCE = 64;
    public static final int ANNOUNCEMENT_DISTANCE = 48;
    private static final int HORN_DISTANCE = 64;
    private static final int LOCAL_DISTANCE = 32;

    public boolean playableAnnouncement(int index) {
        return index >= 0 && index < announcements.size() && announcements.get(index).sound() != null;
    }

    public int selectedAnnouncement(int index) {
        return playableAnnouncement(index) ? index : stepAnnouncement(-1, 1);
    }

    /** Traverse the original indices while skipping missing audio. */
    public int stepAnnouncement(int from, int direction) {
        int count = announcements.size();
        int index = from >= 0 && from < count ? from : direction > 0 ? count - 1 : 0;
        for (int i = 0; i < count; i++) {
            index = Math.floorMod(index + direction, count);
            if (playableAnnouncement(index)) return index;
        }
        return -1;
    }

    static RtmVehicleSounds read(JsonObject json, PackageArchive archive, String prefix, PackageAsset config,
                                 RtmSoundResources resources) {
        String scriptPath = string(json.get("soundScriptPath"));
        boolean nj01Doors = "scripts/sound_NJ01A.js".equals(scriptPath);
        var horn = resolve(string(json.get("sound_Horn")), resources, prefix, config, false, HORN_DISTANCE);
        var brakeRelease = resolve(string(json.get("sound_BrakeRelease")), resources, prefix, config, false, LOCAL_DISTANCE);
        var brakeRelease2 = resolve(string(json.get("sound_BrakeRelease2")), resources, prefix, config, false, LOCAL_DISTANCE);
        var doorOpen = resolve(doorEvent(json, "sound_DoorOpen", nj01Doors), resources, prefix, config, false, LOCAL_DISTANCE);
        var doorClose = resolve(doorEvent(json, "sound_DoorClose", nj01Doors), resources, prefix, config, false, LOCAL_DISTANCE);
        var announcements = new ArrayList<Announcement>();
        var announcementConfig = json.get("sound_Announcement");
        if (announcementConfig != null && announcementConfig.isJsonArray()) {
            var entries = announcementConfig.getAsJsonArray();
            for (var entry : entries) {
                if (!entry.isJsonArray() || entry.getAsJsonArray().size() != 2) {
                    LoggerFactory.getLogger(RtmVehicleSounds.class).warn(
                            "RTM {}: invalid announcement at index {}", config, announcements.size());
                    announcements.add(new Announcement("", null));
                    continue;
                }
                var pair = entry.getAsJsonArray();
                announcements.add(new Announcement(string(pair.get(0)), resolve(string(pair.get(1)),
                        resources, prefix, config, false, ANNOUNCEMENT_DISTANCE)));
            }
        }
        Movement movement = null;
        if (!scriptPath.isBlank()) {
            try {
                movement = new Movement(archive.resolve(prefix, scriptPath), prefix, resources);
            } catch (IOException exception) {
                LoggerFactory.getLogger(RtmVehicleSounds.class).warn("RTM {}: skipping movement sound: {}", config, exception.getMessage());
            }
        }
        if (horn == null && brakeRelease == null && brakeRelease2 == null && doorOpen == null && doorClose == null
                && announcements.isEmpty() && movement == null) return null;
        return new RtmVehicleSounds(horn, brakeRelease, brakeRelease2, doorOpen, doorClose,
                List.copyOf(announcements), movement);
    }

    private static String string(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : "";
    }

    private static String doorEvent(JsonObject json, String field, boolean nj01) {
        String id = string(json.get(field));
        return nj01 && (id.equals("rtm:train.door") || id.equals("train.door")) ? "sounds:train.door" : id;
    }

    private static VehicleSoundSequence resolve(String id, RtmSoundResources resources, String prefix,
                                                PackageAsset source, boolean loop, int distance) {
        if (id.isBlank()) return null;
        if (!loop && id.startsWith("minecraft:")) {
            var key = ResourceLocation.tryParse(id);
            var event = key == null ? null : BuiltInRegistries.SOUND_EVENT.get(key);
            if (event != null) return new VehicleSoundSequence(null, null, null, false, 1, distance, event);
        }
        try {
            return new VehicleSoundSequence(null, resources.resolve(source.archive(), prefix, id), null, loop, 1, distance);
        } catch (IOException | RuntimeException exception) {
            LoggerFactory.getLogger(RtmVehicleSounds.class).warn("RTM {}: sound {} unavailable: {}", source, id, exception.getMessage());
            return null;
        }
    }
}

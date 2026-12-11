/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import com.unrealtrainmod.sound.VehicleSoundSequence;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.LoggerFactory;

/** RTM one-shot events and optional NJ01 movement sounds. */
public record RtmVehicleSounds(VehicleSoundSequence horn, VehicleSoundSequence brakeRelease,
                               VehicleSoundSequence brakeRelease2, VehicleSoundSequence doorOpen,
                               VehicleSoundSequence doorClose,
                               List<Announcement> announcements, PackageAsset movementScript,
                               Map<String, VehicleSoundSequence> loops) {
    public record Announcement(String name, VehicleSoundSequence sound) {}

    public static final int MOVEMENT_DISTANCE = 64;
    public static final int ANNOUNCEMENT_DISTANCE = 48;
    private static final int HORN_DISTANCE = 64;
    private static final int LOCAL_DISTANCE = 32;
    private static final String NJ01_SCRIPT = "scripts/sound_NJ01A.js";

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
        boolean nj01 = NJ01_SCRIPT.equals(string(json.get("soundScriptPath")));
        var horn = resolve(string(json.get("sound_Horn")), resources, archive, prefix, config, false, HORN_DISTANCE);
        var brakeRelease = resolve(string(json.get("sound_BrakeRelease")), resources, archive, prefix, config, false, LOCAL_DISTANCE);
        var brakeRelease2 = resolve(string(json.get("sound_BrakeRelease2")), resources, archive, prefix, config, false, LOCAL_DISTANCE);
        var doorOpen = resolve(doorEvent(json, "sound_DoorOpen", nj01), resources, archive, prefix, config, false, LOCAL_DISTANCE);
        var doorClose = resolve(doorEvent(json, "sound_DoorClose", nj01), resources, archive, prefix, config, false, LOCAL_DISTANCE);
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
                        resources, archive, prefix, config, false, ANNOUNCEMENT_DISTANCE)));
            }
        }
        var loops = new LinkedHashMap<String, VehicleSoundSequence>();
        PackageAsset script = null;
        if (nj01) {
            try {
                script = archive.resolve(prefix, NJ01_SCRIPT);
                for (String id : List.of("sounds:train.NJ01A", "sounds:train.NJ01RUN", "sounds:train.NJ01RUN2")) {
                    var sequence = resolve(id, resources, archive, prefix, config, true, MOVEMENT_DISTANCE);
                    if (sequence != null) loops.put(id, sequence);
                }
            } catch (IOException exception) {
                LoggerFactory.getLogger(RtmVehicleSounds.class).warn("RTM {}: skipping movement sound: {}", config, exception.getMessage());
            }
        }
        if (horn == null && brakeRelease == null && brakeRelease2 == null && doorOpen == null && doorClose == null
                && announcements.isEmpty() && loops.isEmpty()) return null;
        return new RtmVehicleSounds(horn, brakeRelease, brakeRelease2, doorOpen, doorClose,
                List.copyOf(announcements), script, Map.copyOf(loops));
    }

    private static String string(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : "";
    }

    private static String doorEvent(JsonObject json, String field, boolean nj01) {
        String id = string(json.get(field));
        return nj01 && (id.equals("rtm:train.door") || id.equals("train.door")) ? "sounds:train.door" : id;
    }

    private static VehicleSoundSequence resolve(String id, RtmSoundResources resources, PackageArchive archive, String prefix,
                                                PackageAsset config, boolean loop, int distance) {
        if (id.isBlank()) return null;
        if (!loop && id.startsWith("minecraft:")) {
            var key = ResourceLocation.tryParse(id);
            var event = key == null ? null : BuiltInRegistries.SOUND_EVENT.get(key);
            if (event != null) return new VehicleSoundSequence(null, null, null, false, 1, distance, event);
        }
        try {
            return new VehicleSoundSequence(null, resources.resolve(archive, prefix, id), null, loop, 1, distance);
        } catch (IOException | RuntimeException exception) {
            LoggerFactory.getLogger(RtmVehicleSounds.class).warn("RTM {}: sound {} unavailable: {}", config, id, exception.getMessage());
            return null;
        }
    }
}

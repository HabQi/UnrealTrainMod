/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import net.minecraft.util.GsonHelper;
import org.slf4j.LoggerFactory;

/** RTM sound assets shared by the archives in Packages_RTM. */
final class RtmSoundResources {
    private static final Pattern ENTRY = Pattern.compile("^(?:[^/]+/)?assets/([a-zA-Z0-9_.-]+)/(sounds\\.json|.+\\.ogg)$");
    private final Set<PackageAsset> localClips = new HashSet<>();
    private final Map<String, PackageAsset> clips = new HashMap<>();
    private final Map<String, JsonElement> events = new HashMap<>();
    private final Map<PackageAsset, JsonObject> manifests = new HashMap<>();

    void index(PackageArchive archive) {
        for (String entry : archive.entries()) {
            var match = ENTRY.matcher(entry);
            if (!match.matches()) continue;
            var asset = new PackageAsset(archive.path(), entry);
            String namespace = match.group(1);
            if (!match.group(2).equals("sounds.json")) {
                localClips.add(asset);
                if (match.group(2).startsWith("sounds/")) clips.putIfAbsent(namespace + ':' + match.group(2), asset);
                continue;
            }
            try (var reader = new InputStreamReader(archive.open(entry), StandardCharsets.UTF_8)) {
                var manifest = JsonParser.parseReader(reader).getAsJsonObject();
                manifests.put(asset, manifest);
                manifest.entrySet().forEach(event -> events.putIfAbsent(namespace + ':' + event.getKey(), event.getValue()));
            } catch (IOException | RuntimeException exception) {
                LoggerFactory.getLogger(RtmSoundResources.class).warn("RTM {}: invalid sound manifest: {}",
                        asset, exception.getMessage());
            }
        }
    }

    PackageAsset resolve(Path archive, String prefix, String id) throws IOException {
        id = id.replace('\\', '/');
        int separator = id.indexOf(':');
        String namespace = separator < 0 ? "rtm" : id.substring(0, separator);
        String path = id.substring(separator + 1);
        if (path.endsWith(".ogg")) return find(archive, prefix, namespace + ':' + path);

        var local = manifests.get(new PackageAsset(archive, prefix + "assets/" + namespace + "/sounds.json"));
        var event = local == null ? null : local.get(path);
        if (event == null) event = events.get(namespace + ':' + path);
        if (event != null) {
            var choices = GsonHelper.getAsJsonArray(event.getAsJsonObject(), "sounds");
            if (!choices.isEmpty()) {
                var first = choices.get(0);
                String clip = first.isJsonObject() ? GsonHelper.getAsString(first.getAsJsonObject(), "name") : first.getAsString();
                int colon = clip.indexOf(':');
                if (colon >= 0) namespace = clip.substring(0, colon);
                return find(archive, prefix, namespace + ":sounds/" + clip.substring(colon + 1) + ".ogg");
            }
        }
        return find(archive, prefix, namespace + ":sounds/" + path.replace('.', '/') + ".ogg");
    }

    private PackageAsset find(Path archive, String prefix, String reference) throws IOException {
        var local = new PackageAsset(archive, PackageArchive.soundEntry(prefix, reference));
        if (localClips.contains(local)) return local;
        var shared = clips.get(reference);
        if (shared != null) return shared;
        throw new FileNotFoundException("Missing resource: " + local.entry());
    }
}

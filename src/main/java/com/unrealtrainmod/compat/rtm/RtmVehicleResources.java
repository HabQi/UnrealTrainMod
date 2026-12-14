/* Copyright (c) 2026 HabQi; SPDX-License-Identifier: GPL-3.0-only */
package com.unrealtrainmod.compat.rtm;

import com.unrealtrainmod.resource.PackageArchive;
import com.unrealtrainmod.resource.PackageAsset;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.slf4j.LoggerFactory;

/** Vehicle models and images in ZIP scan order. Keep each provider's actual entry, including its wrapper. */
final class RtmVehicleResources {
    private static final Pattern ENTRY = Pattern.compile("^(?:[^/]+/)?(assets/[a-z0-9_.-]+/.+)$");
    private final Map<String, List<PackageAsset>> providers = new HashMap<>();
    private final Map<PackageAsset, Boolean> transparentImages = new HashMap<>();
    private final Map<String, Boolean> transparentDefaults = new HashMap<>();

    void index(PackageArchive archive) {
        for (String entry : archive.entries()) {
            var match = ENTRY.matcher(entry);
            if (match.matches()) {
                providers.computeIfAbsent(match.group(1), ignored -> new ArrayList<>())
                        .add(new PackageAsset(archive.path(), entry));
            }
        }
    }

    PackageAsset resolve(PackageArchive archive, String prefix, String reference, PackageAsset model) throws IOException {
        String path = PackageArchive.resourceEntry("", reference);
        String local = prefix + path;
        if (archive.contains(local)) return new PackageAsset(archive.path(), local);
        var matches = providers.get(path);
        if (matches == null) throw new FileNotFoundException("Missing resource: " + local);
        // A shared model can carry its own textures even when an earlier ZIP has the same names.
        if (model != null) {
            for (var asset : matches) {
                if (asset.archive().equals(model.archive())) return asset;
            }
        }
        return matches.getFirst();
    }

    // Cache the decision for this package scan only, keyed by the actual provider and entry.
    boolean fullyTransparent(PackageAsset image) {
        return transparentImages.computeIfAbsent(image, asset -> {
            try (var input = asset.open()) {
                return allAlphaZero(input);
            } catch (IOException | RuntimeException e) {
                LoggerFactory.getLogger(RtmVehicleResources.class).warn(
                        "Cannot inspect RTM bogie texture {}; retaining model: {}", asset, e.getMessage());
                return false;
            }
        });
    }

    boolean transparentDefault(String entry) {
        return transparentDefaults.computeIfAbsent(entry, path -> {
            try (var input = RtmVehicleResources.class.getResourceAsStream("/assets/unrealtrainmod/compat/rtm/" + path)) {
                return input != null && allAlphaZero(input);
            } catch (IOException | RuntimeException e) {
                LoggerFactory.getLogger(RtmVehicleResources.class).warn(
                        "Cannot inspect bundled RTM texture {}; retaining model: {}", path, e.getMessage());
                return false;
            }
        });
    }

    /** Inspect original pixels before GPU resizing or cutout thresholds, including indexed PNG transparency. */
    private static boolean allAlphaZero(InputStream input) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(input)) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException("Unrecognized image format");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                var image = reader.read(0);
                if (!image.getColorModel().hasAlpha()) return false;
                var alpha = image.getAlphaRaster();
                for (int y = 0; y < image.getHeight(); y++) {
                    for (int x = 0; x < image.getWidth(); x++) {
                        // Palette images store alpha in the colour table. Direct samples preserve 16-bit alpha.
                        int value = alpha == null ? image.getRGB(x, y) >>> 24 : alpha.getSample(x, y, 0);
                        if (value != 0) return false;
                    }
                }
                return true;
            } finally {
                reader.dispose();
            }
        }
    }
}

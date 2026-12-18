/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui.screen;

import com.unrealtrainmod.client.ClientConfig;
import com.unrealtrainmod.client.GpuMemory;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.config.ModConfigs;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.ConfigurationScreen.ConfigurationSectionScreen;
import net.neoforged.neoforge.common.ModConfigSpec;

public final class ModConfigScreen extends OptionsSubScreen {
    private final ModConfig modConfig;

    public ModConfigScreen(ModContainer container, Screen parent) {
        super(parent, Minecraft.getInstance().options,
                Component.translatable("unrealtrainmod.configuration.section.unrealtrainmod.client.toml.title"));
        modConfig = ModConfigs.getConfigSet(ModConfig.Type.CLIENT).stream()
                .filter(config -> config.getModId().equals(container.getModId()))
                .findFirst().orElseThrow();
    }

    @Override
    @SuppressWarnings("null") // Screen initialization sets minecraft and creates the options list before this callback.
    protected void addOptions() {
        for (Category category : Category.values()) {
            Button button = Button.builder(category.title(),
                    pressed -> minecraft.setScreen(new CategoryScreen(this, modConfig, category)))
                    .width(ConfigurationScreen.BIG_BUTTON_WIDTH).build();
            button.active = ClientConfig.SPEC.isLoaded();
            if (!button.active) {
                button.setTooltip(Tooltip.create(ConfigurationScreen.TOOLTIP_CANNOT_EDIT_NOT_LOADED));
            }
            list.addSmall(button, null);
        }
    }

    private enum Category {
        GENERAL("general",
                ClientConfig.SHOW_ACTIVATION_WARNING,
                ClientConfig.TURNOUT_ANIMATION_DURATION_SECONDS),
        PERFORMANCE("performance",
                ClientConfig.VEHICLE_LOD_DISTANCE_SCALE,
                ClientConfig.IRIS_VEHICLE_SHADOW_LOD,
                ClientConfig.TRACK_LOD_DISTANCE_SCALE,
                ClientConfig.MAX_PACKAGE_TEXTURE_SIZE,
                ClientConfig.VEHICLE_TEXTURE_PIXELS_MIB,
                ClientConfig.PBR_QUALITY,
                ClientConfig.ELIMINATE_CONTACT_FACES,
                ClientConfig.VEHICLE_DECAL_OFFSET,
                ClientConfig.TRANSLUCENT_RENDER_MODE),
        GPU_CACHE("gpuCache",
                ClientConfig.GPU_MEMORY_PROFILE,
                ClientConfig.TRACK_GEOMETRY_CACHE_MIB,
                ClientConfig.BASE_TEXTURE_CACHE_MIB,
                ClientConfig.NATIVE_GEOMETRY_CACHE_MIB,
                ClientConfig.PBR_TEXTURE_CACHE_MIB,
                ClientConfig.GPU_CACHE_RETENTION_SECONDS,
                ClientConfig.IRIS_GEOMETRY_CACHE_MIB,
                ClientConfig.IRIS_LIGHT_GEOMETRY_CACHE_MIB,
                ClientConfig.IRIS_GEOMETRY_CACHE_RETENTION_SECONDS),
        DEBUG_LOGS("debugLogs",
                ClientConfig.IRIS_VEHICLE_SHADOW_LOD2,
                ClientConfig.LOG_RENDER_DIAGNOSTICS,
                ClientConfig.LOG_GPU_MEMORY_STATS,
                ClientConfig.LOG_VEHICLE_INSTANCING_STATS,
                ClientConfig.LOG_ITEM_RENDER_STATS,
                ClientConfig.LOG_NATIVE_TURNOUT_LOADING,
                ClientConfig.LOG_TRACK_RENDER_STATS,
                ClientConfig.LOG_TRACK_LOD_DETAILS);

        private final String translationKey;
        private final Set<ModConfigSpec.ConfigValue<?>> values;

        Category(String name, ModConfigSpec.ConfigValue<?>... values) {
            translationKey = "unrealtrainmod.configuration.category." + name;
            this.values = Set.of(values);
        }

        Component title() {
            return Component.translatable(translationKey);
        }
    }

    private static final class CategoryScreen extends ConfigurationSectionScreen {
        private final Category category;
        private StringWidget textureLimits, lodScales;

        CategoryScreen(Screen parent, ModConfig modConfig, Category category) {
            super(categoryContext(parent, modConfig, category), category.title());
            this.category = category;
        }

        @Override
        protected Element createDoubleValue(String key, ModConfigSpec.ValueSpec spec, Supplier<Double> source,
                                            Consumer<Double> target) {
            if (key.equals("vehicleLodDistanceScale") || key.equals("trackLodDistanceScale")) {
                return createNumberBox(key, spec, source, target, value -> value == 0 || value >= 0.25 && value <= 4,
                        Double::parseDouble, 0.0);
            }
            return super.createDoubleValue(key, spec, source, target);
        }

        @Override
        protected List<Element> createSyntheticValues() {
            if (category != Category.PERFORMANCE && category != Category.GPU_CACHE) return List.of();
            textureLimits = new StringWidget(Button.DEFAULT_WIDTH, Button.DEFAULT_HEIGHT, Component.empty(), font);
            lodScales = new StringWidget(Button.DEFAULT_WIDTH, Button.DEFAULT_HEIGHT, Component.empty(), font);
            updateQuality();
            var help = Component.translatable("unrealtrainmod.configuration.qualitySummary.tooltip");
            return List.of(
                    new Element(Component.translatable("unrealtrainmod.configuration.textureLimits"), help, textureLimits, false),
                    new Element(Component.translatable("unrealtrainmod.configuration.lodScales"), help, lodScales, false));
        }

        @Override
        protected void onChanged(String key) {
            super.onChanged(key);
            if (textureLimits != null) updateQuality();
        }

        private void updateQuality() {
            int size = GpuMemory.textureSize();
            var base = size == 0 ? Component.translatable("unrealtrainmod.configuration.originalSize")
                    : Component.literal(Integer.toString(size));
            textureLimits.setMessage(base.append(" / ").append(GpuMemory.pbr().getTranslatedName()));
            lodScales.setMessage(Component.literal(GpuMemory.lod(false) + " / " + GpuMemory.lod(true)));
        }

        private static Context categoryContext(Screen parent, ModConfig modConfig, Category category) {
            Context root = Context.top(modConfig.getModId(), parent, modConfig, (context, key, element) -> element);
            // Restrict the actual entries so reset and undo also stay within this category.
            var entries = root.entries().stream()
                    .filter(entry -> category.values.contains(entry.getRawValue()))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            return new Context(root.modId(), root.parent(), root.modConfig(), root.modSpec(),
                    entries, root.valueSpecs(), root.keylist(), root.filter());
        }
    }
}

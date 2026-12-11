/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui;

import com.unrealtrainmod.client.TrainDrivingClient;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.entity.TrainEntity;
import com.unrealtrainmod.network.payload.TrainControlInputPayload.Action;
import com.unrealtrainmod.vehicle.VehicleDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

import static com.unrealtrainmod.client.gui.TrainDrivingOverlay.*;

/** A vehicle-specific RTM button or selector in the floating driver panel. */
record TrainRtmControlRow(Component title, Function<TrainEntity, Component> value, Action clickAction,
                          int argument, Action stepAction) {
    private static final int ARROW_WIDTH = 11;

    static List<TrainRtmControlRow> forVehicle(TrainEntity vehicle, VehicleDefinition model) {
        var rows = new ArrayList<TrainRtmControlRow>();
        var controls = model.rtmControls();
        if (controls.interiorLights()) {
            rows.add(new TrainRtmControlRow(text("interior_light"), entity -> text(switch (entity.rtmInteriorLight()) {
                case 1 -> "on";
                case 2 -> "rainbow";
                default -> "off";
            }), Action.RTM_INTERIOR_LIGHT_NEXT, 0, null));
        }
        if (vehicle.hasPantographControl()) {
            rows.add(new TrainRtmControlRow(text("pantograph"),
                    entity -> text(entity.pantographTargetRaised() ? "raised" : "lowered"),
                    Action.PANTOGRAPH_TOGGLE, 0, null));
        }
        var sign = model.rollsign();
        if (sign != null) {
            rows.add(new TrainRtmControlRow(text("destination"), entity -> {
                int index = sign.frame(entity.rollsignIndex());
                return option(sign.names().get(index), index);
            }, null, 0, sign.names().size() > 1 ? Action.RTM_ROLLSIGN_STEP : null));
        }
        var sounds = model.rtmSounds();
        if (sounds != null) {
            int first = sounds.stepAnnouncement(-1, 1);
            if (first >= 0) {
                rows.add(new TrainRtmControlRow(text("announcement"), entity -> {
                    int index = sounds.selectedAnnouncement(entity.announcementIndex());
                    return option(sounds.announcements().get(index).name(), index);
                }, Action.RTM_ANNOUNCEMENT_PLAY, 0,
                        sounds.stepAnnouncement(first, 1) != first ? Action.RTM_ANNOUNCEMENT_STEP : null));
            }
            if (sounds.horn() != null) {
                rows.add(new TrainRtmControlRow(text("horn"), entity -> text("play"), Action.HORN, 0, null));
            }
        }
        rows.add(new TrainRtmControlRow(text("chunk_radius"),
                entity -> entity.rtmChunkRadius() == 0 ? text("off") : Component.literal(Integer.toString(entity.rtmChunkRadius())),
                null, 0, Action.RTM_CHUNK_RADIUS_STEP));
        for (var custom : controls.buttons()) {
            int index = custom.index();
            var title = custom.tip().isBlank() ? text("custom_button", index) : Component.literal(custom.tip());
            rows.add(new TrainRtmControlRow(title, entity -> {
                int selected = entity.rtmCustomButton(index);
                int current = selected >= 0 && selected < custom.options().size() ? selected : 0;
                return option(custom.options().get(current), current);
            }, custom.options().size() > 1 ? Action.RTM_CUSTOM_BUTTON_NEXT : null, index, null));
        }
        return List.copyOf(rows);
    }

    static Component text(String key, Object... args) {
        return Component.translatable("gui.unrealtrainmod.driving.rtm." + key, args);
    }

    private static Component option(String name, int index) {
        return Component.literal(name.isBlank() ? Integer.toString(index) : name);
    }

    Component render(GuiGraphics gfx, Font font, Box row, Box action, TrainEntity vehicle, double x, double y) {
        var selected = value.apply(vehicle);
        var caption = clickAction == Action.RTM_ANNOUNCEMENT_PLAY ? title.copy().append(" · ").append(selected) : title;
        label(gfx, font, caption, row.x() + 3, row.y() + 2, row.width() - 6, TEXT);
        var center = action;
        if (stepAction != null) {
            compactButton(gfx, font, stepBox(action, false), Component.literal("<"), x, y);
            compactButton(gfx, font, stepBox(action, true), Component.literal(">"), x, y);
            int inset = ARROW_WIDTH + 1;
            center = new Box(action.x() + inset, action.y(), action.width() - 2 * inset, action.height());
        }
        if (clickAction == Action.RTM_ANNOUNCEMENT_PLAY) {
            var play = text("play");
            compactButton(gfx, font, center, font.width(play) <= center.width() - 4 ? play : Component.literal("▶"), x, y);
        } else if (clickAction != null) {
            button(gfx, font, center, selected, true, CYAN, x, y);
        } else {
            label(gfx, font, selected, center.x() + 2, center.y() + 1, center.width() - 4, TEXT);
        }
        return clickAction == Action.HORN ? title : title.copy().append("\n").append(selected);
    }

    void click(Box action, double x, double y) {
        if (stepAction != null) {
            if (stepBox(action, false).contains(x, y)) {
                TrainDrivingClient.send(stepAction, -1);
                return;
            }
            if (stepBox(action, true).contains(x, y)) {
                TrainDrivingClient.send(stepAction, 1);
                return;
            }
        }
        if (clickAction != null) TrainDrivingClient.send(clickAction, argument);
    }

    private static Box stepBox(Box action, boolean next) {
        int x = next ? action.x() + action.width() - ARROW_WIDTH : action.x();
        return new Box(x, action.y(), ARROW_WIDTH, action.height());
    }

    private static void compactButton(GuiGraphics gfx, Font font, Box box, Component text, double x, double y) {
        raised(gfx, box, GuiTheme.BUTTON, box.contains(x, y));
        int inset = Math.max(2, (box.width() - font.width(text)) / 2);
        label(gfx, font, text, box.x() + inset, box.y() + 1, box.width() - 2 * inset, TEXT);
    }
}

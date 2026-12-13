/*
 * Copyright (c) 2026 HabQi
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.unrealtrainmod.client.gui;

import static com.unrealtrainmod.client.gui.theme.GuiTheme.fill;
import static com.unrealtrainmod.client.gui.theme.GuiTheme.renderOutline;

import com.mojang.math.Axis;
import com.unrealtrainmod.client.gui.theme.GuiTheme;
import com.unrealtrainmod.client.TrainDrivingClient;
import com.unrealtrainmod.client.TrainCursorClient;
import com.unrealtrainmod.compat.ir.IrLightingDefinition;
import com.unrealtrainmod.compat.ir.IrVehicleDefinition;
import com.unrealtrainmod.network.payload.TrainControlInputPayload.Action;
import com.unrealtrainmod.network.payload.TrainControlSyncPayload;
import com.unrealtrainmod.train.TrainConsist.StopReason;
import com.unrealtrainmod.vehicle.VehicleCatalog;
import com.unrealtrainmod.vehicle.VehicleDoor;
import java.util.Locale;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

/** Collapsible driver desk; instruments and all three handles show authoritative state. */
public final class TrainDrivingOverlay {
    static final int EDGE = 0xFF344656;
    static final int TEXT = 0xFFE6F1F6, MUTED = 0xFF8B9DAC, CYAN = 0xFF62DFE0;
    static final int GREEN = 0xFF75DC9D, AMBER = 0xFFFFC66B, RED = 0xFFFF706B;
    private static final int GAP = 4, HEIGHT = 70, DOOR_WIDTH = 22;
    private static final int COLLAPSE_HEIGHT = 16, COLLAPSE_SHIFT = HEIGHT - GAP - COLLAPSE_HEIGHT;
    private static final float COLLAPSE_MILLIS = 200F;
    private static final int MONITOR_HEIGHT = 170;
    private static final int HANDLE_TOP = 16, EMERGENCY_HEIGHT = 16;
    /** Preserve the compact layout while snapping glyphs to whole framebuffer pixels. */
    private static final float TEXT_SCALE = 0.8F;
    private static TrainControlSyncPayload displayed;
    private static Language language;
    private static String speed;
    private static Component motion, controls;
    private static Component[] values;
    private static Boolean draggingPower;
    private static boolean draggingReverser;
    private static double handleGrabOffset;
    private static int requestedNotch = -1;
    private static boolean monitorExpanded;
    private static boolean collapsed;
    private static float collapseFrom;
    private static long collapseStarted;

    private TrainDrivingOverlay() {}

    record Box(int x, int y, int width, int height) {
        boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + height;
        }
    }

    private record Layout(Box desk, Box speed, Box monitor, Box data, Box handle, Box switches,
                          int monitorCanvasWidth, float monitorScale, float collapse) {
        boolean expanded() { return !collapsed && collapse == 0; }
        Box handleColumn(int index) {
            int width = (handle.width - 2 * GAP) / 3;
            return new Box(handle.x + index * (width + GAP), handle.y, width, handle.height);
        }
        Box brake() { return handleColumn(0); }
        Box power() { return handleColumn(1); }
        Box reverser() {
            var column = handleColumn(2);
            return new Box(column.x, column.y, column.width, column.height - GAP - EMERGENCY_HEIGHT);
        }
        Box emergency() {
            var column = handleColumn(2);
            return new Box(column.x, column.y + column.height - EMERGENCY_HEIGHT, column.width, EMERGENCY_HEIGHT);
        }
        Box headLight() { return new Box(switches.x + 4, switches.y + 4, switches.width - 8, 16); }
        Box tailLight() { return new Box(switches.x + 4, switches.y + 23, switches.width - 8, 16); }
        Box controlPanel() { return new Box(switches.x + 4, switches.y + 42, switches.width - 8, 16); }
        Box leftCollapse() { return new Box(desk.x + GAP, speed.y, DOOR_WIDTH, COLLAPSE_HEIGHT); }
        Box rightCollapse() { return new Box(desk.x + desk.width - GAP - DOOR_WIDTH, speed.y, DOOR_WIDTH, COLLAPSE_HEIGHT); }
        boolean collapseContains(double x, double y) { return leftCollapse().contains(x, y) || rightCollapse().contains(x, y); }
        Box leftDoor() { return new Box(leftCollapse().x, speed.y + COLLAPSE_HEIGHT + GAP,
                DOOR_WIDTH, speed.height - COLLAPSE_HEIGHT - GAP); }
        Box rightDoor() { return new Box(rightCollapse().x, speed.y + COLLAPSE_HEIGHT + GAP,
                DOOR_WIDTH, speed.height - COLLAPSE_HEIGHT - GAP); }
    }

    private static Layout layout() {
        var window = Minecraft.getInstance().getWindow();
        float collapse = collapseProgress();
        int availableWidth = Math.min(1000, window.getGuiScaledWidth() - 12);
        boolean wide = availableWidth >= 700;
        int speedWidth = availableWidth < 360 ? 56 : 64;
        int handleWidth = availableWidth < 360 ? 80 : 92;
        int switchWidth = Math.min(104, Math.max(56, availableWidth / 6));
        int dataWidth = wide ? Math.min(160, availableWidth / 6) : 0;
        int fixedWidth = 2 * DOOR_WIDTH + (wide ? 8 : 7) * GAP
                + speedWidth + dataWidth + handleWidth + switchWidth;
        int monitorCanvasWidth = Math.max(120, availableWidth - fixedWidth);
        float monitorScale = Math.min(1F, (availableWidth - fixedWidth) / (float) monitorCanvasWidth);
        monitorScale = Math.min(monitorScale, (window.getGuiScaledHeight() - 16F) / MONITOR_HEIGHT);
        int contentHeight = HEIGHT - 2 * GAP;
        if (!monitorExpanded) monitorScale = Math.min(monitorScale, contentHeight / (float) MONITOR_HEIGHT);
        int monitorWidth = Math.round(monitorCanvasWidth * monitorScale);
        int monitorHeight = Math.round(MONITOR_HEIGHT * monitorScale);
        int width = fixedWidth + monitorWidth;
        int left = (window.getGuiScaledWidth() - width) / 2;
        int top = window.getGuiScaledHeight() - HEIGHT + Math.round(COLLAPSE_SHIFT * collapse);
        int contentY = top + GAP;
        var speedBox = new Box(left + 2 * GAP + DOOR_WIDTH, contentY, speedWidth, contentHeight);
        int monitorY = contentY + contentHeight - monitorHeight;
        var monitor = new Box(speedBox.x + speedWidth + GAP, monitorY, monitorWidth, monitorHeight);
        var data = new Box(monitor.x + monitorWidth + GAP, contentY, dataWidth, contentHeight);
        int handleX = wide ? data.x + dataWidth + GAP : data.x;
        var handle = new Box(handleX, contentY, handleWidth, contentHeight);
        var switches = new Box(handle.x + handle.width + GAP, contentY, switchWidth, contentHeight);
        return new Layout(new Box(left, top, width, HEIGHT), speedBox, monitor, data, handle, switches,
                monitorCanvasWidth, monitorScale, collapse);
    }

    private static float collapseProgress() {
        float target = collapsed ? 1 : 0;
        float distance = Math.abs(target - collapseFrom);
        if (distance == 0) return target;
        float time = Math.min(1F, (Util.getMillis() - collapseStarted) / (COLLAPSE_MILLIS * distance));
        float eased = time * time * (3 - 2 * time);
        return collapseFrom + (target - collapseFrom) * eased;
    }

    private static void toggleCollapsed(Layout layout) {
        release();
        if (!collapsed) {
            monitorExpanded = false;
            TrainControlPanel.stopSearching();
            if (TrainControlPanel.expanded()) TrainControlPanel.toggle();
        }
        collapseFrom = layout.collapse;
        collapsed = !collapsed;
        collapseStarted = Util.getMillis();
        TrainCursorClient.update();
    }

    public static int bottomClearance() {
        return HEIGHT + 12 - Math.round((HEIGHT - COLLAPSE_HEIGHT) * collapseProgress());
    }

    public static boolean contains(double x, double y) {
        if (!TrainDrivingClient.consoleVisible()) return false;
        var layout = layout();
        if (layout.collapseContains(x, y)) return true;
        if (!layout.expanded()) return false;
        return layout.desk().contains(x, y) || layout.monitor().contains(x, y) || TrainControlPanel.contains(x, y);
    }

    static Box controlPanelBounds() {
        var layout = layout();
        int screenWidth = Minecraft.getInstance().getWindow().getGuiScaledWidth();
        int width = layout.switches.width;
        int height = Math.min(114, layout.desk.y - 10);
        int x = Math.clamp(layout.switches.x + layout.switches.width - width, 6, screenWidth - width - 6);
        return new Box(x, layout.desk.y - 4 - height, width, height);
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("gui.unrealtrainmod.driving.console." + key, args);
    }

    private static Component drivingText(String key, Object... args) {
        return Component.translatable("gui.unrealtrainmod.driving." + key, args);
    }

    private static String number(double value) { return String.format(Locale.ROOT, "%.2f", value); }

    private static void refresh(TrainControlSyncPayload state) {
        if (displayed == state && language == Language.getInstance()) return;
        displayed = state;
        language = Language.getInstance();
        speed = String.format(Locale.ROOT, "%.1f", Math.abs(state.speed()) * 3.6);
        motion = text(state.speed() > 0 ? "toward_front" : state.speed() < 0 ? "toward_back" : "at_rest");
        controls = TrainDrivingClient.controlHint();
        values = new Component[] {
            Component.literal(number(state.acceleration()) + " m/s²"),
            Component.literal(number(state.grade() * 1000) + " ‰"),
            Component.literal(number(state.tractionForce() / 1000) + " kN"),
            Component.literal(number(state.brakeForce() / 1000) + " kN")
        };
    }

    public static void render(GuiGraphics graphics, TrainControlSyncPayload state, float partialTick,
                              double mouseX, double mouseY) {
        refresh(state);
        graphics.flush();
        try {
            var font = Minecraft.getInstance().font;
            var layout = layout();
            if (layout.collapse < 1) {
                boolean clipping = layout.collapse > 0;
                if (clipping) {
                    var window = Minecraft.getInstance().getWindow();
                    int clipTop = layout.desk.y - 2 + Math.round((GAP + COLLAPSE_HEIGHT + 2) * layout.collapse);
                    graphics.enableScissor(0, clipTop, window.getGuiScaledWidth(), window.getGuiScaledHeight());
                }
                try {
                    renderDesk(graphics, font, layout, state, partialTick,
                            layout.expanded() ? mouseX : -1, layout.expanded() ? mouseY : -1);
                } finally {
                    graphics.flush();
                    if (clipping) graphics.disableScissor();
                }
            }
            collapseButton(graphics, layout.leftCollapse(), mouseX, mouseY);
            collapseButton(graphics, layout.rightCollapse(), mouseX, mouseY);
            if (layout.collapseContains(mouseX, mouseY)
                    || (layout.expanded() && !TrainControlPanel.contains(mouseX, mouseY))) {
                tooltip(graphics, font, layout, state, partialTick, mouseX, mouseY);
            }
            if (layout.expanded()) TrainControlPanel.render(graphics, mouseX, mouseY);
        } finally {
            graphics.flush();
        }
    }

    private static void collapseButton(GuiGraphics graphics, Box box, double mouseX, double mouseY) {
        boolean hovered = box.contains(mouseX, mouseY);
        raised(graphics, box, GuiTheme.BUTTON, hovered);
        int cx = box.x + box.width / 2, cy = box.y + box.height / 2;
        int color = hovered ? CYAN : TEXT;
        for (int i = 0; i <= 4; i++) {
            int y = cy + (collapsed ? 2 - i : i - 2);
            fill(graphics, cx - 4 + i, y, cx - 3 + i, y + 1, color);
            fill(graphics, cx + 4 - i, y, cx + 5 - i, y + 1, color);
        }
    }

    private static void renderDesk(GuiGraphics graphics, Font font, Layout layout, TrainControlSyncPayload state,
                                   float partialTick, double mouseX, double mouseY) {
        var desk = layout.desk;
        fill(graphics, desk.x - 2, desk.y - 2, desk.x + desk.width + 2, desk.y + desk.height + 2, 0x66000000);
        raised(graphics, desk, GuiTheme.GRAPHITE, false);
        speedometer(graphics, font, layout.speed, state);
        var monitor = layout.monitor;
        if (monitorExpanded) {
            raised(graphics, new Box(monitor.x - GAP, monitor.y - GAP,
                    monitor.width + 2 * GAP, monitor.height + 2 * GAP), GuiTheme.GRAPHITE, false);
        }
        GuiTheme.recessedPanel(graphics, monitor.x - 1, monitor.y - 1, monitor.width + 2, monitor.height + 2,
                GuiTheme.WELL, false);
        TrainMonitorOverlay.render(graphics, state, monitor.x, monitor.y,
                layout.monitorCanvasWidth, MONITOR_HEIGHT, layout.monitorScale, !monitorExpanded, monitor.contains(mouseX, mouseY));
        if (layout.data.width > 0) telemetry(graphics, font, layout.data);
        handle(graphics, font, layout.brake(), false, state, mouseX, mouseY);
        handle(graphics, font, layout.power(), true, state, mouseX, mouseY);
        reverser(graphics, font, layout.reverser(), state, mouseX, mouseY);
        switches(graphics, font, layout, state, mouseX, mouseY);
        door(graphics, font, layout.leftDoor(), VehicleDoor.LEFT, partialTick, mouseX, mouseY);
        door(graphics, font, layout.rightDoor(), VehicleDoor.RIGHT, partialTick, mouseX, mouseY);
    }

    private static void speedometer(GuiGraphics graphics, Font font, Box box, TrainControlSyncPayload state) {
        recessed(graphics, box, GuiTheme.WELL, false);
        int radius = Math.min((box.width - 20) / 2, (box.height - 29) * 2 / 3);
        int cx = box.x + box.width / 2, cy = box.y + radius + 4;
        double velocity = Math.abs(state.speed()) * 3.6;
        int maximum = Math.max(120, (int) Math.ceil(velocity / 60) * 60);
        for (int tick = 0; tick <= 12; tick++) {
            float angle = 150 + tick * 20;
            radialLine(graphics, cx, cy, radius - (tick % 2 == 0 ? 6 : 3), radius, angle,
                    tick / 12.0 <= velocity / maximum ? CYAN : EDGE);
        }
        radialLine(graphics, cx, cy, 0, radius - 9, (float) (150 + 240 * velocity / maximum), CYAN);
        fill(graphics, cx - 2, cy - 2, cx + 3, cy + 3, TEXT);
        int scaleY = cy + radius / 2 + 3;
        label(graphics, font, Component.literal("0"), cx - radius - 3, scaleY, 8, MUTED);
        String limit = Integer.toString(maximum);
        float unitScale = textScale();
        label(graphics, font, Component.literal(limit), cx + radius + 3 - (int) (font.width(limit) * unitScale),
                scaleY, 24, MUTED);
        if (state.stopReason() == StopReason.WAITING_FOR_CHUNKS) {
            var waiting = text("waiting_for_chunks");
            int width = font.width(waiting);
            float scale = Math.min(1, (box.width - 6F) / width);
            drawText(graphics, font, waiting.getString(), cx - width * scale / 2, box.y + box.height - 13, scale, AMBER);
            return;
        }
        int speedWidth = font.width(speed);
        int unitWidth = (int) Math.ceil(font.width("km/h") * unitScale);
        float guiScale = (float) Minecraft.getInstance().getWindow().getGuiScale();
        float desiredScale = Math.min(1.5F, (box.width - unitWidth - 16) / (float) speedWidth);
        float scale = Math.max(1, (int) Math.floor(desiredScale * guiScale)) / guiScale;
        float readingWidth = speedWidth * scale + 4 + unitWidth;
        float readingX = cx - readingWidth / 2;
        int readingY = box.y + box.height - 15;
        drawText(graphics, font, speed, readingX, readingY, scale, TEXT);
        label(graphics, font, Component.literal("km/h"), (int) (readingX + speedWidth * scale + 4),
                readingY + (int) ((scale - unitScale) * font.lineHeight), unitWidth, MUTED);
    }

    private static void radialLine(GuiGraphics graphics, int x, int y, int from, int to, float angle, int color) {
        graphics.pose().pushPose();
        try {
            graphics.pose().translate(x, y, 0);
            graphics.pose().mulPose(Axis.ZP.rotationDegrees(angle));
            fill(graphics, from, 0, to, 1, color);
        } finally {
            graphics.pose().popPose();
        }
    }

    private static void telemetry(GuiGraphics graphics, Font font, Box box) {
        recessed(graphics, box, GuiTheme.RECESS, false);
        String[] keys = {"acceleration", "grade", "traction", "brake_force"};
        float scale = textScale();
        for (int i = 0; i < keys.length; i++) {
            int y = box.y + 7 + i * 14;
            int valueWidth = (int) Math.ceil(font.width(values[i]) * scale);
            label(graphics, font, text(keys[i]), box.x + 5, y, box.width - valueWidth - 14, MUTED);
            label(graphics, font, values[i], box.x + box.width - valueWidth - 5, y, valueWidth, TEXT);
        }
    }

    private static void handle(GuiGraphics graphics, Font font, Box box, boolean power, TrainControlSyncPayload state,
                               double mouseX, double mouseY) {
        recessed(graphics, box, GuiTheme.RECESS, !state.emergency() && box.contains(mouseX, mouseY));
        int value = power ? state.powerNotch() : state.brakeNotch();
        int count = power ? state.powerNotches() : state.brakeNotches();
        int color = state.emergency() ? RED : power ? CYAN : AMBER;
        int cx = box.x + box.width / 2;
        int previousY = Integer.MIN_VALUE;
        for (int i = 0; i <= count; i++) {
            int y = handlePosition(box, i, count);
            if (y == previousY) continue;
            previousY = y;
            fill(graphics, cx - 7, y, cx + 8, y + 1, i <= value ? color : EDGE);
        }
        boolean dragging = draggingPower != null && draggingPower == power;
        drawHandleTrack(graphics, box, dragging);
        int position = handlePosition(box, value, count);
        drawHandleGrip(graphics, box, position, state.emergency() ? RED : TEXT, color, dragging);
        String notch = state.emergency() && !power ? "EB" : value == 0 ? "0" : (power ? "P" : "B") + value;
        handleHeading(graphics, font, box, text(power ? "power_handle" : "brake_handle"), notch, color);
    }

    private static void handleHeading(GuiGraphics graphics, Font font, Box box, Component title, String value, int color) {
        int titleWidth = font.width(title), valueWidth = font.width(value);
        float scale = Math.min(textScale(), (box.width - 6F) / (titleWidth + valueWidth + 3));
        drawText(graphics, font, title.getString(), box.x + 3, box.y + 5, scale, MUTED);
        drawText(graphics, font, value, box.x + box.width - 3 - valueWidth * scale, box.y + 5, scale, color);
    }

    private static boolean reverserEnabled(TrainControlSyncPayload state) {
        return state.powerNotch() == 0 && state.brakeNotch() == 0;
    }

    private static void reverser(GuiGraphics graphics, Font font, Box box, TrainControlSyncPayload state,
                                 double mouseX, double mouseY) {
        boolean enabled = reverserEnabled(state);
        recessed(graphics, box, GuiTheme.RECESS, enabled && box.contains(mouseX, mouseY));
        int value = state.reverser().direction() + 1;
        int color = enabled ? GREEN : MUTED;
        int cx = box.x + box.width / 2;
        for (int i = 0; i <= 2; i++) {
            int y = handlePosition(box, i, 2);
            fill(graphics, cx - 7, y, cx + 8, y + 1, i == value ? color : EDGE);
        }
        drawHandleTrack(graphics, box, draggingReverser);
        int position = handlePosition(box, value, 2);
        drawHandleGrip(graphics, box, position, TEXT, color, draggingReverser);
        handleHeading(graphics, font, box, text("reverser_handle"), value == 2 ? "F" : value == 1 ? "N" : "R", color);
    }

    private static int handlePosition(Box box, int notch, int count) {
        int bottom = handleBottom(box);
        return box.y + bottom - Math.round(notch * (bottom - HANDLE_TOP) / (float) count);
    }

    private static int handleBottom(Box box) {
        return box.height - 7;
    }

    private static Box handleGrip(Box box, int position) {
        int halfWidth = Math.min(11, (box.width - 3) / 2);
        return new Box(box.x + box.width / 2 - halfWidth, position - 3, halfWidth * 2 + 1, 7);
    }

    private static void drawHandleTrack(GuiGraphics graphics, Box box, boolean dragging) {
        int cx = box.x + box.width / 2;
        GuiTheme.recessedPanel(graphics, cx - 2, box.y + HANDLE_TOP, 5, handleBottom(box) - HANDLE_TOP + 1,
                dragging ? GuiTheme.RECESS : GuiTheme.WELL, dragging);
    }

    private static void drawHandleGrip(GuiGraphics graphics, Box box, int position, int bodyColor, int color,
                                       boolean dragging) {
        var grip = handleGrip(box, position);
        if (dragging) recessed(graphics, grip, bodyColor, true);
        else raised(graphics, grip, bodyColor, false);
        int cx = box.x + box.width / 2;
        fill(graphics, cx - 5, position - 1, cx + 6, position + 1, color);
    }

    private static void switches(GuiGraphics graphics, Font font, Layout layout, TrainControlSyncPayload state,
                                 double mouseX, double mouseY) {
        var box = layout.switches;
        recessed(graphics, box, GuiTheme.RECESS, false);
        button(graphics, font, layout.emergency(), text("emergency"),
                !state.emergency() || state.speed() == 0, RED, mouseX, mouseY);
        var lights = irLights();
        lightButton(graphics, font, layout.headLight(), true, lights, mouseX, mouseY);
        lightButton(graphics, font, layout.tailLight(), false, lights, mouseX, mouseY);
        button(graphics, font, layout.controlPanel(), TrainControlPanel.text("title"), TrainControlPanel.available(),
                TrainControlPanel.expanded() ? CYAN : MUTED, mouseX, mouseY);
        if (state.emergency()) buttonIndicator(graphics, layout.emergency(), RED);
    }

    private static IrLightingDefinition irLights() {
        var stock = VehicleCatalog.find(TrainDrivingClient.riddenVehicle().getModelId());
        return stock == null || stock.ir() == IrVehicleDefinition.NONE ? null : stock.ir().lighting();
    }

    private static void lightButton(GuiGraphics graphics, Font font, Box box, boolean head, IrLightingDefinition lights,
                                    double mouseX, double mouseY) {
        boolean enabled = lights == null || lights.hasSwitch(head);
        boolean on = enabled && (head ? TrainDrivingClient.headLightOn() : TrainDrivingClient.tailLightOn());
        button(graphics, font, box, text(head ? "head_light" : "tail_light"), enabled,
                on ? (head ? AMBER : RED) : MUTED, mouseX, mouseY);
        if (on) buttonIndicator(graphics, box, head ? AMBER : RED);
    }

    private static Component lightHint(boolean head) {
        var lights = irLights();
        var name = text(head ? "head_light" : "tail_light");
        if (lights != null && !lights.hasSwitch(head)) return text("ir_light_unavailable", name);
        var vehicle = TrainDrivingClient.riddenVehicle();
        boolean on = head ? vehicle.isHeadLightOn() : vehicle.isTailLightOn();
        return text(lights == null ? "light_hint" : "ir_light_hint", name, text(on ? "light_on" : "light_off"));
    }

    private static void door(GuiGraphics graphics, Font font, Box box, VehicleDoor side, float partialTick,
                             double mouseX, double mouseY) {
        var vehicle = TrainDrivingClient.riddenVehicle();
        var vehicleSide = TrainDrivingClient.doorSide(side);
        boolean open = vehicle.isDoorOpen(vehicleSide);
        raised(graphics, box, GuiTheme.BUTTON, box.contains(mouseX, mouseY));
        int color = open ? AMBER : GREEN;
        var characters = text(side == VehicleDoor.LEFT ? "left_door" : "right_door").getString().codePoints().toArray();
        float scale = textScale();
        int lineHeight = Math.max(8, (int) Math.ceil(font.lineHeight * scale));
        int y = box.y + (box.height - characters.length * lineHeight) / 2;
        for (int character : characters) {
            var glyph = Component.literal(Character.toString(character));
            int glyphWidth = (int) Math.ceil(font.width(glyph) * scale);
            label(graphics, font, glyph, box.x + (box.width - glyphWidth) / 2, y, glyphWidth, color);
            y += lineHeight;
        }
        int barX = side == VehicleDoor.LEFT ? box.x + 2 : box.x + box.width - 4;
        fill(graphics, barX, box.y + 2, barX + 2, box.y + box.height - 2, EDGE);
        int progress = Math.round((box.height - 4) * vehicle.doorMovement(vehicleSide, partialTick));
        fill(graphics, barX, box.y + box.height - 2 - progress, barX + 2, box.y + box.height - 2, AMBER);
    }

    static void button(GuiGraphics graphics, Font font, Box box, Component title, boolean enabled,
                               int color, double mouseX, double mouseY) {
        raised(graphics, box, enabled ? GuiTheme.BUTTON : GuiTheme.RECESS, enabled && box.contains(mouseX, mouseY));
        fill(graphics, box.x + 3, box.y + 4, box.x + 5, box.y + box.height - 4, enabled ? color : EDGE);
        float scale = Math.min(textScale(), (box.width - 13F) / Math.max(1, font.width(title)));
        drawText(graphics, font, title.getString(), box.x + 9,
                box.y + (box.height - font.lineHeight * scale) / 2, scale, enabled ? TEXT : MUTED);
    }

    private static void buttonIndicator(GuiGraphics graphics, Box box, int color) {
        renderOutline(graphics, box.x + 1, box.y + 1, box.width - 2, box.height - 2, color);
    }

    static void raised(GuiGraphics graphics, Box box, int color, boolean highlighted) {
        GuiTheme.raisedPanel(graphics, box.x, box.y, box.width, box.height, color, highlighted);
    }

    static void recessed(GuiGraphics graphics, Box box, int color, boolean highlighted) {
        GuiTheme.recessedPanel(graphics, box.x, box.y, box.width, box.height, color, highlighted);
    }

    static void label(GuiGraphics graphics, Font font, Component value, int x, int y, int width, int color) {
        float scale = textScale();
        String visible = font.plainSubstrByWidth(value.getString(), Math.max(0, (int) (width / scale)));
        drawText(graphics, font, visible, x, y, scale, color);
    }

    private static void drawText(GuiGraphics graphics, Font font, String value,
                                 float x, float y, float scale, int color) {
        graphics.flush();
        float guiScale = (float) Minecraft.getInstance().getWindow().getGuiScale();
        graphics.pose().pushPose();
        try {
            graphics.pose().translate(Math.round(x * guiScale) / guiScale, Math.round(y * guiScale) / guiScale, 0);
            graphics.pose().scale(scale, scale, 1);
            graphics.drawString(font, value, 0, 0, color, false);
        } finally {
            graphics.pose().popPose();
        }
    }

    /** Returns the compact text scale as an integer number of framebuffer pixels. */
    private static float textScale() {
        float guiScale = (float) Minecraft.getInstance().getWindow().getGuiScale();
        return Math.max(1, Math.round(TEXT_SCALE * guiScale)) / guiScale;
    }

    private static void tooltip(GuiGraphics graphics, Font font, Layout layout, TrainControlSyncPayload state,
                                float partialTick, double mouseX, double mouseY) {
        if (mouseX < 0 || mouseY < 0) return;
        Component tip = null;
        if (layout.collapseContains(mouseX, mouseY)) {
            tip = text(collapsed ? "expand" : "collapse");
        } else if (layout.monitor.contains(mouseX, mouseY)) {
            tip = text(monitorExpanded ? "monitor_collapse" : "monitor_expand");
        } else if (layout.speed.contains(mouseX, mouseY) || layout.data.contains(mouseX, mouseY)) {
            tip = Component.empty().append(TrainDrivingClient.condition(state)).append("\n").append(motion).append("\n")
                    .append(drivingText("motion", number(state.acceleration()), number(state.grade() * 1000))).append("\n")
                    .append(text("grade_hint")).append("\n")
                    .append(drivingText("traction", number(state.tractionForce() / 1000))).append("\n")
                    .append(drivingText("brake", number(state.brakeForce() / 1000)));
        } else if (layout.reverser().contains(mouseX, mouseY)) {
            tip = Component.empty().append(text("reverser", TrainDrivingClient.direction(state)))
                    .append("\n").append(text("reverser_hint"))
                    .append("\n").append(drivingText("reverser_locked"));
        } else if (layout.power().contains(mouseX, mouseY) || layout.brake().contains(mouseX, mouseY)) {
            tip = Component.empty().append(text("handle_hint", state.brakeNotches(), state.powerNotches()))
                    .append("\n").append(controls);
        } else if (layout.emergency().contains(mouseX, mouseY)) {
            tip = text("emergency_hint");
        } else if (layout.headLight().contains(mouseX, mouseY)) {
            tip = lightHint(true);
        } else if (layout.tailLight().contains(mouseX, mouseY)) {
            tip = lightHint(false);
        } else if (layout.controlPanel().contains(mouseX, mouseY)) {
            tip = TrainControlPanel.hint();
        } else if (layout.leftDoor().contains(mouseX, mouseY)) {
            tip = doorHint(VehicleDoor.LEFT, partialTick);
        } else if (layout.rightDoor().contains(mouseX, mouseY)) {
            tip = doorHint(VehicleDoor.RIGHT, partialTick);
        }
        if (tip != null) {
            graphics.flush();
            graphics.renderTooltip(font, font.split(tip,
                    Math.min(320, Minecraft.getInstance().getWindow().getGuiScaledWidth() - 16)), (int) mouseX, (int) mouseY);
        }
    }

    private static Component doorHint(VehicleDoor side, float partialTick) {
        var vehicle = TrainDrivingClient.riddenVehicle();
        var vehicleSide = TrainDrivingClient.doorSide(side);
        return text("door_hint", text(vehicle.isDoorOpen(vehicleSide) ? "close" : "open"),
                Math.round(vehicle.doorMovement(vehicleSide, partialTick) * 100));
    }

    public static void click(double mouseX, double mouseY) {
        var state = TrainDrivingClient.state();
        if (state == null) return;
        var layout = layout();
        if (layout.collapseContains(mouseX, mouseY)) {
            toggleCollapsed(layout);
            return;
        }
        if (!layout.expanded() || TrainControlPanel.click(mouseX, mouseY)) return;
        if (layout.controlPanel().contains(mouseX, mouseY)) {
            release();
            TrainControlPanel.toggle();
            TrainCursorClient.update();
            return;
        }
        if (layout.monitor.contains(mouseX, mouseY)) {
            release();
            monitorExpanded = !monitorExpanded;
            return;
        }
        if (reverserEnabled(state) && layout.reverser().contains(mouseX, mouseY)
                && mouseY >= layout.handle.y + HANDLE_TOP - 3) {
            release();
            draggingReverser = true;
            requestedNotch = state.reverser().direction() + 1;
            var box = layout.reverser();
            int position = handlePosition(box, requestedNotch, 2);
            var grip = handleGrip(box, position);
            handleGrabOffset = grip.contains(mouseX, mouseY) ? mouseY - position : 0;
            drag(mouseY);
            return;
        }
        if (!state.emergency() && mouseY >= layout.handle.y + HANDLE_TOP - 3
                && (layout.power().contains(mouseX, mouseY) || layout.brake().contains(mouseX, mouseY))) {
            release();
            draggingPower = layout.power().contains(mouseX, mouseY);
            TrainDrivingClient.send(draggingPower ? Action.POWER_HANDLE_BEGIN : Action.BRAKE_HANDLE_BEGIN);
            var box = draggingPower ? layout.power() : layout.brake();
            int count = draggingPower ? state.powerNotches() : state.brakeNotches();
            requestedNotch = draggingPower ? state.powerNotch() : state.brakeNotch();
            int position = handlePosition(box, requestedNotch, count);
            var grip = handleGrip(box, position);
            handleGrabOffset = grip.contains(mouseX, mouseY) ? mouseY - position : 0;
            drag(mouseY);
            return;
        }
        boolean head = layout.headLight().contains(mouseX, mouseY);
        Action action = null;
        if (layout.emergency().contains(mouseX, mouseY) && (!state.emergency() || state.speed() == 0)) {
            action = state.emergency() ? Action.EMERGENCY_RELEASE : Action.EMERGENCY_APPLY;
        } else if (head || layout.tailLight().contains(mouseX, mouseY)) {
            var lights = irLights();
            if (lights == null || lights.hasSwitch(head)) TrainDrivingClient.toggleLight(head);
            return;
        } else if (layout.leftDoor().contains(mouseX, mouseY)) {
            action = TrainDrivingClient.riddenVehicle().isDoorOpen(TrainDrivingClient.doorSide(VehicleDoor.LEFT))
                    ? Action.DOOR_LEFT_CLOSE : Action.DOOR_LEFT_OPEN;
        } else if (layout.rightDoor().contains(mouseX, mouseY)) {
            action = TrainDrivingClient.riddenVehicle().isDoorOpen(TrainDrivingClient.doorSide(VehicleDoor.RIGHT))
                    ? Action.DOOR_RIGHT_CLOSE : Action.DOOR_RIGHT_OPEN;
        }
        if (action != null) TrainDrivingClient.send(action);
    }

    public static void scroll(double mouseX, double mouseY, double delta) {
        var layout = layout();
        if (!layout.expanded() || TrainControlPanel.scroll(mouseX, mouseY, delta)) return;
        var state = TrainDrivingClient.state();
        if (draggingPower != null || draggingReverser || delta == 0) return;
        if (layout.reverser().contains(mouseX, mouseY)) {
            if (reverserEnabled(state)) {
                int target = Math.clamp(state.reverser().direction() + (delta > 0 ? 1 : -1), -1, 1);
                if (target != state.reverser().direction()) TrainDrivingClient.send(Action.REVERSER_SET, target);
            }
            return;
        }
        if (state.emergency()) return;
        boolean power = layout.power().contains(mouseX, mouseY);
        if (!power && !layout.brake().contains(mouseX, mouseY)) return;
        TrainDrivingClient.send(power ? (delta > 0 ? Action.POWER_UP : Action.POWER_DOWN)
                : (delta > 0 ? Action.BRAKE_UP : Action.BRAKE_DOWN));
    }

    public static void drag(double mouseY) {
        if (draggingPower == null && !draggingReverser) return;
        var layout = layout();
        if (!layout.expanded()) { release(); return; }
        var state = TrainDrivingClient.state();
        if (draggingReverser) {
            if (!reverserEnabled(state)) { release(); return; }
            int target = handleTarget(layout.reverser(), mouseY, 2);
            if (target != requestedNotch) {
                requestedNotch = target;
                TrainDrivingClient.send(Action.REVERSER_SET, target - 1);
            }
            return;
        }
        if (state.emergency()) { release(); return; }
        boolean power = draggingPower;
        var box = power ? layout.power() : layout.brake();
        int count = power ? state.powerNotches() : state.brakeNotches();
        int target = handleTarget(box, mouseY, count);
        if (target != requestedNotch) {
            requestedNotch = target;
            TrainDrivingClient.send(power ? Action.POWER_SET : Action.BRAKE_SET, target);
        }
    }

    private static int handleTarget(Box box, double mouseY, int count) {
        int bottom = handleBottom(box);
        return (int) Math.round(Math.clamp((box.y + bottom - mouseY + handleGrabOffset)
                / (bottom - HANDLE_TOP), 0, 1) * count);
    }

    public static void release() {
        TrainControlPanel.finishDrag();
        if (draggingPower != null) TrainDrivingClient.send(Action.HANDLE_RELEASE);
        draggingPower = null;
        draggingReverser = false;
        handleGrabOffset = 0;
        requestedNotch = -1;
    }

    public static void clear() {
        TrainControlPanel.reset();
        displayed = null;
        language = null;
        values = null;
        monitorExpanded = false;
        collapsed = false;
        collapseFrom = 0;
        collapseStarted = 0;
        release();
    }
}
